package com.gongmi.fancontrol.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Temperature -> PWM curve. Pure Java on purpose: it is the piece most likely
 * to break silently, so it must be unit-testable without Android.
 */
public final class Curve {
    public static final float MIN_TEMP = 20f;
    public static final float MAX_TEMP = 110f;
    public static final int MIN_POINTS = 2;
    public static final int MAX_POINTS = 12;

    public static final class Point {
        public float temp;
        public float pwm;

        public Point(float temp, float pwm) {
            this.temp = temp;
            this.pwm = pwm;
        }

        public Point copy() { return new Point(temp, pwm); }
    }

    private final ArrayList<Point> points = new ArrayList<>();

    public Curve(List<Point> src) {
        if (src != null) {
            for (Point p : src) points.add(p.copy());
        }
    }

    public static Curve defaults() {
        return new Curve(list(
                35, 0,
                40, 30,
                45, 55,
                50, 75,
                55, 88,
                60, 100,
                75, 100));
    }

    public static Curve quiet() {
        return new Curve(list(
                38, 0,
                45, 25,
                52, 45,
                60, 65,
                70, 85,
                80, 100));
    }

    public static Curve balanced() {
        return defaults();
    }

    public static Curve performance() {
        return new Curve(list(
                30, 35,
                38, 55,
                45, 70,
                50, 82,
                55, 92,
                60, 100,
                75, 100));
    }

    private static List<Point> list(float... pairs) {
        ArrayList<Point> out = new ArrayList<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            out.add(new Point(pairs[i], pairs[i + 1]));
        }
        return out;
    }

    public List<Point> points() {
        ArrayList<Point> out = new ArrayList<>();
        for (Point p : points) out.add(p.copy());
        return out;
    }

    public int size() { return points.size(); }

    public Point get(int i) { return points.get(i); }

    /** Linear interpolation, clamped at both ends. Returns 0 for an unusable curve. */
    public int pwmAt(float temp) {
        if (points.size() < 2) return 0;
        if (temp <= points.get(0).temp) return Math.round(clampPwm(points.get(0).pwm));
        int last = points.size() - 1;
        if (temp >= points.get(last).temp) return Math.round(clampPwm(points.get(last).pwm));
        for (int i = 0; i < last; i++) {
            Point a = points.get(i);
            Point b = points.get(i + 1);
            if (temp >= a.temp && temp <= b.temp) {
                if (b.temp == a.temp) return Math.round(clampPwm(b.pwm));
                float t = (temp - a.temp) / (b.temp - a.temp);
                return Math.round(clampPwm(a.pwm + t * (b.pwm - a.pwm)));
            }
        }
        return 0;
    }

    /** @return null when valid, otherwise a user-facing reason. */
    public String validate() {
        if (points.size() < MIN_POINTS) return "至少需要两个节点";
        if (points.size() > MAX_POINTS) return "节点过多";
        for (Point p : points) {
            if (p.temp < MIN_TEMP || p.temp > MAX_TEMP) return "温度需在 20-110°C";
            if (p.pwm < 0 || p.pwm > 100) return "PWM 需在 0-100";
        }
        for (int i = 1; i < points.size(); i++) {
            Point a = points.get(i - 1);
            Point b = points.get(i);
            if (b.temp <= a.temp) return "温度必须严格递增";
            if (b.pwm < a.pwm) return "PWM 不能随温度下降";
        }
        return null;
    }

    public Curve sortedCopy() {
        ArrayList<Point> copy = new ArrayList<>(points);
        Collections.sort(copy, new Comparator<Point>() {
            @Override public int compare(Point a, Point b) { return Float.compare(a.temp, b.temp); }
        });
        return new Curve(copy);
    }

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < points.size(); i++) {
            Point p = points.get(i);
            if (i > 0) sb.append(';');
            sb.append(trim(p.temp)).append(',').append(trim(p.pwm));
        }
        return sb.toString();
    }

    public static Curve parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        ArrayList<Point> out = new ArrayList<>();
        for (String part : raw.split(";")) {
            String[] xy = part.split(",");
            if (xy.length != 2) continue;
            try {
                float t = Float.parseFloat(xy[0].trim());
                float p = Float.parseFloat(xy[1].trim());
                if (Float.isNaN(t) || Float.isNaN(p)) continue;
                out.add(new Point(t, p));
            } catch (NumberFormatException ignored) {
            }
        }
        if (out.size() < MIN_POINTS) return null;
        Curve c = new Curve(out).sortedCopy();
        return c.validate() == null ? c : null;
    }

    private static float clampPwm(float v) { return Math.max(0f, Math.min(100f, v)); }

    private static String trim(float v) {
        if (Math.abs(v - Math.round(v)) < 0.001f) return Integer.toString(Math.round(v));
        return String.format(Locale.US, "%.1f", v);
    }
}
