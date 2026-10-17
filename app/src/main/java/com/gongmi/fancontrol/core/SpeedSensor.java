package com.gongmi.fancontrol.core;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

/**
 * Reads the fan tachometer straight from the vendor sensor
 * (xiaomi.sensor.fan_speed). No root, no helper daemon, no sysfs writes.
 */
public final class SpeedSensor implements SensorEventListener {
    /** xiaomi.sensor.fan_speed, as reported by sensorservice on MT6989. */
    public static final int TYPE_FAN_SPEED = 33171234;
    private static final long STALE_MS = 3000;

    public interface Listener {
        void onSpeed(int rpm);
    }

    private SensorManager manager;
    private Sensor sensor;
    private Listener listener;
    private volatile int lastRpm = -1;
    private volatile long lastEventMs;

    public boolean start(Context context, Listener l) {
        manager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        if (manager == null) return false;
        for (Sensor s : manager.getSensorList(Sensor.TYPE_ALL)) {
            if (s.getType() == TYPE_FAN_SPEED) {
                sensor = s;
                break;
            }
        }
        if (sensor == null) return false;
        listener = l;
        return manager.registerListener(this, sensor, 200000);
    }

    public void stop() {
        if (manager != null && sensor != null) {
            try { manager.unregisterListener(this, sensor); } catch (Exception ignored) {}
        }
        sensor = null;
        manager = null;
    }

    public boolean available() { return sensor != null; }

    public int lastRpm() { return lastRpm; }

    public boolean fresh() {
        return lastEventMs != 0 && SystemClock.elapsedRealtime() - lastEventMs < STALE_MS;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.values == null || event.values.length == 0) return;
        float v = event.values[0];
        if (Float.isNaN(v) || v < 0 || v > 40000) return;
        lastRpm = Math.round(v);
        lastEventMs = SystemClock.elapsedRealtime();
        Listener l = listener;
        if (l != null) l.onSpeed(lastRpm);
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}
}
