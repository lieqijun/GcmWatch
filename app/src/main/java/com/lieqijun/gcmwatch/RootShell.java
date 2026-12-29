package com.lieqijun.gcmwatch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * root 命令执行器。
 *
 * 两条路：
 *
 *  1) 常驻会话（首选）。8 秒一轮的轮询如果每次都 fork 一次 su，光是 Magisk 的授权握手
 *     + exec 就够呛，一天上万次。这里开一个常驻的 root shell，命令直接写进它的 stdin，
 *     用哨兵行取回退出码，单条命令的成本从「一次进程创建」降到「一次管道写入」。
 *     会话一旦异常（su 被收回、shell 意外退出、命令超时）立刻作废，本进程后续全部退回
 *     一次性 su —— 也就是 v1.7 的成熟路径，不会因为优化把功能搞坏。
 *
 *  2) 一次性 su（兜底）。fork su -c 跑完即走，用于会话建不起来的时候。
 *
 * 命名空间问题见 wrap()：Android 11 起每个 app 进程有自己的 mount namespace，
 * /data/data 被 tmpfs 盖住，su 是 app 的子进程、继承的是这个 namespace，
 * 所以 uid=0 也看不见别的 app 的目录，必须先 nsenter 到 init 的 namespace。
 * 常驻会话在建会话时就把 shell 放进 init namespace，之后每条命令都省掉这层包装。
 */
final class RootShell {

    /** su 二进制不存在（IOException） */
    static final int EXIT_NO_BINARY = -2;

    /** 命令超时 */
    static final int EXIT_TIMEOUT = -1;

    /** su 的常见位置；Magisk / KernelSU / APatch / 系统自带 */
    static final String[] SU_CANDIDATES = {
            "su",
            "/system/bin/su",
            "/debug_ramdisk/su",
            "/system/xbin/su",
            "/sbin/su",
            "/data/adb/magisk/su",
            "/data/adb/ap/bin/su",
            "/data/adb/ksu/bin/su"
    };

    /** 首次授权要等用户在弹窗里点「允许」，所以不能太短 */
    private static final int TIMEOUT_SEC = 40;

    /** 会话里跑的都是 stat/cat 这种毫秒级命令，超时说明 shell 已经废了 */
    private static final int SESSION_TIMEOUT_SEC = 15;

    private static final byte[] LF = {'\n'};

    /** 哨兵前缀：带随机量，二进制内容几乎不可能撞上 */
    private static final String MARK = "@@GCMW" + Long.toHexString(System.nanoTime()) + "@@";

    static final class Result {
        final int code;
        final byte[] out;
        final String err;

        Result(int code, byte[] out, String err) {
            this.code = code;
            this.out = out == null ? new byte[0] : out;
            this.err = err == null ? "" : err;
        }

        boolean ok() {
            return code == 0;
        }

        String text() {
            return new String(out, StandardCharsets.UTF_8);
        }
    }

    private RootShell() {
    }

    // ---------------- 对外入口 ----------------

    /**
     * 执行一条 root 命令。会话可用走会话，否则走一次性 su。
     */
    static Result run(String cmd) {
        Session s = session();
        if (s != null) {
            Result r = s.exec(cmd);
            if (r != null) {
                return r;
            }
            // 会话在这一刻废了：作废它，下面用一次性 su 把这条命令重跑一遍
            dropSession();
        }
        return execRaw(wrap(cmd));
    }

    /**
     * 一次调用取回多个文件的内容（二进制安全）。
     * 主库 / -wal / -shm 必须尽量是同一时刻的，分三次 su 抓到的快照容易错位，
     * 合到一条命令里既快又更接近一致。
     *
     * @return 与 paths 等长的数组，取不到的项是空数组
     */
    static byte[][] catMany(String... paths) {
        final String mark = MARK + "F" + Long.toHexString(System.nanoTime()) + "@@";
        StringBuilder cmd = new StringBuilder();
        for (int i = 0; i < paths.length; i++) {
            cmd.append("printf '\\n").append(mark).append(i).append("\\n'; ");
            cmd.append("cat ").append(sq(paths[i])).append(" 2>/dev/null; ");
        }
        cmd.append("true");
        byte[] all = run(cmd.toString()).out;

        byte[][] out = new byte[paths.length][];
        int pos = 0;
        for (int i = 0; i < paths.length; i++) {
            byte[] head = ("\n" + mark + i + "\n").getBytes(StandardCharsets.UTF_8);
            int start = indexOf(all, head, pos);
            if (start < 0) {
                out[i] = new byte[0];
                continue;
            }
            start += head.length;
            int end = all.length;
            if (i + 1 < paths.length) {
                byte[] next = ("\n" + mark + (i + 1) + "\n").getBytes(StandardCharsets.UTF_8);
                int n = indexOf(all, next, start);
                if (n >= 0) {
                    end = n;
                }
            }
            byte[] part = new byte[end - start];
            System.arraycopy(all, start, part, 0, part.length);
            out[i] = part;
            pos = start;
        }
        return out;
    }

