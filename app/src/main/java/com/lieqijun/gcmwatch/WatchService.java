package com.lieqijun.gcmwatch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class WatchService extends Service {

    static final String PREF = "gcmwatch";
    static final String CH_FG = "fg";
    static final String CH_MSG = "msg";
    static final int FG_ID = 1001;
    static final long POLL_MS = 8000L;
    static final String DEFAULT_WATCH = "com.tencent.mm";

    static final String ACT_POLL = "com.lieqijun.gcmwatch.POLL_NOW";

    private SharedPreferences sp;
    private volatile boolean running;
    private String lastFgText = "";
    private long lastFgUpdate;

    /**
     * 单线程轮询器。
     *
     * 以前是「Handler 回调 → 每次新开一个线程跑 poll → 跑完再 postDelayed」，
     * 有两个毛病：每轮都创建一个线程；「立即检查」和定时轮询会同时跑，
     * 两个线程抢 su、抢数据库快照。换成单线程定时器后，天然串行，
     * 也不会因为某次 poll 慢而堆出一串线程。
     */
    private ScheduledExecutorService sched;

    private final Runnable task = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            try {
                poll();
            } catch (Throwable e) {
                setStatus("出错: " + e);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        sp = getSharedPreferences(PREF, MODE_PRIVATE);
        createChannels(this);
        sched = Executors.newSingleThreadScheduledExecutor();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        sp.edit().putBoolean("running", true).apply();
        if (!startAsForeground()) {
            // 前台服务起不来（Android 14 后台启动限制等），别再空转
            sp.edit().putBoolean("running", false).putString("status", "前台服务启动被系统拒绝").apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        // 用户把「显示后台监听通知」关掉了：先按系统要求进入前台（否则 startForegroundService
        // 会在 5 秒后抛异常），再立刻退出前台身份、把通知收掉。服务本身照常跑，
        // 代价是失去前台优先级，被系统清掉的概率变高。
        if (!fgNotify()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        }

        if (!running) {
            running = true;
            sched.scheduleWithFixedDelay(task, 0, POLL_MS, TimeUnit.MILLISECONDS);
        } else if (ACT_POLL.equals(action)) {
            // 单线程执行器：这条会排在正在跑的那一轮之后，不会并发
            sched.submit(task);
        }
        return START_STICKY;
    }

    /** 是否显示常驻的后台监听通知（默认显示） */
    private boolean fgNotify() {
        return sp.getBoolean("fg_notify", true);
    }

    /** 服务没在跑时，各处统一用这个方法把它拉起来 */
    static void start(Context ctx) {
        try {
            ctx.startForegroundService(new Intent(ctx, WatchService.class));
        } catch (Throwable t) {
            try {
                ctx.startService(new Intent(ctx, WatchService.class));
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (sched != null) {
            sched.shutdownNow();
        }
        sp.edit().putBoolean("running", false).putString("status", "已停止").apply();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------- 轮询 ----------------

    private void poll() {
        String stamp = GcmDb.stamp();
        if (stamp.length() == 0) {
            setStatus(GcmDb.dbExists()
                    ? "读到库但不通：su 被拒绝？点顶部文字看诊断"
                    : "没找到 gcmstatus，点顶部文字看诊断");
            return;
        }

        boolean initialized = sp.getBoolean("init", false);
        if (initialized && stamp.equals(sp.getString("stamp", ""))) {
            // 库里没被写过，跳过解析，但仍然记一次心跳时间
            sp.edit().putLong("lastPoll", System.currentTimeMillis()).apply();
            return;
        }

        List<GcmDb.Row> rows;
        try {
            rows = GcmDb.read(this);
        } catch (Exception e) {
            setStatus("读取失败: " + e.getMessage());
            return;
        }

        Set<String> watching = getWatching(this);
        SharedPreferences.Editor ed = sp.edit();
        int notified = 0;

        for (int i = 0; i < rows.size(); i++) {
            GcmDb.Row row = rows.get(i);
            long oldCount = sp.getLong("c:" + row.pkg, -1);
            boolean watched = watching.contains(row.pkg);

            if (initialized && watched) {
                if (oldCount < 0) {
                    // 基线建立时这个应用还没有记录（此前零推送），现在第一条来了
                    notifyMessage(row.pkg, row.count);
                    notified++;
                } else if (row.count > oldCount) {
                    notifyMessage(row.pkg, row.count - oldCount);
                    notified++;
                }
            }

            // 只向上更新，避免快照回退导致基线被拉低后重复通知
            if (row.count > oldCount) {
                ed.putLong("c:" + row.pkg, row.count);
            }
            ed.putLong("t:" + row.pkg, row.timestamp);
        }

        long now = System.currentTimeMillis();
        ed.putBoolean("init", true);
        ed.putString("stamp", stamp);
        ed.putLong("lastPoll", now);
        ed.putInt("notified", notified);
        if (notified > 0) {
            ed.putLong("lastNotify", now);
        }
        ed.apply();

        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(now));
        if (!initialized) {
            setStatus("基线已建立（" + rows.size() + " 个应用）· 之后的推送才通知");
        } else {
            setStatus("监听中 · " + time);
        }
    }

    // ---------------- 通知 ----------------

    static void createChannels(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel fg = new NotificationChannel(CH_FG, "后台监听",
                NotificationManager.IMPORTANCE_MIN);
        fg.setShowBadge(false);
        fg.setSound(null, null);
        nm.createNotificationChannel(fg);

        NotificationChannel msg = new NotificationChannel(CH_MSG, "新消息提醒",
                NotificationManager.IMPORTANCE_HIGH);
        msg.enableVibration(true);
        msg.setShowBadge(true);
        nm.createNotificationChannel(msg);
    }

    /** @return 前台服务是否真的起来了 */
    private boolean startAsForeground() {
        Notification n = buildFg(sp.getString("status", "启动中…"));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14 起从 BOOT_COMPLETED 拉 dataSync 类型会被拒，
                // specialUse 是官方给这种「确实不属于现有类型」的常驻用途留的口子
                try {
                    startForeground(FG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                    return true;
                } catch (Throwable ignored) {
                    startForeground(FG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    return true;
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(FG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(FG_ID, n);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private Notification buildFg(String text) {
        return new Notification.Builder(this, CH_FG)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("消息监听")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .build();
    }

    /**
     * 状态文本进 prefs（界面每秒读），前台通知则做节流：
     * 以前每 8 秒轮询都会重发一次通知，纯属浪费 binder 调用。
     */
    private void setStatus(String text) {
        sp.edit().putString("status", text).apply();
        // 用户关掉了常驻通知：状态只进 prefs 给界面看，不再往通知栏推
        if (!fgNotify()) {
            return;
        }
        if (text.equals(lastFgText)) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean heartbeat = text.startsWith("监听中");
        if (heartbeat && now - lastFgUpdate < 30000L) {
            return;
        }
        lastFgText = text;
        lastFgUpdate = now;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        try {
            nm.notify(FG_ID, buildFg(text));
        } catch (Throwable ignored) {
        }
    }

    /** 只报「哪个应用有新消息」，最多带个增量条数，不含内容 */
    private void notifyMessage(String pkg, long delta) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        String label = appLabel(this, pkg);

        PendingIntent pi = null;
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            pi = PendingIntent.getActivity(this, pkg.hashCode(), launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }

        Notification.Builder b = new Notification.Builder(this, CH_MSG)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(label + " 有新消息")
                .setContentText(delta > 0 ? "新增 " + delta + " 条推送 · 点击打开" : "点击打开")
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true);
        if (pi != null) {
            b.setContentIntent(pi);
        }
        try {
            nm.notify(20000 + (Math.abs(pkg.hashCode()) % 10000), b.build());
        } catch (Throwable ignored) {
        }
    }

    /** 测试通知：不依赖 root、不依赖 microG */
    static void testNotification(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        createChannels(ctx);
        Notification n = new Notification.Builder(ctx, CH_MSG)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("测试通知")
                .setContentText("看到这条说明通知权限和通知渠道正常")
                .setAutoCancel(true)
                .setWhen(System.currentTimeMillis())
                .build();
        try {
            nm.notify(29999, n);
        } catch (Throwable ignored) {
        }
    }

    static String appLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) {
            return pkg;
        }
    }

    // ---------------- 监听名单 ----------------

    static Set<String> getWatching(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, MODE_PRIVATE);
        Set<String> s = p.getStringSet("watching", null);
        if (s == null) {
            s = new HashSet<>();
            s.add(DEFAULT_WATCH);
            p.edit().putStringSet("watching", new HashSet<>(s)).apply();
        }
        // 必须返回副本：SharedPreferences 返回的 Set 不允许改
        return new HashSet<>(s);
    }

    static void setWatching(Context ctx, Set<String> pkgs) {
        ctx.getSharedPreferences(PREF, MODE_PRIVATE)
                .edit().putStringSet("watching", new HashSet<>(pkgs)).apply();
    }
}
