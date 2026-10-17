package com.gongmi.fancontrol.core;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;

import com.gongmi.fancontrol.util.Logs;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Client for the root-side `fanctld` daemon. The daemon owns the polling loop,
 * thermal reads and PWM writes; this class only sends config and asks STATUS.
 * No shell command runs per tick.
 */
public final class NativeDaemon {
    public static final class Status {
        public final int pwm;
        public final int temp;
        public final int slot;
        public final int target;
        public final boolean tempValid;
        public final String mode;
        public final String note;

        Status(int pwm, int temp, int slot, int target, boolean tempValid,
               String mode, String note) {
            this.pwm = pwm;
            this.temp = temp;
            this.slot = slot;
            this.target = target;
            this.tempValid = tempValid;
            this.mode = mode;
            this.note = note;
        }
    }

    private final Context context;
    private final String socketName;

    /** su 启动后等待 socket 的上限；超时说明授权或 magiskd 异常，进入冷却。 */
    private static final long SPAWN_TIMEOUT_MS = 60_000;
    /** 失败后的自动重试冷却，避免反复拉起 su 造成重复授权弹窗。 */
    private static final long RETRY_COOLDOWN_MS = 60_000;

    private LocalSocket socket;
    private BufferedReader reader;
    private BufferedWriter writer;
    private Process process;
    private long lastAttemptMs;
    private long spawnStartedAt;
    private long cooldownUntil;

    public NativeDaemon(Context context) {
        this.context = context.getApplicationContext();
        this.socketName = "fanctl_v2_" + android.os.Process.myUid();
    }