    /** 快速判断 root 是否可用 */
    static boolean available() {
        Result r = run("id");
        return r.ok() && r.text().contains("uid=0");
    }

    /** 诊断用：当前走的是常驻会话还是一次性 su */
    static String mode() {
        if (session() != null) {
            return "常驻 shell";
        }
        return sessionBroken ? "一次性 su" : "su";
    }

    /**
     * 让下一次 run() 重新探测：用户点顶部那行重测、或授权被改动后调用。
     * 常驻会话不在这里拆：活着的 shell 本身就是 root，拆了重建反而要多一次 su 往返；
     * 真死了的话 session() 自己会发现并重建。
     */
    static void resetProbe() {
        needNs = null;
        sessionBroken = false;
    }

    // ---------------- 一次性 su ----------------

    private static final String PROBE = "GCMWATCH_NSPROBE";

    /** null = 还没探测过 */
    private static Boolean needNs;

    /**
     * Android 11 起每个 app 进程都在自己的 mount namespace 里，
     * /data/data、/data/user、/data/user_de 都被 tmpfs 盖住，只把本 app 自己的目录
     * bind 回来。su 是在 app 进程里 fork 的，**继承的正是 app 的 namespace**，
     * 所以哪怕 uid=0，`ls /data/data/com.google.android.gms/...` 也只能得到
     * No such file or directory —— 路径在这个 namespace 里根本不存在。
     *
     * 所以先用 nsenter 切到 init(PID 1) 的 mount namespace 再跑，才是真的全局视角。
     * 探不到 nsenter 的机器（老系统 / su 不给 CAP_SYS_ADMIN）自动退回原样执行。
     */
    private static boolean needNs() {
        if (needNs != null) {
            return needNs;
        }
        Result plain = execRaw("echo " + PROBE);
        if (!plain.ok() || !plain.text().contains(PROBE)) {
            // su 本身不通，由 diagnose() 去报「未授权」，这里不做判断
            needNs = Boolean.FALSE;
            return needNs;
        }
        Result ns = execRaw("nsenter -t 1 -m -- echo " + PROBE);
        needNs = ns.ok() && ns.text().contains(PROBE);
        return needNs;
    }

    private static String wrap(String cmd) {
        if (!needNs()) {
            return cmd;
        }
        // toybox 的 nsenter 需要显式给 shell，否则分号、管道都没人解释
        return "nsenter -t 1 -m -- /system/bin/sh -c " + sq(cmd);
    }

    private static Result execRaw(String cmd) {
        Result last = null;
        for (int i = 0; i < SU_CANDIDATES.length; i++) {
            Result r = runOnce(SU_CANDIDATES[i], cmd);
            if (r.code != EXIT_NO_BINARY) {
                return r;
            }
            last = r;
        }
        // 所有绝对路径都 exec 失败：可能是本进程的 PATH / mount namespace 里看不到 su
        // （Magisk 的 DenyList、LSPosed 注入后的 unmount 都会造成这个现象）。
        // 再借 sh 找一次，sh 有自己的 PATH。
        Result viaSh = runOnce("/system/bin/sh", "su -c " + sq(cmd));
        if (viaSh.code != EXIT_NO_BINARY && viaSh.code != 127) {
            return viaSh;
        }
        return last == null ? new Result(EXIT_NO_BINARY, new byte[0], "su not found") : last;
    }

