package com.gongmi.fancontrol.core;

/** Locates the fan sysfs node by presence, not by market-name string matching. */
public final class FanPaths {
    public final String base;
    public final String pwm;
    public final String level;
    public final String speed;

    private FanPaths(String base) {
        this.base = base;
        this.pwm = base + "/pwm_duty";
        this.level = base + "/target_level";
        this.speed = base + "/real_speed";
    }

    public static FanPaths discover(RootShell shell) {
        if (shell == null) return null;
        String cmd = "for d in /sys/devices/platform/*/*:xiaomi_fan "
                + "/sys/devices/platform/*/*/*:xiaomi_fan; do "
                + "if [ -d \"$d\" ] && [ -e \"$d/pwm_duty\" ]; then echo \"$d\"; fi; done";
        RootShell.Result r = shell.exec(cmd, 4000);
        if (!r.ok) return null;
        String best = null;
        for (String line : r.out.split("\n")) {
            String path = line.trim();
            if (path.isEmpty()) continue;
            if (best == null) best = path;
            if (path.contains("odm:xiaomi_fan")) {
                best = path;
                break;
            }
        }
        return best == null ? null : new FanPaths(best);
    }
}
