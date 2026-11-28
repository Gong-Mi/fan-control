package com.gongmi.fancontrol.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Config;
import com.gongmi.fancontrol.core.NativeDaemon;
import com.gongmi.fancontrol.core.SpeedSensor;
import com.gongmi.fancontrol.core.Telemetry;
import com.gongmi.fancontrol.core.Thermal;
import com.gongmi.fancontrol.ui.MainActivity;
import com.gongmi.fancontrol.util.Logs;
import com.gongmi.fancontrol.widget.FanWidget;

/**
 * Android-side supervisor. The control loop, thermal polling and PWM writes live
 * in the root-side `fanctld`; this service only forwards config, reads status
 * over a Unix socket, and keeps the foreground notification/widget alive.
 */
public class FanService extends Service {
    public static final String ACTION_START = "com.gongmi.fancontrol.action.START";
    public static final String ACTION_STOP = "com.gongmi.fancontrol.action.STOP";
    public static final String ACTION_SET_MODE = "com.gongmi.fancontrol.action.SET_MODE";
    public static final String ACTION_SET_PWM = "com.gongmi.fancontrol.action.SET_PWM";
    public static final String ACTION_SET_PRESET = "com.gongmi.fancontrol.action.SET_PRESET";
    public static final String ACTION_RELOAD = "com.gongmi.fancontrol.action.RELOAD";
    public static final String ACTION_RETRY_ROOT = "com.gongmi.fancontrol.action.RETRY_ROOT";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_PWM = "pwm";

    private static final String CHANNEL_ID = "fan_control";
    private static final int NOTIFY_ID = 4101;

    private static volatile boolean sRunning;

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean destroyed;

    private NativeDaemon daemon;
    private SpeedSensor speed;
    private PowerManager.WakeLock wakeLock;

    private boolean ready;
    private boolean rootOk;
    private boolean screenOff;
    private boolean charging;
    private boolean boostSent;
    private boolean configPending = true;
    private long lastConfigAttemptMs;
    private long lastRenewMs;
    private long lastInterval;

    private int mode = Config.MODE_SYSTEM;
    private int tempSlot = Thermal.SLOT_CPU;
    private String note = "";

    private long lastNotifyMs;
    private long lastWidgetMs;
    private long lastChargeCheckMs;
    private long lastHistoryDumpMs;
    private String lastDumpedEvent;
    private long lastDumpedHistT = -1;
    private long lastDumpGen = -1;

