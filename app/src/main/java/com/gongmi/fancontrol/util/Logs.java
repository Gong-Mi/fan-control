package com.gongmi.fancontrol.util;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Bounded in-memory log. No disk I/O on the control path. */
public final class Logs {
    private static final int MAX = 400;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private Logs() {}

    public static void i(String tag, String msg) { add("I", tag, msg); }
    public static void w(String tag, String msg) { add("W", tag, msg); }
    public static void e(String tag, String msg) { add("E", tag, msg); }

    private static void add(String level, String tag, String msg) {
        String line = TIME.format(new Date()) + " " + level + "/" + tag + ": " + msg;
        android.util.Log.println("I".equals(level) ? android.util.Log.INFO
                : ("W".equals(level) ? android.util.Log.WARN : android.util.Log.ERROR),
                "FanControl", line);
        synchronized (LINES) {
            if (LINES.size() >= MAX) LINES.removeFirst();
            LINES.addLast(line);
        }
    }

    public static String dump() {
        StringBuilder sb = new StringBuilder();
        synchronized (LINES) {
            for (String s : LINES) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    public static List<String> snapshot() {
        synchronized (LINES) {
            return new ArrayList<>(LINES);
        }
    }
}
