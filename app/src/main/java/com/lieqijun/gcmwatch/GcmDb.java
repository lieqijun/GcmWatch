package com.lieqijun.gcmwatch;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 读 microG 的 GCM 状态库。
 *
 * microG 源码（org.microg.gms.gcm.GcmDatabase）里 DB_NAME = "gcmstatus"，
 * 走 SQLiteOpenHelper，所以真实路径是
 *     /data/data/<gms包名>/databases/gcmstatus
 * gms 包名不一定是 com.google.android.gms（各种修改版会换包名），所以这里逐个探。
 *
 * 表 apps(package_name, last_error, last_message_timestamp,
 *         total_message_count, total_message_bytes, allow_register, wake_for_delivery)
 *
 * microG 在 McsService.handleAppMessage() 的第一行就调用 noteAppMessage()，
 * 也就是消息一到达就记账，和目标应用有没有被唤醒、广播有没有投递成功无关。
 */
final class GcmDb {

    /** v1.3 用的固定路径，保持第一优先 */
    private static final String DEFAULT_PATH = "/data/data/com.google.android.gms/databases/gcmstatus";

    /** 可能出现 gcmstatus 的包名，按可能性排序 */
    private static final String[] PKGS = {
            "com.google.android.gms",
            "com.microg.gms",
            "app.revanced.android.gms",
            "com.mgoogle.android.gms",
    };

    private static final String[] DB_NAMES = {"gcmstatus", "gcmstatus.db"};

    /** microG 的 GcmDatabase 走 Context.getDatabasePath()，只有 CE 这一处，实测 DE 里没有 */
    private static final String BASE = "/data/data";

    /** 探测到的库路径，进程内缓存 */
    private static String cachedPath;

    /** SQLite 文件头，用来判断抓到的快照是不是一个完整的库 */
    private static final byte[] SQLITE_HEADER = sqliteHeader();

    private static byte[] sqliteHeader() {
        byte[] name = "SQLite format 3".getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[name.length + 1];
        System.arraycopy(name, 0, out, 0, name.length);
        out[name.length] = 0;
        return out;
    }

    private GcmDb() {
    }

    /**
     * 返回库文件的绝对路径，找不到返回 null。
     * 一条 su 命令把「固定路径 + 各候选包名」一次问完，不再分成两次调用。
     */
    static String path() {
        if (cachedPath != null) {
            return cachedPath;
        }
        StringBuilder cmd = new StringBuilder();
        cmd.append("[ -f '").append(DEFAULT_PATH).append("' ] && echo '")
                .append(DEFAULT_PATH).append("'; ");
        for (int i = 0; i < PKGS.length; i++) {
            for (int j = 0; j < DB_NAMES.length; j++) {
                String p = BASE + "/" + PKGS[i] + "/databases/" + DB_NAMES[j];
                cmd.append("[ -f '").append(p).append("' ] && echo '").append(p).append("'; ");
            }
        }
        // 命令末尾一定要有 true：最后一条 [ -f ] 失败会把整条命令的退出码变成 1，
        // 而命中行已经打在 stdout 里了，不该因为退出码被丢掉。
        cmd.append("true");
        RootShell.Result r = RootShell.run(cmd.toString());
        String best = firstPath(r.text());
        // 兜底自愈：没探到库、而当前常驻会话只能看见自己（落在应用 namespace 里），
        // 拆掉重建一次再探。否则这个会话会一直错下去，界面永远停在「没找到 gcmstatus」。
        if (best == null && RootShell.sessionIsolated()) {
            RootShell.dropSession();
            best = firstPath(RootShell.run(cmd.toString()).text());
        }
        // 注意：没找到时不要缓存 null，下次调用会重新探测（microG 可能刚建库）
        cachedPath = best;
        return cachedPath;
    }

