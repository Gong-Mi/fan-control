package com.gongmi.fancontrol.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One long-lived root shell. Every read/write goes through this single process
 * instead of forking `su -c ...` per sysfs access (the old design spawned a
 * root process for every sample).
 */
public final class RootShell {
    private static final String EOF = "\u0000__FC_EOF__";
    private static final String END_PREFIX = "__FC_END_";

    public static final class Result {
        public final boolean ok;
        public final String out;
        public final String error;

        private Result(boolean ok, String out, String error) {
            this.ok = ok;
            this.out = out == null ? "" : out;
            this.error = error == null ? "" : error;
        }

        static Result ok(String out) { return new Result(true, out, ""); }
        static Result fail(String error) { return new Result(false, "", error); }
    }

    private final Object lock = new Object();
    private Process process;
    private BufferedWriter writer;
    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private volatile boolean alive;
    private long seq;

    public Result exec(String command, long timeoutMs) {
        synchronized (lock) {
            if (!ensureStartedLocked()) return Result.fail("root unavailable");
            Result r = runLocked(command, timeoutMs);
            if (!r.ok && r.error.startsWith("timeout")) {
                destroyLocked();
            }
            return r;
        }
    }

    public boolean isAlive() {
        synchronized (lock) {
            return alive;
        }
    }

    public void close() {
        synchronized (lock) {
            destroyLocked();
        }
    }

    private boolean ensureStartedLocked() {
        if (alive && process != null && process.isAlive()) return true;
        destroyLocked();
        try {
            process = new ProcessBuilder("su").redirectErrorStream(true).start();
            writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));
            alive = true;
            final BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()));
            Thread pump = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            lines.offer(line);
                        }
                    } catch (IOException ignored) {
                    } finally {
                        alive = false;
                        lines.offer(EOF);
                    }
                }
            }, "root-shell-reader");
            pump.setDaemon(true);
            pump.start();

            Result hello = runLocked("id -u", 5000);
            if (!hello.ok || !hello.out.trim().contains("0")) {
                destroyLocked();
                return false;
            }
            return true;
        } catch (IOException e) {
            destroyLocked();
            return false;
        }
    }

    private Result runLocked(String command, long timeoutMs) {
        if (!alive || writer == null) return Result.fail("root shell not running");
        long id = ++seq;
        String marker = END_PREFIX + id + "__";
        try {
            writer.write(command);
            writer.write("\n");
            writer.write("echo " + marker + "\n");
            writer.flush();
        } catch (IOException e) {
            destroyLocked();
            return Result.fail("write failed: " + e.getMessage());
        }

        StringBuilder out = new StringBuilder();
        long deadline = System.currentTimeMillis() + Math.max(500, timeoutMs);
        while (true) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                return Result.fail("timeout");
            }
            String line;
            try {
                line = lines.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Result.fail("interrupted");
            }
            if (line == null) return Result.fail("timeout");
            if (EOF.equals(line)) return Result.fail("root shell died");
            if (marker.equals(line.trim())) return Result.ok(out.toString().trim());
            out.append(line).append('\n');
        }
    }

    private void destroyLocked() {
        alive = false;
        if (writer != null) {
            try { writer.close(); } catch (IOException ignored) {}
            writer = null;
        }
        if (process != null) {
            try { process.destroy(); } catch (Exception ignored) {}
            process = null;
        }
        lines.clear();
    }
}
