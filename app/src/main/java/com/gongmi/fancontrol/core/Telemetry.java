package com.gongmi.fancontrol.core;

import java.util.concurrent.CopyOnWriteArrayList;

/** The only channel between the control loop and the UI. */
public final class Telemetry {
    public static final class Snapshot {
        public final int rpm;
        public final int pwm;
        public final int temp;
        public final int targetPwm;
        public final int mode;
        public final int tempSlot;
        public final boolean temperatureValid;
        public final boolean speedFresh;
        public final boolean rootOk;
        public final long timestampMs;
        public final String note;

        public Snapshot(int rpm, int pwm, int temp, int targetPwm, int mode, int tempSlot,
                        boolean temperatureValid, boolean speedFresh, boolean rootOk,
                        long timestampMs, String note) {
            this.rpm = rpm;
            this.pwm = pwm;
            this.temp = temp;
            this.targetPwm = targetPwm;
            this.mode = mode;
            this.tempSlot = tempSlot;
            this.temperatureValid = temperatureValid;
            this.speedFresh = speedFresh;
            this.rootOk = rootOk;
            this.timestampMs = timestampMs;
            this.note = note == null ? "" : note;
        }
    }

    public interface Listener {
        void onSnapshot(Snapshot snapshot);
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile Snapshot last = new Snapshot(
            0, -1, 0, -1, Config.MODE_SYSTEM, Thermal.SLOT_CPU, false, false, false,
            0, "等待数据");

    private Telemetry() {}

    public static Snapshot get() { return last; }

    public static void publish(Snapshot s) {
        last = s;
        for (Listener l : LISTENERS) {
            try { l.onSnapshot(s); } catch (Exception ignored) {}
        }
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }
}
