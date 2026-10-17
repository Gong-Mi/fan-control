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
import com.gongmi.fancontrol.core.Curve;
import com.gongmi.fancontrol.core.FanHal;
import com.gongmi.fancontrol.core.PwmPlanner;
import com.gongmi.fancontrol.core.RootShell;
import com.gongmi.fancontrol.core.SpeedSensor;
import com.gongmi.fancontrol.core.Telemetry;
import com.gongmi.fancontrol.core.Thermal;
import com.gongmi.fancontrol.ui.MainActivity;
import com.gongmi.fancontrol.util.Logs;
import com.gongmi.fancontrol.widget.FanWidget;

import java.util.ArrayList;
import java.util.List;

/**
 * The single writer of fan hardware. UI and widget only send intents and read
 * Telemetry; nothing else touches root or sysfs.
 */
public class FanService extends Service {
    public static final String ACTION_START = "com.gongmi.fancontrol.action.START";
    public static final String ACTION_STOP = "com.gongmi.fancontrol.action.STOP";
    public static final String ACTION_SET_MODE = "com.gongmi.fancontrol.action.SET_MODE";
    public static final String ACTION_SET_PWM = "com.gongmi.fancontrol.action.SET_PWM";
    public static final String ACTION_SET_PRESET = "com.gongmi.fancontrol.action.SET_PRESET";
    public static final String ACTION_RELOAD = "com.gongmi.fancontrol.action.RELOAD";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_PWM = "pwm";

    private static final String CHANNEL_ID = "fan_control";
    private static final int NOTIFY_ID = 4101;
    private static final long TEMP_STALE_MS = 10_000;

    private static volatile boolean sRunning;

    private HandlerThread thread;
    private Handler handler;
    private final Object pendingLock = new Object();
    private final List<Runnable> pending = new ArrayList<>();

    private RootShell shell;
    private FanHal hal;
    private Thermal thermal;
    private SpeedSensor speed;
    private PowerManager.WakeLock wakeLock;

    private boolean ready;
    private boolean starting;
    private boolean rootOk;
    private boolean screenOff;
    private boolean charging;
    private boolean chargeBoosted;
    private int preBoostPwm = -1;