    private static final long HISTORY_DUMP_MS = 60_000;
    private static final long HISTORY_MAX_BYTES = 2L * 1024 * 1024;
    private static final long EVENTS_MAX_BYTES = 256L * 1024;
    private static final String HISTORY_FILE = "history.csv";
    private static final String EVENTS_FILE = "events.csv";

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!ready || destroyed) return;
            try {
                sample();
            } catch (Exception e) {
                Logs.e("Service", "tick 异常: " + e);
            } finally {
                if (ready && !destroyed) {
                    handler.postDelayed(this, Math.max(500, Config.intervalMs()));
                }
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            handler.post(() -> {
                if (!ready || destroyed) return;
                if (Intent.ACTION_SCREEN_OFF.equals(action)) onScreenOff();
                else if (Intent.ACTION_SCREEN_ON.equals(action)) onScreenOn();
            });
        }
    };

    public static boolean isRunning() { return sRunning; }

    public static void start(Context context) {
        context.startForegroundService(
                new Intent(context, FanService.class).setAction(ACTION_START));
    }

    public static void stop(Context context) {
        context.startService(new Intent(context, FanService.class).setAction(ACTION_STOP));
    }

    @Override public void onCreate() {
        super.onCreate();
        Config.init(this);
        createChannel();
        startForeground(NOTIFY_ID, buildNotification(0, 0, 0, 0, "正在初始化"));

        thread = new HandlerThread("fan-supervisor");
        thread.start();
        handler = new Handler(thread.getLooper());

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, filter);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FanControl:supervisor");
            wakeLock.setReferenceCounted(false);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        final Intent command = intent == null ? null : new Intent(intent);
        final String action = command == null ? null : command.getAction();
        handler.post(() -> {
            if (destroyed) return;
            if (ACTION_STOP.equals(action)) {
                stopRequested();
                stopSelfResult(startId);
                return;
            }
            ensureControl(ACTION_START.equals(action));
            if (command != null) handleAction(command);
        });
        return ACTION_STOP.equals(action) ? START_NOT_STICKY : START_STICKY;
    }

    private void handleAction(Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        switch (action) {
            case ACTION_SET_MODE:
                setMode(intent.getIntExtra(EXTRA_MODE, Config.MODE_AUTO));
                break;
            case ACTION_SET_PWM:
            case ACTION_SET_PRESET:
                setManualPwm(intent.getIntExtra(EXTRA_PWM, Config.PRESET_SILENT));
                break;
            case ACTION_RELOAD:
                configPending = true;
                lastConfigAttemptMs = 0;
                if (rootOk) sendConfig();
                break;
            case ACTION_RETRY_ROOT:
                retryRoot();
                break;
            default:
                break;
        }
    }

    private void ensureControl(boolean allowLaunch) {
        if (ready) {
            if (allowLaunch && !rootOk) retryRoot();
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        screenOff = pm != null && !pm.isInteractive();
        daemon = new NativeDaemon(this);
        rootOk = daemon.ensureStarted(allowLaunch);
        if (destroyed) return;
        configPending = true;
        speed = new SpeedSensor();
        if (!speed.start(this, null)) Logs.w("Service", "风扇转速传感器不可用");
        ready = true;
        sRunning = true;
        Config.setControlRunning(true);
        syncWakeLock();
        restartTick();
    }

    /** Set the persisted PWM in the same request that puts manual mode into effect. */
    static String modeCommand(int mode, int pwm) {
        return mode == Config.MODE_MANUAL ? "MODE manual " + Math.max(0, Math.min(100, pwm))
                : "MODE " + daemonModeName(mode);
    }

    private void sendConfig() {
        if (daemon == null || destroyed) return;
        lastConfigAttemptMs = SystemClock.elapsedRealtime();
        boolean ok = sendOk(daemon.command("CURVE " + Config.curve().serialize()));
        if (!sendOk(daemon.command("SLOT " + Config.tempSlot()))) {
            Logs.w("Service", "请求的温度槽不可用，保留 daemon 的回退槽");
        }
        lastInterval = Config.intervalMs();
        ok &= sendOk(daemon.command("INTERVAL " + lastInterval));
        updateCharging();
        int desired = Config.mode();
        boolean wantBoost = Config.chargeBoost() && charging && desired != Config.MODE_SYSTEM;
        ok &= sendOk(daemon.command("BOOST " + (wantBoost ? "on" : "off")));
        ok &= sendOk(daemon.command(Config.screenOffStop() && screenOff && desired != Config.MODE_SYSTEM
                ? "SUSPEND" : "RESUME"));
        boostSent = wantBoost;
        if (destroyed) return;
        if (ok || desired == Config.MODE_SYSTEM) {
            String result = daemon.command(modeCommand(desired, Config.manualPwm()));
            boolean modeOk = sendOk(result);
            configPending = !modeOk;
            note = modeOk ? "" : (desired == Config.MODE_SYSTEM ? "未确认交还系统" : "未确认接管风扇");
        } else {
            configPending = true;
            note = "配置未下发，未申请接管";
        }
        lastRenewMs = 0;
    }

    private static boolean sendOk(String r) {
        return r != null && r.startsWith("OK");
    }

    private void updateCharging() {
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        int bstatus = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS);
        charging = bstatus == BatteryManager.BATTERY_STATUS_CHARGING
                || bstatus == BatteryManager.BATTERY_STATUS_FULL;
    }

    /** Only an explicit user action can ask for another su launch. */
    private void retryRoot() {
        if (daemon == null || destroyed) return;
        rootOk = daemon.ensureStarted(true);
        configPending = true;
        lastConfigAttemptMs = 0;
        if (!rootOk) note = daemon.problem();
        syncWakeLock();
        restartTick();
    }

    private void setMode(int newMode) {
        Config.setMode(newMode);
        configPending = true;
        lastConfigAttemptMs = 0;
        restartTick();
    }

    private void setManualPwm(int pwm) {
        Config.setManualPwm(pwm);
        setMode(Config.MODE_MANUAL);
    }

    private void restartTick() {
        if (handler == null) return;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private void sample() {
        long now = SystemClock.elapsedRealtime();

        if (!rootOk && daemon != null) {
            rootOk = daemon.ensureStarted(false);
            if (rootOk) {
                configPending = true;
                lastConfigAttemptMs = 0;
            } else {
                note = daemon.problem();
            }
        }
        NativeDaemon.Status status = rootOk && daemon != null ? daemon.status() : null;
        if (status == null) {
            if (rootOk) note = "fanctld 无响应，正在尝试重连";
            rootOk = false;
            mode = Config.MODE_SYSTEM;
            syncWakeLock();
            int rpm = speed == null ? 0 : Math.max(0, speed.lastRpm());
            boolean fresh = speed != null && speed.fresh();
            Telemetry.publish(new Telemetry.Snapshot(fresh ? rpm : 0, -1, 0, -1, mode, tempSlot,
                    false, fresh, false, System.currentTimeMillis(), note));
            updateForeground(now, 0, -1, 0, -1, note);
            if (now - lastWidgetMs >= 2000) {
                lastWidgetMs = now;
                FanWidget.updateAll(this, 0, -1, 0, mode);
            }
            return;
        }
        if (configPending && now - lastConfigAttemptMs >= 3000
                && !"release_pending".equals(status.owner) && !"taking_over".equals(status.owner)) {
            sendConfig();
            // Publish and renew only the state read after the request settled.
            return;
        }
        mode = modeFromName(status.mode);
        tempSlot = status.slot;
        syncWakeLock();
        if ("daemon".equals(status.owner) && Config.mode() != Config.MODE_SYSTEM
                && now - lastRenewMs >= 5_000) {
            lastRenewMs = now;
            String ack = daemon.command("RENEW");
            if (!sendOk(ack)) note = "控制租约未续期";
            else if ("控制租约未续期".equals(note)) note = "";
        }

        int rpm = speed == null ? 0 : Math.max(0, speed.lastRpm());
        boolean fresh = speed != null && speed.fresh();
        if (!fresh) rpm = 0;

        if (now - lastChargeCheckMs > 5000) {
            lastChargeCheckMs = now;
            updateCharging();
            boolean wantBoost = Config.chargeBoost() && charging && mode != Config.MODE_SYSTEM;
            if (wantBoost != boostSent) {
                boostSent = wantBoost;
                daemon.command("BOOST " + (wantBoost ? "on" : "off"));
            }
        }

        if (Config.intervalMs() != lastInterval) {
            lastInterval = Config.intervalMs();
            daemon.command("INTERVAL " + lastInterval);
        }

        String shown = switch (status.owner) {
            case "release_pending" -> "正在尝试交还系统，尚未确认";
            case "taking_over" -> "正在确认接管，尚未完成";
            default -> !note.isEmpty() ? note : status.note;
        };
        Telemetry.publish(new Telemetry.Snapshot(
                rpm, status.pwm, status.temp, status.target,
                mode, status.slot, status.tempValid, fresh, true,
                System.currentTimeMillis(), shown));
        updateForeground(now, rpm, status.pwm, status.temp, status.target, shown);
        if (now - lastWidgetMs >= 2000) {
            lastWidgetMs = now;
            FanWidget.updateAll(this, rpm, status.pwm, status.temp, mode);
        }

        maybeDumpHistory();
    }

    private void updateForeground(long now, int rpm, int pwm, int temp, int target, String message) {
        if (!destroyed && now - lastNotifyMs >= 1000) {
            lastNotifyMs = now;
            startForeground(NOTIFY_ID, buildNotification(rpm, pwm, temp, target, message));
        }
    }

    /**
     * Pull the daemon-side ring buffer into CSV files in app-private storage.
     * Every 60s. Both streams are appended incrementally with monotonic
     * daemon-side cursors (t= counter): history skips everything up to the
     * last dumped t, events skip up to the last dumped line. When the daemon
     * process is respawned its t restarts at 0, so a spawnGeneration change
     * resets both cursors. If the event cursor has been evicted from the
     * 128-entry window (>128 events between dumps) we rewrite the whole list:
     * a few duplicates beat silent loss.
     */
    private void maybeDumpHistory() {
        if (daemon == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastHistoryDumpMs < HISTORY_DUMP_MS) return;
        lastHistoryDumpMs = now;
        try {
            long gen = daemon.spawnGeneration();
            if (gen != lastDumpGen) {
                lastDumpGen = gen;
                lastDumpedHistT = -1;
                lastDumpedEvent = null;
            }
            long wall = System.currentTimeMillis();
            java.util.List<String> hist = daemon.history(120);
            if (hist != null && !hist.isEmpty()) {
                java.io.File f = new java.io.File(getFilesDir(), HISTORY_FILE);
                rotateIfLarge(f, HISTORY_MAX_BYTES);
                boolean writeHeader = !f.exists() || f.length() == 0;
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true)) {
                    if (writeHeader) {
                        fos.write("wall_ms,gen,daemon_t,temp_milli,pwm,note,profile\n".getBytes());
                    }
                    for (String l : hist) {
                        long t = parseDaemonT(l);
                        if (t >= 0 && t <= lastDumpedHistT) continue;
                        fos.write((formatHistoryCsv(wall, gen, l) + "\n").getBytes());
                        if (t >= 0) lastDumpedHistT = t;
                    }
                }
            }
            java.util.List<String> evs = daemon.events(128);
            if (evs != null && !evs.isEmpty()) {
                java.io.File f = new java.io.File(getFilesDir(), EVENTS_FILE);
                rotateIfLarge(f, EVENTS_MAX_BYTES);
                boolean writeHeader = !f.exists() || f.length() == 0;
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true)) {
                    if (writeHeader) fos.write("wall_ms,gen,daemon_t,event,detail\n".getBytes());
                    int start = 0;
                    if (lastDumpedEvent != null) {
                        int idx = evs.indexOf(lastDumpedEvent);
                        start = idx >= 0 ? idx + 1 : 0;
                    }
                    for (int i = start; i < evs.size(); i++) {
                        String l = evs.get(i);
                        fos.write((formatEventCsv(wall, gen, l) + "\n").getBytes());
                        lastDumpedEvent = l;
                    }
                }
            }
        } catch (Exception e) {
            Logs.w("Service", "历史落盘失败: " + e.getMessage());
        }
    }

    private static void rotateIfLarge(java.io.File f, long maxBytes) {
        if (f.exists() && f.length() > maxBytes) {
            java.io.File backup = new java.io.File(f.getParentFile(), f.getName() + ".1");
            if (backup.exists()) backup.delete();
            if (!f.renameTo(backup)) f.delete();
        }
    }

    private static String formatHistoryCsv(long wall, long gen, String line) {
        String t = "", tm = "", pwm = "", noteVal = "", profile = "";
        for (String tok : line.split(" ")) {
            int eq = tok.indexOf('=');
            if (eq <= 0) continue;
            String k = tok.substring(0, eq);
            String v = tok.substring(eq + 1);
            switch (k) {
                case "t": t = v; break;
                case "tm": tm = v; break;
                case "pwm": pwm = v; break;
                case "note": noteVal = v; break;
                case "p": profile = v; break;
                default: break;
            }
        }
        return wall + "," + gen + "," + t + "," + tm + "," + pwm + "," + noteVal + "," + profile;
    }

    private static String formatEventCsv(long wall, long gen, String line) {
        String t = "", ev = "", d = "";
        for (String tok : line.split(" ")) {
            int eq = tok.indexOf('=');
            if (eq <= 0) continue;
            String k = tok.substring(0, eq);
            String v = tok.substring(eq + 1);
            switch (k) {
                case "t": t = v; break;
                case "ev": ev = v; break;
                case "d": d = v; break;
                default: break;
            }
        }
        return wall + "," + gen + "," + t + "," + ev + "," + d;
    }

    /** Leading "t=<millis>" of a daemon CSV line, -1 when unparseable. */
    private static long parseDaemonT(String line) {
        if (line == null || !line.startsWith("t=")) return -1;
        int end = line.indexOf(' ');
        String raw = end < 0 ? line.substring(2) : line.substring(2, end);
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void syncWakeLock() {
        if (wakeLock == null) return;
        boolean need = ready && !destroyed && rootOk && mode != Config.MODE_SYSTEM
                && !(Config.screenOffStop() && screenOff);
        if (need && !wakeLock.isHeld()) wakeLock.acquire();
        else if (!need && wakeLock.isHeld()) wakeLock.release();
    }

    private void onScreenOff() {
        screenOff = true;
        if (Config.screenOffStop() && mode != Config.MODE_SYSTEM && daemon != null) {
            if (sendOk(daemon.command("SUSPEND"))) note = "息屏停转";
        }
        syncWakeLock();
    }

    private void onScreenOn() {
        screenOff = false;
        if (daemon != null) daemon.command("RESUME");
        if ("息屏停转".equals(note)) note = "";
        syncWakeLock();
    }

    private void stopRequested() {
        // No STOP and no new su: release the lease and keep the daemon usable.
        boolean released = daemon != null && daemon.ensureStarted(false)
                && "OK mode=system".equals(daemon.command("MODE system"));
        cleanup();
        Telemetry.publish(new Telemetry.Snapshot(0, -1, 0, -1, Config.MODE_SYSTEM, tempSlot,
                false, false, false, System.currentTimeMillis(),
                released ? "已交还系统" : "已停止续约，未确认交还系统"));
    }

    private void cleanup() {
        ready = false;
        sRunning = false;
        Config.setControlRunning(false);
        handler.removeCallbacks(tick);
        if (speed != null) { speed.stop(); speed = null; }
        if (daemon != null) { daemon.disconnect(); daemon = null; }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    @Override public void onDestroy() {
        destroyed = true;
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        HandlerThread worker = thread;
        handler.post(() -> {
            // The isolated root service may still be serving other readers.
            cleanup();
            worker.quitSafely();
        });
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "风扇控制", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(int rpm, int pwm, int temp, int target, String note) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 10, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        PendingIntent piAuto = PendingIntent.getForegroundService(this, 11,
                new Intent(this, FanService.class).setAction(ACTION_SET_MODE)
                        .putExtra(EXTRA_MODE, Config.MODE_AUTO),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent piMax = PendingIntent.getForegroundService(this, 12,
                new Intent(this, FanService.class).setAction(ACTION_SET_PRESET)
                        .putExtra(EXTRA_PWM, Config.PRESET_MAX),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent piOff = PendingIntent.getForegroundService(this, 13,
                new Intent(this, FanService.class).setAction(ACTION_SET_PRESET)
                        .putExtra(EXTRA_PWM, Config.PRESET_OFF),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = rpm > 0
                ? rpm + " rpm · " + (pwm >= 0 ? pwm + "%" : "PWM --") + " · " + temp + "°C"
                : (note == null || note.isEmpty() ? "风扇控制运行中" : note);
        String text = modeName(mode) + (temp > 0 ? " · " + temp + "°C" : "")
                + (target >= 0 ? " · 目标 " + target + "%" : "");

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_fan)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .addAction(0, "自动", piAuto)
                .addAction(0, "狂暴", piMax)
                .addAction(0, "关闭", piOff)
                .build();
    }

    private static String modeName(int m) {
        switch (m) {
            case Config.MODE_MANUAL: return "手动";
            case Config.MODE_SYSTEM: return "系统";
            default: return "自动";
        }
    }

    /** Wire names understood by fanctld; never localized. */
    private static String daemonModeName(int m) {
        switch (m) {
            case Config.MODE_MANUAL: return "manual";
            case Config.MODE_SYSTEM: return "system";
            default: return "auto";
        }
    }

    private static int modeFromName(String name) {
        if ("manual".equals(name)) return Config.MODE_MANUAL;
        if ("system".equals(name)) return Config.MODE_SYSTEM;
        return Config.MODE_AUTO;
    }
}
