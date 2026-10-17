package com.gongmi.fancontrol.core;

import com.gongmi.fancontrol.util.Logs;

/** Low-level fan writes. Every write is read back; -1 means "not applied". */
public final class FanHal {
    private final RootShell shell;
    private FanPaths paths;

    public FanHal(RootShell shell) {
        this.shell = shell;
    }

    public boolean init() {
        paths = FanPaths.discover(shell);
        if (paths != null) Logs.i("FanHal", "节点: " + paths.base);
        return paths != null;
    }

    public FanPaths paths() { return paths; }

    public boolean isRoot() {
        RootShell.Result r = shell.exec("id -u", 4000);
        return r.ok && "0".equals(r.out.trim());
    }

    /** @return duty actually read back, or -1. */
    public int applyPwm(int pwm) {
        if (paths == null) return -1;
        int v = clamp(pwm);
        RootShell.Result r = shell.exec(
                "echo " + v + " > " + paths.pwm + "; cat " + paths.pwm, 3000);
        if (!r.ok) {
            Logs.w("FanHal", "写 PWM 失败: " + r.error);
            return -1;
        }
        return parseInt(r.out, -1);
    }

    public int applyLevel(int level) {
        if (paths == null) return -1;
        int v = Math.max(0, Math.min(4, level));
        RootShell.Result r = shell.exec(
                "echo " + v + " > " + paths.level + "; cat " + paths.level, 3000);
        if (!r.ok) return -1;
        return parseInt(r.out, -1);
    }

    public int readPwm() {
        if (paths == null) return -1;
        RootShell.Result r = shell.exec("cat " + paths.pwm, 2500);
        return r.ok ? parseInt(r.out, -1) : -1;
    }

    public int readSpeedNode() {
        if (paths == null) return -1;
        RootShell.Result r = shell.exec("cat " + paths.speed, 2500);
        return r.ok ? parseInt(r.out, -1) : -1;
    }

    /** Disable the system fan service so pwm_duty is ours. */
    public boolean takeOver() {
        RootShell.Result r = shell.exec("settings put system cooling_fan_enable 0", 3000);
        return r.ok;
    }

    /** Hand control back to the vendor service. */
    public boolean release() {
        RootShell.Result r = shell.exec("settings put system cooling_fan_enable 1", 3000);
        return r.ok;
    }

    private static int clamp(int v) { return Math.max(0, Math.min(100, v)); }

    private static int parseInt(String text, int fallback) {
        if (text == null) return fallback;
        for (String line : text.split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            try { return Integer.parseInt(s); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
