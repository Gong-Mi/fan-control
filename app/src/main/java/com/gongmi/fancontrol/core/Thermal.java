package com.gongmi.fancontrol.core;

/**
 * Slot constants shared with fanctld. No sysfs access here: the daemon owns
 * thermal discovery and polling.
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

    private Thermal() {}
}