    /** 从探测命令的输出里挑出库路径，找不到返回 null */
    private static String firstPath(String out) {
        String best = null;
        String[] lines = out.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String s = lines[i].trim();
            if (s.isEmpty()) {
                continue;
            }
            // 固定路径排在第一行，命中就用它；否则取第一个候选
            if (best == null) {
                best = s;
            }
            if (s.endsWith("/gcmstatus")) {
                best = s;
                break;
            }
        }
        return best;
    }

    /** 库文件是否已经生成（microG 从没收到过推送时，这个文件可能还不存在） */
    static boolean dbExists() {
        return path() != null;
    }

    /**
     * 数据库签名，用于判断有没有变化。
     * 优先看 -wal（microG 开了 WAL），它每次写入都会变。
     * 只看 stdout，不看退出码：-wal 不存在时 stat 会返回非 0，但主库那行仍然有效。
     */
    static String stamp() {
        String p = path();
        if (p == null) {
            return "";
        }
        RootShell.Result r = RootShell.run(
                "stat -c '%Y:%s' '" + p + "-wal' 2>/dev/null; "
                        + "stat -c '%Y:%s' '" + p + "' 2>/dev/null; true");
        return r.text().trim();
    }

    /**
     * 给界面看的诊断文本：root 通不通、库在哪、找不到时各候选包的 databases 目录长什么样。
     */
    static String diagnose() {
        StringBuilder sb = new StringBuilder();
        RootShell.resetProbe();
        RootShell.Result id = RootShell.run("id");
        boolean root = id.ok() && id.text().contains("uid=0");
        if (!root) {
            sb.append("root：未授权");
            String msg = oneLine(id.err.isEmpty() ? id.text() : id.err);
            if (msg.length() > 0) {
                sb.append(" · ").append(clip(msg, 90));
            }
            // 关键判据：这些文件在本进程里到底看不看得见。
            // 全都「无」而 Magisk 里已经给了授权 → su 被 Magisk 的 DenyList / LSPosed 的
            // unmount 藏起来了，不是没装 root。
            sb.append("\nsu 文件：");
            String[] probe = {"/system/bin/su", "/debug_ramdisk/su", "/system/xbin/su"};
            for (int i = 0; i < probe.length; i++) {
                sb.append(probe[i]).append(new File(probe[i]).exists() ? " 有  " : " 无  ");
            }
            sb.append("\n弹窗点「允许」；3 秒后自动重测，也可点这行手动重测");
            return sb.toString();
        }
        sb.append("root：已授权");

        // 每次诊断都重新探一遍：microG 刚建库时，缓存的旧结论会挡住新文件
        cachedPath = null;
        String p = path();
        if (p != null) {
            sb.append(" · 数据库 ").append(p);
            sb.append(" · ").append(RootShell.mode());
            return sb.toString();
        }

        // 逐包看两件事：包在不在、databases 目录里有什么。
        // 不再把「包在、但 databases 目录还没建」误报成「无此包」。
        sb.append(" · 没找到 gcmstatus");
        for (int i = 0; i < PKGS.length; i++) {
            String[] parts = look(PKGS[i]);
            if (parts.length < 3) {
                continue;
            }
            if (oneLine(parts[1]).contains("No such file")) {
                continue;   // 没装的包不占屏
            }
            sb.append("\n").append(PKGS[i]).append("：").append(listing(parts[2]));
        }
        return sb.toString();
    }

    /** 分段落的分隔符，ls 的输出里不会出现 */
    private static final String SEP = "@#@";

    /**
     * 一条 su 里把「包目录 / databases 目录」都看一遍，避免多次弹授权。
     * 返回数组：[0]=第一个分隔符前的空串、[1]=包目录、[2]=databases
     */
    private static String[] look(String pkg) {
        StringBuilder cmd = new StringBuilder();
        cmd.append("echo '").append(SEP).append("'; ls -d '").append(BASE).append('/')
                .append(pkg).append("' 2>&1; ");
        cmd.append("echo '").append(SEP).append("'; ls '").append(BASE).append('/')
                .append(pkg).append("/databases' 2>&1; ");
        cmd.append("true");
        return RootShell.run(cmd.toString()).text().split(SEP);
    }

    private static String listing(String raw) {
        String s = oneLine(raw);
        if (s.isEmpty()) {
            return "（有目录，但是空的）";
        }
        if (s.contains("No such file")) {
            return "（没有 databases 目录）";
        }
        return clip(s, 110);
    }

    /**
     * 拷贝数据库到 app 自己的缓存目录再查询。
     * 必须用 cat 走 stdout，而不是 cp：cp 过来的文件带着别的 SELinux 标签，本进程读不了。
     *
     * 抓快照时如果正好撞上 microG 写入，-wal 可能拿到半截内容，查询会失败。
     * 所以失败就重抓重试 3 次，而不是去删 -wal（删了会把未合并的数据丢掉）。
     */
    static List<Row> read(Context ctx) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return readOnce(ctx);
            } catch (Exception e) {
                last = e;
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw last == null ? new Exception("未知错误") : last;
    }

    private static List<Row> readOnce(Context ctx) throws Exception {
        String dbPath = path();
        if (dbPath == null) {
            throw new Exception("没找到 gcmstatus（点顶部文字看诊断）");
        }

        File dir = new File(ctx.getCacheDir(), "gcmdb");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new Exception("无法创建缓存目录");
        }

        File main = new File(dir, "gcmstatus");
        File wal = new File(dir, "gcmstatus-wal");
        File shm = new File(dir, "gcmstatus-shm");

        // 每次都清空旧的 -wal/-shm/journal，避免上一次的残留和这次的主库不匹配
        deleteQuietly(wal);
        deleteQuietly(shm);
        deleteQuietly(new File(dir, "gcmstatus-journal"));

        // 三个文件一条命令取回，快照错位窗口比三次调用小得多
        byte[][] parts = RootShell.catMany(dbPath, dbPath + "-wal", dbPath + "-shm");
        if (parts[0].length == 0) {
            cachedPath = null;
            throw new Exception("读不到 " + dbPath + "（su 被拒绝？）");
        }
        if (!hasSqliteHeader(parts[0])) {
            throw new Exception("快照不是完整的 SQLite 文件（microG 正在写？）");
        }
        write(main, parts[0]);

        // 只有主库也能查，但没有 WAL 会漏掉最近的写入；-wal 有而 -shm 没抓到时，
        // 让 SQLite 自己在缓存目录里重建 -shm，不要拿半套文件去打开
        if (parts[1].length > 0) {
            write(wal, parts[1]);
            if (parts[2].length > 0) {
                write(shm, parts[2]);
            }
        }
        return query(main);
    }

    private static boolean hasSqliteHeader(byte[] data) {
        if (data.length < SQLITE_HEADER.length) {
            return false;
        }
        for (int i = 0; i < SQLITE_HEADER.length; i++) {
            if (data[i] != SQLITE_HEADER[i]) {
                return false;
            }
        }
        return true;
    }

    private static void write(File f, byte[] data) throws Exception {
        FileOutputStream fo = new FileOutputStream(f);
        try {
            fo.write(data);
            fo.flush();
        } finally {
            fo.close();
        }
    }

    private static void deleteQuietly(File f) {
        if (f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static List<Row> query(File dbFile) {
        try {
            // 先按只读打开：不会往副本里写东西，也不会留下 journal
            return query(dbFile, true);
        } catch (Throwable t) {
            // WAL 库在缺 -shm 时只读打不开，退一步用读写方式让 SQLite 重建 -shm。
            // 打开的是我们自己的副本，改它没有副作用。
            return query(dbFile, false);
        }
    }

    private static List<Row> query(File dbFile, boolean readOnly) {
        List<Row> result = new ArrayList<>();
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null,
                    readOnly ? SQLiteDatabase.OPEN_READONLY : SQLiteDatabase.OPEN_READWRITE);
            c = db.rawQuery(
                    "SELECT package_name, last_message_timestamp, total_message_count, total_message_bytes "
                            + "FROM apps", null);
            while (c.moveToNext()) {
                Row row = new Row();
                row.pkg = c.isNull(0) ? "" : c.getString(0);
                row.timestamp = c.isNull(1) ? 0 : c.getLong(1);
                row.count = c.isNull(2) ? 0 : c.getLong(2);
                row.bytes = c.isNull(3) ? 0 : c.getLong(3);
                if (row.pkg.length() > 0) {
                    result.add(row);
                }
            }
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return result;
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    static final class Row {
        String pkg = "";
        long timestamp;
        long count;
        long bytes;
    }
}
