package com.gongmi.fancontrol.core;

/** Pure control math; unit-tested without Android. */
public final class PwmPlanner {
    public static final int SAFE_PWM = 80;
    public static final int MAX_STEP_PER_TICK = 8;

    private PwmPlanner() {}

    /**
     * @return PWM to apply, or -1 when this mode does not write PWM.
     */
    public static int target(int mode, int manualPwm, Curve curve, int temp, boolean tempValid) {
        if (mode == Config.MODE_SYSTEM) return -1;
        if (mode == Config.MODE_MANUAL) return clamp(manualPwm);
        if (!tempValid) return -1;
        return clamp(curve.pwmAt(temp));
    }

    public static int slew(int current, int target, int maxStep) {
        int step = Math.max(1, maxStep);
        if (current < 0) return target;
        if (Math.abs(target - current) <= step) return target;
        return current + Integer.signum(target - current) * step;
    }

    public static int clamp(int v) { return Math.max(0, Math.min(100, v)); }
}
