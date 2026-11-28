package com.gongmi.fancontrol.core;

import android.content.Context;
import android.net.Credentials;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.provider.Settings;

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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** App-side connection. A transport failure is not a request for new root privileges. */
public final class NativeDaemon {
    public static final int EXPECTED_PROTOCOL = 4;
    private static final long STARTUP_MS = 60_000;
    private static final int READ_MS = 2_000;
    private static final int HANDOVER_MS = 9_000;

    public static final class Status {
        public final int pwm, temp, slot, target;
        public final boolean tempValid;
        public final String mode, owner, note;

        private Status(Map<String, String> kv) {
            pwm = "1".equals(kv.get("pv")) ? integer(kv.get("pwm"), -1) : -1;
            temp = integer(kv.get("temp"), 0);
            slot = integer(kv.get("slot"), 0);
            target = integer(kv.get("target"), -1);
            tempValid = "1".equals(kv.get("tv"));
            mode = kv.getOrDefault("mode", "system");
            owner = kv.getOrDefault("owner", "unverified");
            note = kv.getOrDefault("note", "");
        }
    }

    private final Context context;
    private final String socketName;
    private LocalSocket socket;
    private BufferedReader reader;
    private BufferedWriter writer;
    private int peerPid;
    private Process process;
    private long spawnStartedAt, generation;
    private String instance, assetDigest;
    private String problem = "fanctld 未连接";

    public NativeDaemon(Context context) {
        this.context = context.getApplicationContext();
        socketName = "fanctl_v2_" + android.os.Process.myUid();
    }

    /** Only an explicit start/retry (or pre-existing boot opt-in) may launch su. */
    public synchronized boolean ensureStarted(boolean allowLaunch) {
        if (socket != null) return true;
        if (assetDigest == null) {
            try (InputStream in = context.getAssets().open("fanctld")) {
                assetDigest = binaryDigest(in, null);
            } catch (IOException e) {
                problem = "无法读取 APK 内的 fanctld";
                Logs.e("Daemon", problem + ": " + e);
                return false;
            }
        }
        if (connect()) {
            String reply = exchange("VERSION");
            Map<String, String> v = fields(reply);
            int protocol = integer(v.get("proto"), -1);
            if (reply != null && reply.startsWith("OK ") && "fanctld".equals(v.get("name"))) {
                if (matchesVersion(reply, peerPid, assetDigest)) {
                    String token = v.get("pid") + ":" + v.get("born");
                    if (!token.equals(instance)) { instance = token; generation++; }
                    problem = "";
                    return true;
                }
                problem = "旧 fanctld 仍在运行，点状态重试更新";
                if (allowLaunch && retire(protocol)) {
                    disconnect();
                    return launch();
                }
            } else {
                problem = "fanctld 握手无响应或版本未知";
            }
            disconnect();
            return false;
        }
        if (allowLaunch) return launch();
        if (starting()) problem = "等待 Root 授权或 fanctld 启动";
        else if (process != null && !process.isAlive()) problem = "fanctld 已退出，点状态重试 Root";
        else if (process != null) problem = "启动或恢复超时，未自动重试";
        else problem = "fanctld 未连接，点状态重试 Root";
        return false;
    }

    private boolean retire(int protocol) {
        if (protocol != 3 && protocol != EXPECTED_PROTOCOL) return false;
        if (protocol == 3) {
            // v3 could acknowledge a failed handover; verify independently.
            if (!"OK mode=system".equals(exchange("MODE system"))) return false;
            try {
                if (Settings.System.getInt(context.getContentResolver(), "cooling_fan_enable", -1) != 1) {
                    problem = "旧版未确认交还系统，未停止";
                    return false;
                }
            } catch (SecurityException e) {
                problem = "无法核实旧版已交还系统，未停止";
                return false;
            }
        }
        if (!"OK stop".equals(exchange("STOP"))) {
            problem = "旧版未确认退出，未启动新版";
            return false;
        }
        try {
            socket.setSoTimeout(READ_MS);
            if (reader.readLine() == null) return true;
        } catch (IOException ignored) {
            // Unknown outcome: never forcibly kill an older worker.
        }
        problem = "未确认旧版退出，请重试";
        return false;
    }

    private boolean launch() {
        if (process != null && process.isAlive()) {
            // A live supervisor might be restoring the fan after a worker exit.
            problem = starting() ? "等待 Root 授权或 fanctld 启动" : "启动或恢复超时，未重复启动";
            return false;
        }
        if (!installBinary() || !spawn()) problem = "fanctld 启动失败，点状态重试 Root";
        else problem = "等待 Root 授权或 fanctld 启动";
        // The next Service tick tries the socket only.
        return false;
    }