    /** 单引号包裹，内部单引号按 shell 规则转义 */
    private static String sq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static Result runOnce(String binary, String cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(binary, "-c", cmd);
            pb.redirectErrorStream(false);
            p = pb.start();

            // 两个流都必须各自起线程抽干：
            // 以前 stdout 在调用线程里 drain，进程一旦卡住这里就永远阻塞，
            // 下面的 waitFor(TIMEOUT) 根本没机会执行 —— 超时形同虚设。
            final InputStream es = p.getErrorStream();
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            Thread errThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    drain(es, errBuf);
                }
            });
            errThread.setDaemon(true);
            errThread.start();

            final InputStream is = p.getInputStream();
            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            Thread outThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    drain(is, outBuf);
                }
            });
            outThread.setDaemon(true);
            outThread.start();

            if (!p.waitFor(TIMEOUT_SEC, TimeUnit.SECONDS)) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
                return new Result(EXIT_TIMEOUT, outBuf.toByteArray(), "timeout");
            }
            joinQuietly(outThread, 1500);
            joinQuietly(errThread, 1500);
            return new Result(p.exitValue(), outBuf.toByteArray(),
                    new String(errBuf.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            // su 二进制不存在
            return new Result(EXIT_NO_BINARY, new byte[0], String.valueOf(e));
        } catch (Throwable t) {
            return new Result(-1, new byte[0], String.valueOf(t));
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void joinQuietly(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void drain(InputStream in, ByteArrayOutputStream out) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 常驻会话 ----------------

    /**
     * 会话建不起来后冷却一段时间再试，避免每轮轮询都白等一次授权超时，
     * 又不至于因为一次瞬时失败就永远放弃常驻会话（每轮退回 fork su 很贵）。
     */
    private static final long SESSION_RETRY_MS = 60_000L;

    private static volatile boolean sessionBroken;
    private static volatile long sessionBrokenAt;

    private static volatile Session session;

    private static final Object SESSION_LOCK = new Object();

    private static Session session() {
        if (sessionBroken) {
            if (System.currentTimeMillis() - sessionBrokenAt < SESSION_RETRY_MS) {
                return null;
            }
            sessionBroken = false;   // 冷却结束，再给一次机会
        }
        Session s = session;
        if (s != null && !s.dead) {
            return s;
        }
        synchronized (SESSION_LOCK) {
            if (sessionBroken) {
                return null;
            }
            if (session != null && !session.dead) {
                return session;
            }
            Session fresh = openSession();
            if (fresh == null) {
                sessionBroken = true;
                sessionBrokenAt = System.currentTimeMillis();
                return null;
            }
            session = fresh;
            return fresh;
        }
    }

    static void dropSession() {
        synchronized (SESSION_LOCK) {
            if (session != null) {
                session.kill();
                session = null;
            }
        }
    }

    /**
     * 当前常驻会话是不是「只能看见自己」的退化会话（落在应用自己的 namespace 里）。
     * 建会话时已经拦了一道，这里留给兜底：万一还是混进来，调用方拆掉重建即可。
     * 只在已经存在会话时才探测，不会为了这个问题额外 fork su。
     */
    static boolean sessionIsolated() {
        Session s = session;
        if (s == null || s.dead) {
            return false;
        }
        Result r = s.exec("ls /data/data 2>/dev/null | wc -l");
        if (r == null) {
            return false;   // 会话死了，下次 run() 自己会重建
        }
        return parseInt(r.text()) <= 1;
    }

    /**
     * 建会话：优先把 shell 直接放进 init 的 namespace，失败再退到普通 shell。
     * 用 `id` 探一次，既验证 su 是否真的给了 uid=0，也验证 shell 读不读 stdin。
     */
    private static Session openSession() {
        String[] shells = {
                "nsenter -t 1 -m -- /system/bin/sh",
                "/system/bin/sh"
        };
        for (int i = 0; i < shells.length; i++) {
            Session s = startSession(shells[i]);
            if (s == null) {
                continue;
            }
            Result probe = s.exec("id");
            if (probe == null || !probe.ok() || !probe.text().contains("uid=0")) {
                s.kill();
                continue;
            }
            // 关键校验：会话必须在全局 mount namespace 里。
            // 退化的 /system/bin/sh 会落在应用自己的 namespace 里 —— uid 照样是 0，
            // 但 /data/data 被 tmpfs 盖住，只看得见自己的目录，于是
            // 「[ -f /data/data/<gms>/databases/gcmstatus ]」永远为假，
            // 界面就变成「root 已授权 · 没找到 gcmstatus」。
            // 这种会话不会自己失效，一旦建成就一直错下去，所以建的时候就得拦掉。
            Result vis = s.exec("ls /data/data 2>/dev/null | wc -l");
            if (vis == null || parseInt(vis.text()) <= 1) {
                s.kill();
                continue;
            }
            return s;
        }
        return null;
    }

    private static Session startSession(String shellCmd) {
        for (int i = 0; i < SU_CANDIDATES.length; i++) {
            try {
                ProcessBuilder pb = new ProcessBuilder(SU_CANDIDATES[i], "-c", shellCmd);
                pb.redirectErrorStream(false);
                Session s = new Session(pb.start());
                s.start();
                return s;
            } catch (IOException e) {
                // 这个 su 不存在，试下一个
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** 常驻 root shell：一条命令 = 往 stdin 写一行 + 等哨兵行 */
    private static final class Session {

        private final Process process;

        /** 保护 out 与 dead，同时充当 exec 的等待锁 */
        private final Object lock = new Object();

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private volatile boolean dead;

        private long seq;

        Session(Process p) {
            this.process = p;
        }

        void start() {
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[8192];
                    InputStream is = process.getInputStream();
                    try {
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            synchronized (lock) {
                                out.write(buf, 0, n);
                                lock.notifyAll();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        synchronized (lock) {
                            dead = true;
                            lock.notifyAll();
                        }
                    }
                }
            }, "gcm-root-reader");
            reader.setDaemon(true);
            reader.start();

            // stderr 单独抽干：不抽会把 shell 的 stderr 缓冲写满，进程就卡住了
            Thread err = new Thread(new Runnable() {
                @Override
                public void run() {
                    drain(process.getErrorStream(), new ByteArrayOutputStream());
                }
            }, "gcm-root-err");
            err.setDaemon(true);
            err.start();
        }

        /** 返回 null 表示会话已废，调用方应退回一次性 su */
        Result exec(String cmd) {
            final String mark = MARK + (++seq) + "@@";
            synchronized (lock) {
                if (dead) {
                    return null;
                }
                try {
                    OutputStream os = process.getOutputStream();
                    // 命令 + 一行哨兵。printf 前的 \n 保证哨兵独占一行，
                    // 即使上一条命令的输出没有换行结尾也不会粘在一起。
                    os.write((cmd + "\nprintf '\\n" + mark + " %s\\n' \"$?\"\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (Throwable t) {
                    kill();
                    return null;
                }

                final byte[] head = ("\n" + mark).getBytes(StandardCharsets.UTF_8);
                final long deadline = System.currentTimeMillis() + SESSION_TIMEOUT_SEC * 1000L;
                while (true) {
                    if (dead) {
                        return null;
                    }
                    byte[] buf = out.toByteArray();
                    int at = indexOf(buf, head, 0);
                    if (at >= 0) {
                        int tail = indexOf(buf, LF, at + head.length);
                        if (tail >= 0) {
                            int code = parseInt(new String(buf, at + head.length,
                                    tail - at - head.length, StandardCharsets.UTF_8));
                            byte[] data = new byte[at];
                            System.arraycopy(buf, 0, data, 0, at);
                            out.reset();
                            out.write(buf, tail + 1, buf.length - tail - 1);
                            return new Result(code, data, "");
                        }
                    }
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        // 命令卡住了：会话已经被污染，直接作废
                        kill();
                        return new Result(EXIT_TIMEOUT, new byte[0], "timeout");
                    }
                    try {
                        lock.wait(Math.min(left, 250));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        kill();
                        return null;
                    }
                }
            }
        }

        void kill() {
            dead = true;
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    // ---------------- 工具 ----------------

    private static int parseInt(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        if (needle.length == 0 || hay.length < needle.length) {
            return -1;
        }
        int last = hay.length - needle.length;
        for (int i = Math.max(0, from); i <= last; i++) {
            if (hay[i] != needle[0]) {
                continue;
            }
            boolean hit = true;
            for (int j = 1; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                return i;
            }
        }
        return -1;
    }

    /** 把 root 那边的文件内容抓成本地文件，返回是否成功 */
    static boolean pullTo(String srcPath, File dst) {
        byte[][] parts = catMany(srcPath);
        byte[] data = parts[0];
        if (data.length == 0) {
            if (dst.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            }
            return false;
        }
        try {
            FileOutputStream fo = new FileOutputStream(dst);
            try {
                fo.write(data);
                fo.flush();
            } finally {
                fo.close();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
