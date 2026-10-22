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

import java.util.ArrayList;
import java.util.List;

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
    private final Object pendingLock = new Object();
    private final List<Runnable> pending = new ArrayList<>();

    private NativeDaemon daemon;
    private SpeedSensor speed;
    private PowerManager.WakeLock wakeLock;

    private boolean ready;
    private boolean starting;
    private boolean rootOk;
    private boolean screenOff;
    private boolean charging;
    private boolean boostSent;
    private long lastInterval;

    private int mode = Config.MODE_AUTO;
    private int tempSlot = Thermal.SLOT_CPU;
    private int lastPwm;
    private int lastTemp;
    private int lastTarget;
    private String note = "";

    private long lastNotifyMs;
    private long lastWidgetMs;
    private long lastChargeCheckMs;
    private long lastHistoryDumpMs;
    private String lastDumpedEvent;
    private long lastDumpedHistT = -1;
    private long lastDumpGen = -1;

    private static final long HISTORY_DUMP_MS = 60_000;
    private static final String HISTORY_FILE = "history.csv";
    private static final String EVENTS_FILE = "events.csv";

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!ready) return;
            try {
                sample();
            } catch (Exception e) {
                Logs.e("Service", "tick 异常: " + e);
            } finally {
                if (handler != null) {
                    handler.postDelayed(this, Math.max(500, Config.intervalMs()));
                }
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) onScreenOff();
            else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) onScreenOn();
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
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopControl();
            stopSelf();
            return START_NOT_STICKY;
        }
        ensureControl();
        if (intent != null && action != null) {
            final Intent copy = new Intent(intent);
            postWhenReady(new Runnable() {
                @Override public void run() { handleAction(copy); }
            });
        }
        return START_STICKY;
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
                sendConfig();
                note = "配置已重载";
                break;
            case ACTION_RETRY_ROOT:
                retryRoot();
                break;
            default:
                break;
        }
    }

    private void ensureControl() {
        if (ready || starting) return;
        starting = true;
        handler.post(new Runnable() {
            @Override public void run() {
                daemon = new NativeDaemon(FanService.this);
                rootOk = daemon.ensureStarted();
                if (rootOk) {
                    sendConfig();
                } else {
                    note = "fanctld 启动失败（Root？）";
                    Logs.e("Service", note);
                }

                speed = new SpeedSensor();
                if (!speed.start(FanService.this, null)) {
                    Logs.w("Service", "风扇转速传感器不可用");
                }

                ready = true;
                starting = false;
                sRunning = true;
                Config.setControlRunning(true);
                if (wakeLock != null) wakeLock.acquire();

                synchronized (pendingLock) {
                    for (Runnable r : pending) handler.post(r);
                    pending.clear();
                }
                restartTick();
            }
        });
    }

    private void postWhenReady(Runnable r) {
        if (ready) {
            handler.post(r);
            return;
        }
        synchronized (pendingLock) {
            if (ready) handler.post(r);
            else pending.add(r);
        }
    }

    private void sendConfig() {
        if (daemon == null) return;
        boolean ok = true;
        String r = daemon.command("CURVE " + Config.curve().serialize());
        if (!sendOk(r)) { ok = false; Logs.w("Service", "CURVE 下发失败: " + r); }
        r = daemon.command("SLOT " + Config.tempSlot());
        if (!sendOk(r)) { ok = false; Logs.w("Service", "SLOT 下发失败: " + r); }
        lastInterval = Config.intervalMs();
        r = daemon.command("INTERVAL " + lastInterval);
        if (!sendOk(r)) { ok = false; Logs.w("Service", "INTERVAL 下发失败: " + r); }
        mode = Config.mode();
        r = daemon.command("MODE " + daemonModeName(mode));
        if (!sendOk(r)) { ok = false; Logs.w("Service", "MODE 下发失败: " + r); }
        if (!ok) note = "配置下发失败";
        // daemon 里 boost/suspended 是锁存标志，可能残留自上一轮会话
        // （如充电加速、息屏停转后 app 进程被杀）。app 侧意图是唯一事实源，
        // 重连时全部按当前配置重新声明一遍。
        resyncLatches();
    }

    private static boolean sendOk(String r) {
        return r != null && r.startsWith("OK");
    }

    /** Push the app-side latch intent to the daemon after (re)connect. */
    private void resyncLatches() {
        if (daemon == null) return;
        // 重连时 charging 还是上电初值，必须现取，否则充电加速会丢一帧。
        updateCharging();
        boolean wantBoost = Config.chargeBoost() && charging && mode != Config.MODE_SYSTEM;
        boostSent = wantBoost;
        daemon.command("BOOST " + (wantBoost ? "on" : "off"));
        // 息屏停转生效中进程被杀又重连时，不能无条件 RESUME——下一次
        // SCREEN_OFF 可能永远不来，风扇会在息屏时全速转。
        if (Config.screenOffStop() && screenOff) {
            daemon.command("SUSPEND");
        } else {
            daemon.command("RESUME");
        }
    }

    private void updateCharging() {
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        int bstatus = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS);
        charging = bstatus == BatteryManager.BATTERY_STATUS_CHARGING
                || bstatus == BatteryManager.BATTERY_STATUS_FULL;
    }

    /** 只由用户显式触发；清掉冷却后再拉一次 su。 */
    private void retryRoot() {
        if (daemon == null) return;
        daemon.resetBackoff();
        if (daemon.ensureStarted()) {
            rootOk = true;
            sendConfig();
            note = "Root 已授权";
        } else {
            note = daemon.isStarting() ? "等待 Root 授权" : "Root 未授权";
        }
    }

    private void setMode(int newMode) {
        mode = newMode;
        Config.setMode(newMode);
        if (daemon != null) {
            String r = daemon.command("MODE " + daemonModeName(newMode));
            if (!sendOk(r)) note = "模式下发失败";
        }
        restartTick();
    }

    private void setManualPwm(int pwm) {
        int value = Math.max(0, Math.min(100, pwm));
        Config.setManualPwm(value);
        Config.setMode(Config.MODE_MANUAL);
        mode = Config.MODE_MANUAL;
        if (daemon != null) {
            String r = daemon.command("PWM " + value);
            if (sendOk(r)) {
                r = daemon.command("MODE manual");
            }
            if (!sendOk(r)) note = "转速下发失败";
        }
        restartTick();
    }

    private void restartTick() {
        if (handler == null) return;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private void sample() {
        long now = SystemClock.elapsedRealtime();

        if (!rootOk) {
            if (daemon != null && daemon.ensureStarted()) {
                rootOk = true;
                sendConfig();
            } else {
                note = daemon != null && daemon.isStarting()
                        ? "等待 Root 授权" : "Root 未授权（点状态重试）";
            }
        }
        NativeDaemon.Status status = rootOk && daemon != null ? daemon.status() : null;
        if (status == null) {
            rootOk = false;
            note = "fanctld 无响应";
            int rpm = speed == null ? 0 : Math.max(0, speed.lastRpm());
            boolean fresh = speed != null && speed.fresh();
            Telemetry.publish(new Telemetry.Snapshot(rpm, 0, 0, 0, mode, tempSlot,
                    false, fresh, false, System.currentTimeMillis(), note));
            return;
        }

        rootOk = true;
        mode = modeFromName(status.mode);
        tempSlot = status.slot;
        lastPwm = status.pwm;
        lastTemp = status.temp;
        lastTarget = status.target;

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

        Telemetry.publish(new Telemetry.Snapshot(
                rpm, status.pwm, status.temp, Math.max(0, status.target),
                mode, status.slot, status.tempValid, fresh, true,
                System.currentTimeMillis(), status.note));

        if (now - lastNotifyMs >= 1000) {
            lastNotifyMs = now;
            startForeground(NOTIFY_ID, buildNotification(
                    rpm, status.pwm, status.temp, status.target, status.note));
        }
        if (now - lastWidgetMs >= 2000) {
            lastWidgetMs = now;
            FanWidget.updateAll(this, rpm, status.pwm, status.temp, mode);
        }

        maybeDumpHistory();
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
                boolean writeHeader = !f.exists() || f.length() == 0;
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true)) {
                    if (writeHeader) {
                        fos.write("wall_ms,gen,daemon_t,temp_milli,pwm,note,profile\n".getBytes());
                    }
                    for (String l : hist) {
                        long t = parseDaemonT(l);
                        if (t >= 0 && t <= lastDumpedHistT) continue;
                        fos.write((wall + "," + gen + "," + l + "\n").getBytes());
                        if (t >= 0) lastDumpedHistT = t;
                    }
                }
            }
            java.util.List<String> evs = daemon.events(128);
            if (evs != null && !evs.isEmpty()) {
                java.io.File f = new java.io.File(getFilesDir(), EVENTS_FILE);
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
                        fos.write((wall + "," + gen + "," + l + "\n").getBytes());
                        lastDumpedEvent = l;
                    }
                }
            }
        } catch (Exception e) {
            Logs.w("Service", "历史落盘失败: " + e.getMessage());
        }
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

    private void onScreenOff() {
        screenOff = true;
        if (Config.screenOffStop() && mode != Config.MODE_SYSTEM && daemon != null) {
            daemon.command("SUSPEND");
            note = "息屏停转";
        }
    }

    private void onScreenOn() {
        screenOff = false;
        if (daemon != null) daemon.command("RESUME");
    }

    private void stopControl() {
        ready = false;
        sRunning = false;
        Config.setControlRunning(false);
        if (handler != null) handler.removeCallbacks(tick);
        if (speed != null) speed.stop();
        if (daemon != null) daemon.stop();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        Telemetry.publish(new Telemetry.Snapshot(0, 0, 0, 0, mode, tempSlot,
                false, false, rootOk, System.currentTimeMillis(), "已停止"));
        Logs.i("Service", "控制已停止");
    }

    @Override public void onDestroy() {
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        stopControl();
        if (thread != null) thread.quitSafely();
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

        PendingIntent piAuto = PendingIntent.getService(this, 11,
                new Intent(this, FanService.class).setAction(ACTION_SET_MODE)
                        .putExtra(EXTRA_MODE, Config.MODE_AUTO),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent piMax = PendingIntent.getService(this, 12,
                new Intent(this, FanService.class).setAction(ACTION_SET_PRESET)
                        .putExtra(EXTRA_PWM, Config.PRESET_MAX),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent piOff = PendingIntent.getService(this, 13,
                new Intent(this, FanService.class).setAction(ACTION_SET_PRESET)
                        .putExtra(EXTRA_PWM, Config.PRESET_OFF),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = rpm > 0
                ? rpm + " rpm · " + pwm + "% · " + temp + "°C"
                : (note == null || note.isEmpty() ? "风扇控制运行中" : note);
        String text = modeName(mode) + (temp > 0 ? " · " + temp + "°C" : "")
                + (target > 0 ? " · 目标 " + target + "%" : "");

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
