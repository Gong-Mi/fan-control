package com.gongmi.fancontrol.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thermal zone discovery by `type` string. Zone numbers drift between firmware
 * builds, so nothing here is hardcoded to a zone index.
 */
public final class Thermal {
    public static final int SLOT_CPU = 0;
    public static final int SLOT_SOC = 1;
    public static final int SLOT_GPU = 2;
    public static final int SLOT_BATTERY = 3;
    public static final int SLOT_CHARGER = 4;
    public static final int SLOT_PMIC = 5;
    public static final int SLOT_FAN = 6;
    public static final int SLOT_SHELL = 7;
    public static final int SLOT_COUNT = 8;

    public static final String[] SLOT_NAMES = {
            "CPU 全核峰值", "SoC", "GPU", "电池", "充电 IC", "PMIC", "风扇", "机身"
    };

    public static final int NONE = Integer.MIN_VALUE;

    private final Map<Integer, List<String>> zones = new HashMap<>();

    public boolean discover(RootShell shell) {
        zones.clear();
        String cmd = "for z in /sys/class/thermal/thermal_zone*; do "
                + "printf '%s|' \"${z##*zone}\"; cat \"$z/type\" 2>/dev/null || echo none; echo; done";
        RootShell.Result r = shell.exec(cmd, 6000);
        if (!r.ok) return false;
        for (String line : r.out.split("\n")) {
            int bar = line.indexOf('|');
            if (bar <= 0) continue;
            String zone = line.substring(0, bar).trim();
            String type = line.substring(bar + 1).trim();
            if (zone.isEmpty() || type.isEmpty() || "none".equals(type)) continue;
            int slot = slotFor(type);
            if (slot < 0) continue;
            List<String> list = zones.get(slot);
            if (list == null) {
                list = new ArrayList<>();
                zones.put(slot, list);
            }
            list.add(zone);
        }
        return !zones.isEmpty();
    }

    static int slotFor(String type) {
        String t = type.toLowerCase(Locale.US);
        if (t.startsWith("cpu-")) return SLOT_CPU;
        if (t.startsWith("gpu")) return SLOT_GPU;
        if (t.equals("bms") || t.contains("battery")) return SLOT_BATTERY;
        if (t.contains("charger")) return SLOT_CHARGER;
        if (t.startsWith("pmic")) return SLOT_PMIC;
        if (t.contains("fan")) return SLOT_FAN;
        if (t.startsWith("mtktsap") || t.startsWith("soc-") || t.startsWith("soc_")) return SLOT_SOC;
        if (t.contains("skin") || t.contains("quiet") || t.contains("shell")
                || t.contains("back")) return SLOT_SHELL;
        return -1;
    }

    public int zoneCount(int slot) {
        List<String> list = zones.get(slot);
        return list == null ? 0 : list.size();
    }

    public boolean has(int slot) {
        return zoneCount(slot) > 0;
    }

    /**
     * Reads every zone in the slot in one root command and returns the peak in
     * degrees Celsius, or NONE when no zone produced a plausible value.
     */
    public int read(RootShell shell, int slot) {
        List<String> list = zones.get(slot);
        if (list == null || list.isEmpty()) return NONE;
        StringBuilder cmd = new StringBuilder("for f in");
        for (String z : list) {
            cmd.append(" /sys/class/thermal/thermal_zone").append(z).append("/temp");
        }
        cmd.append("; do cat \"$f\" 2>/dev/null; done");
        RootShell.Result r = shell.exec(cmd.toString(), 4000);
        if (!r.ok) return NONE;
        int max = NONE;
        for (String line : r.out.split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            try {
                long milli = Long.parseLong(s);
                if (milli < 1000 || milli > 200000) continue; // reject -127000 / garbage
                int c = (int) (milli / 1000);
                if (max == NONE || c > max) max = c;
            } catch (NumberFormatException ignored) {
            }
        }
        return max;
    }

    public String summarize() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SLOT_COUNT; i++) {
            sb.append(SLOT_NAMES[i]).append(':').append(zoneCount(i)).append(' ');
        }
        return sb.toString().trim();
    }
}
