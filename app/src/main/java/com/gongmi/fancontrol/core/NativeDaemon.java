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
    /** Must match fanctld's PROTOCOL const; bump together with native. */
    public static final int EXPECTED_PROTOCOL = 3;

    public static final class Status {
        public final int pwm;
        public final int temp;
        public final int tempMilli;
        public final int slot;
        public final int target;
        public final boolean tempValid;
        public final String mode;
        public final String note;

        Status(int pwm, int temp, int tempMilli, int slot, int target, boolean tempValid,
               String mode, String note) {
            this.pwm = pwm;
            this.temp = temp;
            this.tempMilli = tempMilli;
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
    /** 每次 spawn() 成功 +1；FanService 用它检测 daemon 进程换代并重置落盘游标。 */
    private long spawnGeneration;

    public NativeDaemon(Context context) {
        this.context = context.getApplicationContext();
        this.socketName = "fanctl_v2_" + android.os.Process.myUid();
    }

    public synchronized boolean ensureStarted() {
        if (isConnected()) return true;
        // 守护进程常驻：先直接连 socket，能连上就不需要再拉 su。
        if (connect()) {
            // 版本握手：连上的可能是更新前留下的旧 daemon（协议不同），
            // mismatch 时用 socket 让它自退（STOP 不需要 su），下一轮重新拉新二进制。
            if (protocolMatches()) return true;
            Logs.w("Daemon", "fanctld 协议不匹配，发送 STOP 重新拉起");
            commandLocked("STOP");
            closeQuietly(false);
            try { Thread.sleep(300); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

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

    /** After connect(): true if the running daemon speaks our protocol. */
    private boolean protocolMatches() {
        String v = commandLocked("VERSION");
        if (v == null) return false; // 老 daemon 不认识 VERSION → 视为陈旧
        try {
            int proto = parseKv(v).get("proto") == null
                    ? -1 : Integer.parseInt(parseKv(v).get("proto"));
            return proto == EXPECTED_PROTOCOL;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static java.util.Map<String, String> parseKv(String line) {
        java.util.Map<String, String> kv = new HashMap<>();
        for (String token : line.split(" ")) {
            int eq = token.indexOf('=');
            if (eq > 0) kv.put(token.substring(0, eq), token.substring(eq + 1));
        }
        return kv;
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
        Map<String, String> kv = parseKv(line);
        try {
            return new Status(
                    parseInt(kv.get("pwm"), 0),
                    parseInt(kv.get("temp"), 0),
                    parseInt(kv.get("tm"), -1),
                    parseInt(kv.get("slot"), 0),
                    parseInt(kv.get("target"), -1),
                    "1".equals(kv.get("tv")),
                    kv.containsKey("mode") ? kv.get("mode") : "auto",
                    kv.containsKey("note") ? kv.get("note") : "");
        } catch (Exception e) {
            return null;
        }
    }

    /** Latched daemon-side state; used to resync after reconnect. */
    public static final class DaemonState {
        public final String mode;
        public final int manualPwm;
        public final boolean boost;
        public final boolean suspended;
        public final int slot;
        public final long intervalMs;

        DaemonState(String mode, int manualPwm, boolean boost, boolean suspended,
                    int slot, long intervalMs) {
            this.mode = mode;
            this.manualPwm = manualPwm;
            this.boost = boost;
            this.suspended = suspended;
            this.slot = slot;
            this.intervalMs = intervalMs;
        }
    }

    public DaemonState state() {
        String line = command("STATE");
        if (line == null || !line.startsWith("OK ")) return null;
        Map<String, String> kv = parseKv(line);
        try {
            return new DaemonState(
                    kv.getOrDefault("mode", "auto"),
                    parseInt(kv.get("manual"), 51),
                    "1".equals(kv.get("boost")),
                    "1".equals(kv.get("susp")),
                    parseInt(kv.get("slot"), 0),
                    parseLong(kv.get("interval"), 1000));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Latest n history lines ("t=.. tm=.. pwm=.. note=.. p=.."), oldest first;
     * null if the daemon has none (old protocol or read failure).
     * Callers must run on the owning handler thread: the multi-line response is
     * read outside the method lock, so concurrent commands would interleave.
     */
    public java.util.List<String> history(int n) {
        return readMulti("HISTORY " + Math.max(1, n));
    }

    /** Latest n event lines ("t=.. ev=.. d=.."), oldest first. Same thread rule as history(). */
    public java.util.List<String> events(int n) {
        return readMulti("EVENTS " + Math.max(1, n));
    }

    private java.util.List<String> readMulti(String cmd) {
        String first = command(cmd);
        if (first == null || !first.startsWith("OK ")) return null;
        int count;
        try {
            count = Integer.parseInt(parseKv(first).getOrDefault("count", "0"));
        } catch (NumberFormatException e) {
            return null;
        }
        java.util.List<String> out = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            try {
                String l = reader.readLine();
                if (l == null) break;
                out.add(l);
            } catch (IOException e) {
                break;
            }
        }
        return out;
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

    /** 每次成功 spawn 一个新 daemon 进程 +1；进程换代时调用方应丢弃按旧进程解释的游标。 */
    public long spawnGeneration() {
        return spawnGeneration;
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
        // 先杀掉所有残留 fanctld（重装后 UID 变化会让旧 daemon 绑在连不上的
        // 旧名字上成为孤儿；二进制路径不变，pidof 能全部找到）。旧 socket 名
        // 随进程退出释放，新实例 bind 不会撞名。此时新的还没启动，误杀不存在。
        String cmd = "kill -TERM $(pidof fanctld) 2>/dev/null; sleep 0.3; exec "
                + binary.getAbsolutePath()
                + " --name " + socketName
                + " --interval " + Config.intervalMs()
                + " --mode " + modeName(Config.mode())
                + " --slot " + Config.tempSlot()
                // daemon 以 root 运行，getuid() 是 0；必须显式告诉它哪个 uid 被授权，
                // 否则鉴权会把真正的客户端（本应用）挡在 socket 外面。
                + " --app-uid " + android.os.Process.myUid();
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            // 不再丢到 /dev/null：su 的 "Cannot connect to daemon" 是排障的唯一线索。
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            process = pb.start();
            spawnStartedAt = SystemClock.elapsedRealtime();
            spawnGeneration++;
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

    private static long parseLong(String s, long fallback) {
        if (s == null) return fallback;
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return fallback; }
    }

    private static String modeName(int mode) {
        if (mode == Config.MODE_MANUAL) return "manual";
        if (mode == Config.MODE_SYSTEM) return "system";
        return "auto";
    }
}