    private Curve curve;
    private int mode = Config.MODE_AUTO;
    private int manualPwm = Config.PRESET_SILENT;
    private int tempSlot = Thermal.SLOT_CPU;
    private int lastApplied = -1;
    private int lastTemp = Thermal.NONE;
    private long lastTempMs;
    private long lastTempRead;
    private long lastNotifyMs;
    private long lastWidgetMs;
    private long lastChargeCheckMs;
    private long lastRpmLogMs;
    private int lastLoggedRpm = -1;
    private String note = "";

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!ready) return;
            try {
                sampleAndApply();
            } catch (Exception e) {
                Logs.e("Service", "tick 异常: " + e);
            } finally {
                if (handler != null) handler.postDelayed(this, Math.max(500, Config.intervalMs()));
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                onScreenOff();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                screenOff = false;
                note = "屏幕点亮";
            }
        }
    };

    public static boolean isRunning() { return sRunning; }

    public static void start(Context context) {
        Intent i = new Intent(context, FanService.class).setAction(ACTION_START);
        context.startForegroundService(i);
    }

    public static void stop(Context context) {
        context.startService(new Intent(context, FanService.class).setAction(ACTION_STOP));
    }

    @Override public void onCreate() {
        super.onCreate();
        Config.init(this);
        createChannel();
        startForeground(NOTIFY_ID, buildNotification(0, 0, 0, 0, "正在初始化"));

        thread = new HandlerThread("fan-control");
        thread.start();
        handler = new Handler(thread.getLooper());

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, filter);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FanControl:control");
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
            case ACTION_SET_PWM: {
                int pwm = intent.getIntExtra(EXTRA_PWM, Config.PRESET_SILENT);
                manualPwm = PwmPlanner.clamp(pwm);
                Config.setManualPwm(manualPwm);
                setMode(Config.MODE_MANUAL);
                break;
            }
            case ACTION_SET_PRESET: {
                int pwm = intent.getIntExtra(EXTRA_PWM, Config.PRESET_SILENT);
                manualPwm = PwmPlanner.clamp(pwm);
                Config.setManualPwm(manualPwm);
                setMode(Config.MODE_MANUAL);
                break;
            }
            case ACTION_RELOAD:
                curve = Config.curve();
                note = "曲线已重新加载";
                break;
            default:
                break;
        }
    }

    private void setMode(int newMode) {
        mode = newMode;
        Config.setMode(newMode);
        if (hal != null) {
            if (newMode == Config.MODE_SYSTEM) {
                hal.release();
                lastApplied = -1;
                note = "已交还系统";
            } else {
                hal.takeOver();
                note = "已接管风扇";
            }
        }
        restartTick();
    }

    private void ensureControl() {
        if (ready || starting) return;
        starting = true;
        handler.post(new Runnable() {
            @Override public void run() {
                shell = new RootShell();
                hal = new FanHal(shell);
                rootOk = hal.init();
                if (rootOk) {
                    thermal = new Thermal();
                    thermal.discover(shell);
                    Logs.i("Service", "温度槽位 " + thermal.summarize());
                } else {
                    note = "Root 不可用";
                    Logs.e("Service", "Root 初始化失败");
                }
                speed = new SpeedSensor();
                boolean sensorOk = speed.start(FanService.this, null);
                if (!sensorOk) Logs.w("Service", "风扇转速传感器不可用，回退 sysfs");

                curve = Config.curve();
                mode = Config.mode();
                manualPwm = Config.manualPwm();
                tempSlot = Config.tempSlot();

                if (rootOk && mode != Config.MODE_SYSTEM) {
                    hal.takeOver();
                }

                ready = true;
                starting = false;
                sRunning = true;
                Config.setControlRunning(true);
                if (wakeLock != null) wakeLock.acquire();
                note = rootOk ? "控制已启动" : "等待 Root";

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
        } else {
            synchronized (pendingLock) {
                if (ready) handler.post(r);
                else pending.add(r);
            }
        }
    }

    private void restartTick() {
        if (handler == null) return;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private void sampleAndApply() {
        long now = SystemClock.elapsedRealtime();
        note = screenOff ? "息屏" : "运行中";

        if (!rootOk) {
            int rpmOnly = speed == null ? 0 : Math.max(0, speed.lastRpm());
            Telemetry.publish(new Telemetry.Snapshot(rpmOnly, 0, 0, 0, mode, tempSlot,
                    false, false, false, System.currentTimeMillis(), "Root 不可用"));
            return;
        }

        if (now - lastTempRead >= 1000) {
            lastTempRead = now;
            int t = thermal.read(shell, tempSlot);
            if (t != Thermal.NONE) {
                lastTemp = t;
                lastTempMs = now;
            }
        }
        boolean tempValid = lastTemp != Thermal.NONE && (now - lastTempMs) < TEMP_STALE_MS;

        int pwm = hal.readPwm();
        int rpm = speed.lastRpm();
        boolean fresh = speed.fresh();
        if (!fresh) {
            int raw = hal.readSpeedNode();
            rpm = raw > 10 ? raw : 0;
        }
        if (now - lastRpmLogMs > 5000 && Math.abs(rpm - lastLoggedRpm) >= 100) {
            lastRpmLogMs = now;
            lastLoggedRpm = rpm;
            Logs.i("Control", "转速 " + rpm + " rpm（" + (fresh ? "传感器" : "sysfs 回退") + "）");
        }

        if (now - lastChargeCheckMs > 5000) {
            lastChargeCheckMs = now;
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            int status = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS);
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
        }

        int target = PwmPlanner.target(mode, manualPwm, curve, lastTemp, tempValid);
        if (mode == Config.MODE_AUTO && !tempValid) {
            target = PwmPlanner.SAFE_PWM;
            note = "温度读取失败，维持安全转速";
        }
        if (Config.chargeBoost() && charging && mode != Config.MODE_SYSTEM) {
            target = 100;
            note = "充电中，全速";
        }

        if (!screenOff && target >= 0 && rootOk) {
            int wanted = mode == Config.MODE_AUTO
                    ? PwmPlanner.slew(lastApplied, target, PwmPlanner.MAX_STEP_PER_TICK)
                    : target;
            if (lastApplied < 0 || wanted != lastApplied) {
                int applied = hal.applyPwm(wanted);
                if (applied >= 0 && applied != lastApplied) {
                    lastApplied = applied;
                    Logs.i("Control", "PWM " + applied + " (目标 " + target + ")");
                }
            }
        }

        long wall = System.currentTimeMillis();
        Telemetry.publish(new Telemetry.Snapshot(
                rpm, pwm >= 0 ? pwm : 0, lastTemp == Thermal.NONE ? 0 : lastTemp,
                target < 0 ? 0 : target, mode, tempSlot, tempValid, fresh, rootOk, wall, note));

        if (now - lastNotifyMs >= 1000) {
            lastNotifyMs = now;
            startForeground(NOTIFY_ID, buildNotification(rpm, pwm, lastTemp,
                    target, note));
        }
        if (now - lastWidgetMs >= 2000) {
            lastWidgetMs = now;
            FanWidget.updateAll(this, rpm, pwm, lastTemp, mode);
        }
    }

    private void onScreenOff() {
        screenOff = true;
        if (!Config.screenOffStop() || mode == Config.MODE_SYSTEM || !rootOk) return;
        int backup = lastApplied;
        int applied = hal.applyPwm(0);
        if (applied >= 0) lastApplied = applied;
        note = "息屏停转（原 PWM " + backup + "）";
    }

    private void stopControl() {
        ready = false;
        sRunning = false;
        Config.setControlRunning(false);
        if (handler != null) handler.removeCallbacks(tick);
        if (speed != null) speed.stop();
        if (hal != null && mode != Config.MODE_SYSTEM) {
            hal.release();
        }
        if (shell != null) shell.close();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        lastApplied = -1;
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

        Intent auto = new Intent(this, FanService.class)
                .setAction(ACTION_SET_MODE).putExtra(EXTRA_MODE, Config.MODE_AUTO);
        PendingIntent piAuto = PendingIntent.getService(this, 11, auto,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent max = new Intent(this, FanService.class)
                .setAction(ACTION_SET_PRESET).putExtra(EXTRA_PWM, Config.PRESET_MAX);
        PendingIntent piMax = PendingIntent.getService(this, 12, max,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent off = new Intent(this, FanService.class)
                .setAction(ACTION_SET_PRESET).putExtra(EXTRA_PWM, Config.PRESET_OFF);
        PendingIntent piOff = PendingIntent.getService(this, 13, off,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = rpm > 0 ? rpm + " rpm · " + pwm + "% · " + temp + "°C"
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
}