    private boolean starting() {
        return process != null && process.isAlive() && SystemClock.elapsedRealtime() - spawnStartedAt < STARTUP_MS;
    }

    public synchronized String problem() { return problem; }

    public synchronized long spawnGeneration() { return generation; }

    public synchronized String command(String cmd) {
        if (socket == null) return null;
        String reply = exchange(cmd);
        if (reply == null) disconnect();
        return reply;
    }

    public Status status() {
        return parseStatus(command("STATUS"));
    }

    static Status parseStatus(String reply) {
        return reply != null && reply.startsWith("OK ") ? new Status(fields(reply)) : null;
    }

    static boolean matchesVersion(String reply, int peerPid, String expectedDigest) {
        if (reply == null || !reply.startsWith("OK ") || peerPid <= 0) return false;
        Map<String, String> kv = fields(reply);
        return "fanctld".equals(kv.get("name")) && EXPECTED_PROTOCOL == integer(kv.get("proto"), -1)
                && peerPid == integer(kv.get("pid"), -1) && expectedDigest.equals(kv.get("build"))
                && kv.getOrDefault("born", "").matches("[0-9]{1,39}");
    }

    public List<String> history(int n) { return readMulti("HISTORY " + Math.max(1, n)); }

    public List<String> events(int n) { return readMulti("EVENTS " + Math.max(1, n)); }

    private synchronized List<String> readMulti(String cmd) {
        String first = command(cmd);
        if (first == null || !first.startsWith("OK ")) return null;
        int count = integer(fields(first).get("count"), -1);
        if (count < 0 || count > 7200) { disconnect(); return null; }
        List<String> out = new ArrayList<>(count);
        try {
            for (int i = 0; i < count; i++) {
                String line = reader.readLine();
                if (line == null) throw new IOException("short response");
                out.add(line);
            }
            return out;
        } catch (IOException e) {
            disconnect();
            return null;
        }
    }

    /** Closing a UI/Service connection isn't permission to kill the daemon. */
    public synchronized void disconnect() {
        LocalSocket old = socket;
        socket = null;
        reader = null;
        writer = null;
        if (old != null) {
            try { old.close(); } catch (IOException ignored) {}
        }
    }

    private static String binaryDigest(InputStream in, FileOutputStream copy) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) != -1;) {
                digest.update(buf, 0, n);
                if (copy != null) copy.write(buf, 0, n);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest()) {
                hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private boolean installBinary() {
        File out = new File(context.getFilesDir(), "fanctld");
        File tmp = new File(context.getFilesDir(), "fanctld.tmp");
        try (InputStream in = context.getAssets().open("fanctld");
             FileOutputStream fos = new FileOutputStream(tmp)) {
            if (!assetDigest.equals(binaryDigest(in, fos))) throw new IOException("asset changed");
            fos.flush();
            if (!tmp.setExecutable(true, true) || !tmp.renameTo(out)) throw new IOException("cannot publish binary");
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
        // No name-based kill, shell session, or takeover on bootstrapping.
        String path = "'" + binary.getAbsolutePath().replace("'", "'\"'\"'") + "'";
        String cmd = "exec " + path + " --supervise --name " + socketName
                + " --mode system --build-id " + assetDigest
                + " --interval " + Config.intervalMs() + " --slot " + Config.tempSlot()
                + " --app-uid " + android.os.Process.myUid();
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            process = pb.start();
            spawnStartedAt = SystemClock.elapsedRealtime();
            process.getOutputStream().close();
            Logs.i("Daemon", "已请求启动 fanctld");
            return true;
        } catch (IOException e) {
            Logs.e("Daemon", "启动 fanctld 失败: " + e.getMessage());
            return false;
        }
    }

    private boolean connect() {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
            Credentials peer = s.getPeerCredentials();
            if (peer == null || peer.getUid() != 0) throw new IOException("unexpected socket peer");
            s.setSoTimeout(READ_MS);
            reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            peerPid = peer.getPid();
            socket = s;
            return true;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            return false;
        }
    }

    private String exchange(String cmd) {
        try {
            socket.setSoTimeout(cmd.startsWith("MODE ") || cmd.equals("STOP") ? HANDOVER_MS : READ_MS);
            writer.write(cmd);
            writer.write('\n');
            writer.flush();
            return reader.readLine();
        } catch (IOException e) {
            return null;
        }
    }

    private static Map<String, String> fields(String line) {
        Map<String, String> kv = new HashMap<>();
        if (line != null) for (String token : line.split(" ")) {
            int eq = token.indexOf('=');
            if (eq > 0) kv.put(token.substring(0, eq), token.substring(eq + 1));
        }
        return kv;
    }

    private static int integer(String value, int fallback) {
        if (value == null) return fallback;
        try { return Integer.parseInt(value); } catch (NumberFormatException e) { return fallback; }
    }
}
