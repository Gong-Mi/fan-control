package com.gongmi.fancontrol.core;

import android.content.Context;
import android.content.SharedPreferences;

/** Single owner of persisted user settings. All values are primitives so the
 *  control loop never depends on UI state. */
public final class Config {
    private static final String SP_NAME = "fan_config";

    public static final int MODE_AUTO = 0;
    public static final int MODE_MANUAL = 1;
    public static final int MODE_SYSTEM = 2;

    public static final int PRESET_OFF = 0;
    public static final int PRESET_SILENT = 51;
    public static final int PRESET_FAST = 65;
    public static final int PRESET_MAX = 98;

    private static final String K_MODE = "mode";
    private static final String K_MANUAL_PWM = "manual_pwm";
    private static final String K_CURVE = "curve";
    private static final String K_INTERVAL = "interval_ms";
    private static final String K_SCREEN_OFF_STOP = "screen_off_stop";
    private static final String K_CHARGE_BOOST = "charge_boost";
    private static final String K_BOOT_START = "boot_start";
    private static final String K_NOTIFY = "notify";
    private static final String K_TEMP_SLOT = "temp_slot";
    private static final String K_RUNNING = "control_running";

    private static SharedPreferences sp;

    private Config() {}

    public static void init(Context context) {
        if (sp == null) {
            sp = context.getApplicationContext()
                    .getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);
        }
    }

    private static SharedPreferences p() {
        if (sp == null) throw new IllegalStateException("Config.init not called");
        return sp;
    }

    public static int mode() { return p().getInt(K_MODE, MODE_AUTO); }
    public static void setMode(int v) { p().edit().putInt(K_MODE, v).apply(); }

    public static int manualPwm() { return p().getInt(K_MANUAL_PWM, PRESET_SILENT); }
    public static void setManualPwm(int v) { p().edit().putInt(K_MANUAL_PWM, clamp(v)).apply(); }

    public static String curveJson() { return p().getString(K_CURVE, ""); }
    public static void setCurveJson(String v) { p().edit().putString(K_CURVE, v).apply(); }

    public static long intervalMs() { return p().getLong(K_INTERVAL, 1000L); }
    public static void setIntervalMs(long v) { p().edit().putLong(K_INTERVAL, Math.max(500, v)).apply(); }

    public static boolean screenOffStop() { return p().getBoolean(K_SCREEN_OFF_STOP, false); }
    public static void setScreenOffStop(boolean v) { p().edit().putBoolean(K_SCREEN_OFF_STOP, v).apply(); }

    public static boolean chargeBoost() { return p().getBoolean(K_CHARGE_BOOST, false); }
    public static void setChargeBoost(boolean v) { p().edit().putBoolean(K_CHARGE_BOOST, v).apply(); }

    public static boolean bootStart() { return p().getBoolean(K_BOOT_START, false); }
    public static void setBootStart(boolean v) { p().edit().putBoolean(K_BOOT_START, v).apply(); }

    public static boolean notifyEnabled() { return p().getBoolean(K_NOTIFY, true); }
    public static void setNotifyEnabled(boolean v) { p().edit().putBoolean(K_NOTIFY, v).apply(); }

    public static int tempSlot() { return p().getInt(K_TEMP_SLOT, Thermal.SLOT_CPU); }
    public static void setTempSlot(int v) { p().edit().putInt(K_TEMP_SLOT, v).apply(); }

    public static boolean controlRunning() { return p().getBoolean(K_RUNNING, false); }
    public static void setControlRunning(boolean v) { p().edit().putBoolean(K_RUNNING, v).apply(); }

    public static Curve curve() {
        Curve c = Curve.parse(curveJson());
        return c != null ? c : Curve.defaults();
    }

    private static int clamp(int v) { return Math.max(0, Math.min(100, v)); }
}
