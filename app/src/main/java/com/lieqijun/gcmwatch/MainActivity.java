package com.lieqijun.gcmwatch;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private TextView tvRoot;
    private TextView tvStatus;
    private Button btnPerm;
    private Button btnBattery;
    private Button btnToggle;
    private Button btnScan;
    private Button btnTest;
    private Button btnCheck;
    private CheckBox cbBoot;
    private CheckBox cbFgNotify;
    private LinearLayout llApps;

    private final Handler ui = new Handler(Looper.getMainLooper());

    /**
     * 所有要 su 的活都排到这一个线程上。
     * 以前「检测 root」和「读取应用列表」各自 new Thread，两边同时抢 su、
     * 同时抓数据库快照，容易互相拖慢甚至互相把对方的快照搞脏。
     */
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private SharedPreferences sp;
    private long lastRootCheck;
    private volatile boolean checkingRoot;
    private int rootRetry;

    /** 上次读到的列表，回到界面时先拿它渲染，不必重新 su 一遍 */
    private static List<GcmDb.Row> cachedRows;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // want 是用户意图，running 是服务此刻在不在跑。没有前台服务之后两者会经常不一致：
            // 用户想监听，但服务可能刚被系统停掉，这时要靠兜底拉回来
            boolean want = WatchService.wantWatch(sp);
            boolean running = sp.getBoolean(WatchService.KEY_RUNNING, false);
            long last = sp.getLong("lastPoll", 0);
            long age = last == 0 ? -1 : (System.currentTimeMillis() - last) / 1000;

            String head;
            if (!want) {
                head = "【已停止】 ";
            } else if (!running) {
                head = "【后台兜底·15 分钟一次】 ";
            } else if (age > 60) {
                // 进程被强杀时 onDestroy 不会执行，running 会残留成 true，用上次检查时间兜底判断
                head = "【服务可能已停】 ";
            } else {
                head = "【运行中】 ";
            }

            String tail;
            if (age < 0) {
                tail = " · 还没检查过";
            } else if (age < 60) {
                tail = " · 最后检查 " + age + " 秒前";
            } else {
                tail = " · 最后检查 " + (age / 60) + " 分钟前";
            }

            tvStatus.setText(head + sp.getString("status", "未启动") + tail);
            btnToggle.setText(want ? "停止监听" : "开始监听");
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        sp = getSharedPreferences(WatchService.PREF, MODE_PRIVATE);

        tvRoot = findViewById(R.id.tvRoot);
        tvStatus = findViewById(R.id.tvStatus);
        btnPerm = findViewById(R.id.btnPerm);
        btnBattery = findViewById(R.id.btnBattery);
        btnToggle = findViewById(R.id.btnToggle);
        btnScan = findViewById(R.id.btnScan);
        btnTest = findViewById(R.id.btnTest);
        btnCheck = findViewById(R.id.btnCheck);
        cbBoot = findViewById(R.id.cbBoot);
        cbFgNotify = findViewById(R.id.cbFgNotify);
        llApps = findViewById(R.id.llApps);

        btnPerm.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 42);
            }
        });

        btnBattery.setOnClickListener(v -> requestIgnoreBattery());

        // 开机自启开关立即生效，不用重启应用
        cbBoot.setChecked(sp.getBoolean("boot_start", true));
        cbBoot.setOnCheckedChangeListener((b, checked) ->
                sp.edit().putBoolean("boot_start", checked).apply());

        // 常驻通知开关：默认开启。关掉后服务失去前台优先级，实测收不到消息
        cbFgNotify.setChecked(WatchService.fgNotifyEnabled(sp));
        cbFgNotify.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean(WatchService.KEY_FG, checked).apply();
            if (WatchService.wantWatch(sp)) {
                Intent i = new Intent(MainActivity.this, WatchService.class);
                i.setAction(WatchService.ACT_POLL);
                try {
                    startService(i);
                } catch (Throwable ignored) {
                }
            }
        });

        btnToggle.setOnClickListener(v -> {
            if (WatchService.wantWatch(sp)) {
                // 先清意图再停服务，否则 onDestroy 之后的兜底会把它又拉起来
                sp.edit().putBoolean(WatchService.KEY_WANT, false).apply();
                WatchJob.cancel(this);
                stopService(new Intent(this, WatchService.class));
            } else {
                sp.edit().putBoolean(WatchService.KEY_WANT, true).apply();
                WatchService.start(this);
                WatchJob.schedule(this);
            }
        });

        btnScan.setOnClickListener(v -> scan());

        btnTest.setOnClickListener(v -> WatchService.testNotification(this));

        btnCheck.setOnClickListener(v -> {
            if (!WatchService.wantWatch(sp)) {
                Toast.makeText(this, "先点「开始监听」", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(this, WatchService.class);
            i.setAction(WatchService.ACT_POLL);
            try {
                startService(i);
                Toast.makeText(this, "已请求立即检查", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(this, "服务没能启动，先点「开始监听」", Toast.LENGTH_SHORT).show();
            }
        });

        // 点顶部那一行可以重新检测 root：
        // 第一次弹 su 授权框时如果点慢了，会按超时判成未授权
        tvRoot.setOnClickListener(v -> checkRoot(true));

        // 之前开过监听、但服务被系统停了：一打开界面就自动把服务拉回来
        if (WatchService.wantWatch(sp)) {
            WatchService.start(this);
            WatchJob.schedule(this);
        }

        if (cachedRows != null) {
            fillApps(cachedRows);
        }

        checkRoot(false);
        refreshPermButton();
        refreshBatteryButton();
        // 首次进来就把缺的权限自动要一遍，不用用户手动点按钮。
        // 延迟一点，等界面画完再弹，避免对话框压在还没布局好的界面上
        ui.postDelayed(this::autoRequestMissing, 300);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.removeCallbacks(tick);
        ui.post(tick);
        // 用户可能刚去 root 管理器里点了授权，回来时给重试次数重新计数
        rootRetry = 0;
        refreshPermButton();
        // 用户可能刚从电池优化页面返回，状态要跟着变
        refreshBatteryButton();
        checkRoot(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        io.shutdown();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 42) {
            refreshPermButton();
            // 通知权限弹窗关掉后再要电池优化，两个系统弹窗不能同时弹
            autoRequestBattery();
        }
    }

    /**
     * 自动补齐缺失的权限：先通知权限（系统弹窗），回调里再弹电池优化（跳另一个界面）。
     * Android 13 以下没有通知权限这一项，直接进电池优化。
     */
    private void autoRequestMissing() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 42);
            return;
        }
        autoRequestBattery();
    }

    /**
     * 电池优化白名单也自动请求，只在第一次自动弹。
     * 用户点了拒绝就不再纠缠（否则每次打开都弹一次太烦），界面上的按钮留着可以手动补。
     */
    private void autoRequestBattery() {
        if (ignoringBattery()) {
            refreshBatteryButton();
            return;
        }
        if (sp.getBoolean("asked_battery", false)) return;
        sp.edit().putBoolean("asked_battery", true).apply();
        requestIgnoreBattery();
    }

    private void refreshPermButton() {
        boolean need = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED;
        btnPerm.setVisibility(need ? View.VISIBLE : View.GONE);
    }

    /**
     * 电池优化白名单。和「申请通知权限」一样：已经给了就整行消失，
     * 界面只在还缺这一步的时候出现按钮。
     *
     * MIUI 上这一项和「省电策略 → 无限制」是两套开关，两个都要开。
     */
    private void refreshBatteryButton() {
        boolean need = !ignoringBattery();
        btnBattery.setVisibility(need ? View.VISIBLE : View.GONE);
    }

    private boolean ignoringBattery() {
        PowerManager pm = getSystemService(PowerManager.class);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void requestIgnoreBattery() {
        if (ignoringBattery()) {
            refreshBatteryButton();
            Toast.makeText(this, "已经忽略电池优化了", Toast.LENGTH_SHORT).show();
            return;
        }
        // 优先用系统的「直接申请」弹窗；ROM 把这个 action 拦掉时退回电池优化列表
        try {
            Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            direct.setData(Uri.parse("package:" + getPackageName()));
            startActivity(direct);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                Toast.makeText(this, "在列表里找到「GCM 消息监听」，设为不限制",
                        Toast.LENGTH_LONG).show();
            } catch (Throwable t2) {
                Toast.makeText(this, "系统没有电池优化设置页，去手机管家里手动加白名单",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** 界面销毁后再投任务会抛 RejectedExecutionException，这里吞掉即可 */
    private void runIo(Runnable r) {
        try {
            io.execute(r);
        } catch (Throwable ignored) {
        }
    }

    private void checkRoot(final boolean force) {
        if (checkingRoot) {
            return;
        }
        if (!force && System.currentTimeMillis() - lastRootCheck < 3000) {
            return;
        }
        checkingRoot = true;
        lastRootCheck = System.currentTimeMillis();
        tvRoot.setText("root：检测中…（第一次会弹 su，请点允许）");

        runIo(() -> {
            final String text = GcmDb.diagnose();
            ui.post(() -> {
                checkingRoot = false;
                tvRoot.setText(text);
                if (text.startsWith("root：已授权")) {
                    rootRetry = 0;
                    // 只在真的找到库时才触发一次立即检查；
                    // 没找到时文本里也有 "gcmstatus" 字样，别再拿它当判据
                    if (text.contains(" · 数据库 ") && WatchService.wantWatch(sp)) {
                        // root 刚接通：让服务马上按新路径重建一次基线
                        Intent i = new Intent(MainActivity.this, WatchService.class);
                        i.setAction(WatchService.ACT_POLL);
                        try {
                            startService(i);
                        } catch (Throwable ignored) {
                        }
                    }
                } else {
                    // 重装后 UID 变了，root 管理器要重新记一次授权。
                    // 用户点完「允许」时本页不会收到任何事件，所以这里自己重测几次。
                    scheduleRootRetry();
                }
            });
        });
    }

    private void scheduleRootRetry() {
        if (rootRetry >= 6) {
            return;
        }
        rootRetry++;
        ui.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                checkRoot(true);
            }
        }, 3000);
    }

    private void scan() {
        btnScan.setEnabled(false);
        llApps.removeAllViews();
        Toast.makeText(this, "读取中…（会弹 su）", Toast.LENGTH_SHORT).show();

        runIo(() -> {
            List<GcmDb.Row> rows = null;
            String error = null;
            try {
                rows = GcmDb.read(MainActivity.this);
            } catch (Exception e) {
                error = e.getMessage();
            }
            final List<GcmDb.Row> fRows = rows;
            final String fError = error;
            ui.post(() -> {
                btnScan.setEnabled(true);
                if (fError != null) {
                    Toast.makeText(MainActivity.this, "失败：" + fError, Toast.LENGTH_LONG).show();
                    return;
                }
                cachedRows = fRows;
                fillApps(fRows);
            });
        });
    }

    private void fillApps(List<GcmDb.Row> rows) {
        llApps.removeAllViews();
        if (rows == null || rows.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("数据库里没有应用记录。说明 microG 至今没收到过任何推送。");
            llApps.addView(tv);
            return;
        }

        final Set<String> watching = WatchService.getWatching(this);
        final SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);

        for (int i = 0; i < rows.size(); i++) {
            final GcmDb.Row row = rows.get(i);
            CheckBox cb = new CheckBox(this);
            String label = WatchService.appLabel(this, row.pkg);
            String when = row.timestamp > 0 ? fmt.format(new Date(row.timestamp)) : "从未";
            cb.setText(label + "  (" + row.pkg + ")\n已收 " + row.count + " 条 / "
                    + fmtBytes(row.bytes) + " · 最近 " + when);
            cb.setTextSize(14f);
            cb.setChecked(watching.contains(row.pkg));
            cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    Set<String> cur = WatchService.getWatching(MainActivity.this);
                    if (isChecked) {
                        cur.add(row.pkg);
                    } else {
                        cur.remove(row.pkg);
                    }
                    WatchService.setWatching(MainActivity.this, cur);
                }
            });
            llApps.addView(cb);
        }
    }

    private static String fmtBytes(long b) {
        if (b < 1024) {
            return b + " B";
        }
        if (b < 1024 * 1024) {
            return (b / 1024) + " KB";
        }
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }
}