    public synchronized boolean ensureStarted() {
        if (isConnected()) return true;
        // 守护进程常驻：先直接连 socket，能连上就不需要再拉 su。
        if (connect()) return true;

        long now = SystemClock.elapsedRealtime();
        if (now < cooldownUntil) return false;

        if (process != null) {
            if (process.isAlive()) {
                // 已经在等待授权/启动，绝不再拉第二个 su。
                if (now - spawnStartedAt < SPAWN_TIMEOUT_MS) return false;
                Logs.e("Daemon", "su 启动超时 " + SPAWN_TIMEOUT_MS + "ms，终止并冷却");
                process.destroy();
                process = null;
                cooldownUntil = now + RETRY_COOLDOWN_MS;
                return false;
            }
            process = null;
        }

        if (now - lastAttemptMs < 3000) return false;
        lastAttemptMs = now;

        if (!installBinary()) return false;
        if (!spawn()) {
            cooldownUntil = now + RETRY_COOLDOWN_MS;
            return false;
        }

        for (int i = 0; i < 40; i++) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (connect()) return true;
        }
        // 4s 内没连上：进程可能还在等用户点授权。保持进程不动，
        // 由下一次调用的超时逻辑统一处理，避免重复 su 弹窗。
        if (process != null && !process.isAlive()) {
            process = null;
            cooldownUntil = SystemClock.elapsedRealtime() + RETRY_COOLDOWN_MS;
        }
        return false;
    }

    /** 用户手动点“重试 Root”时清除冷却；自动轮询不会调用。 */
    public synchronized void resetBackoff() {
        cooldownUntil = 0;
        lastAttemptMs = 0;
    }

    /** su 已拉起但还在等授权/连 socket，用于 UI 区分“等待授权”和“失败”。 */
    public synchronized boolean isStarting() {
        return process != null && process.isAlive()
                && SystemClock.elapsedRealtime() - spawnStartedAt < SPAWN_TIMEOUT_MS;
    }

    public synchronized String command(String cmd) {
        if (!ensureStarted()) return null;
        String response = commandLocked(cmd);
        if (response == null) closeQuietly(false);
        return response;
    }

    public Status status() {
        String line = command("STATUS");
        if (line == null || !line.startsWith("OK ")) return null;
        Map<String, String> kv = new HashMap<>();
        for (String token : line.split(" ")) {
            int eq = token.indexOf('=');
            if (eq > 0) kv.put(token.substring(0, eq), token.substring(eq + 1));
        }
        try {
            return new Status(
                    parseInt(kv.get("pwm"), 0),
                    parseInt(kv.get("temp"), 0),
                    parseInt(kv.get("slot"), 0),
                    parseInt(kv.get("target"), -1),
                    "1".equals(kv.get("tv")),
                    kv.containsKey("mode") ? kv.get("mode") : "auto",
                    kv.containsKey("note") ? kv.get("note") : "");
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized void stop() {
        if (isConnected()) {
            commandLocked("STOP");
        }
        closeQuietly(true);
    }

    public synchronized boolean isConnected() {
        return socket != null && socket.isConnected();
    }

    private boolean installBinary() {
        File out = new File(context.getFilesDir(), "fanctld");
        // 先写临时文件再原子替换：直接截断正在运行的二进制会让旧进程 SIGBUS。
        File tmp = new File(context.getFilesDir(), "fanctld.tmp");
        try (InputStream in = context.getAssets().open("fanctld");
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) fos.write(buffer, 0, n);
            fos.flush();
            tmp.setExecutable(true, false);
            if (!tmp.renameTo(out)) {
                Logs.e("Daemon", "替换 fanctld 失败");
                return false;
            }
            return true;
        } catch (IOException e) {
            Logs.e("Daemon", "释放 fanctld 失败: " + e.getMessage());
            tmp.delete();
            return false;
        }
    }

    private boolean spawn() {
        File binary = new File(context.getFilesDir(), "fanctld");
        File log = new File(context.getFilesDir(), "fanctld.log");
        if (log.length() > 64 * 1024) log.delete();
        String cmd = "exec " + binary.getAbsolutePath()
                + " --name " + socketName
                + " --interval " + Config.intervalMs()
                + " --mode " + modeName(Config.mode())
                + " --slot " + Config.tempSlot();
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            // 不再丢到 /dev/null：su 的 "Cannot connect to daemon" 是排障的唯一线索。
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            process = pb.start();
            spawnStartedAt = SystemClock.elapsedRealtime();
            Logs.i("Daemon", "启动 fanctld: " + cmd);
            return true;
        } catch (IOException e) {
            Logs.e("Daemon", "启动 fanctld 失败: " + e.getMessage());
            return false;
        }
    }

    private boolean connect() {
        closeSocket();
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(2000);
            socket = s;
            reader = new BufferedReader(new InputStreamReader(
                    s.getInputStream(), StandardCharsets.UTF_8));
            writer = new BufferedWriter(new OutputStreamWriter(
                    s.getOutputStream(), StandardCharsets.UTF_8));
            String hello = commandLocked("STATUS");
            if (hello != null && hello.startsWith("OK ")) return true;
            closeSocket();
            return false;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            return false;
        }
    }

    private String commandLocked(String cmd) {
        if (writer == null || reader == null) return null;
        try {
            writer.write(cmd);
            writer.write("\n");
            writer.flush();
            return reader.readLine();
        } catch (IOException e) {
            return null;
        }
    }

    private void closeSocket() {
        if (reader != null) {
            try { reader.close(); } catch (IOException ignored) {}
            reader = null;
        }
        if (writer != null) {
            try { writer.close(); } catch (IOException ignored) {}
            writer = null;
        }
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
            socket = null;
        }
    }

    private void closeQuietly(boolean killProcess) {
        closeSocket();
        if (killProcess && process != null) {
            try {
                if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroy();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroy();
            } catch (Exception ignored) {
                process.destroy();
            }
            process = null;
        }
    }

    private static int parseInt(String s, int fallback) {
        if (s == null) return fallback;
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return fallback; }
    }

    private static String modeName(int mode) {
        if (mode == Config.MODE_MANUAL) return "manual";
        if (mode == Config.MODE_SYSTEM) return "system";
        return "auto";
    }
}
