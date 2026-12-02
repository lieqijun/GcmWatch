package com.lieqijun.gcmwatch;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 保活兜底（不依赖 root）：每 15 分钟被系统唤醒一次，发现服务没在跑就重新拉起。
 *
 * 因为没有前台服务，App 退到后台后系统可能把服务停掉，这条兜底就是主要手段了。
 * 判据用 want（用户意图）而不是 running（服务实际状态）—— 服务被停掉时 running 已经是 false，
 * 拿它判断就永远不会重启。
 *
 * 能「进程死了还能拉起来」的只有进程之外的东西：JobScheduler、AlarmManager，
 * 或者 root 侧的看门狗脚本。应用内的任何手段都做不到，因为进程被杀之后它们也一起消失了。
 */
public class WatchJob extends JobService {

    static final int JOB_ID = 7711;

    @Override
    public boolean onStartJob(JobParameters params) {
        SharedPreferences sp = getSharedPreferences(WatchService.PREF, MODE_PRIVATE);
        if (!WatchService.wantWatch(sp)) {
            return false;
        }
        // 直接在 Job 里跑一次轮询，而不是去把服务拉起来：
        // App 在后台时 startService 有可能被系统拒绝，那样这条兜底就白做了。
        // 顺带也把服务叫一次，成功的话能恢复 8 秒的连续轮询（失败就算了）。
        WatchService.start(this);
        new Thread(() -> {
            try {
                WatchService.pollOnce(getApplicationContext());
            } catch (Throwable ignored) {
            } finally {
                jobFinished(params, false);
            }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    static void schedule(Context ctx) {
        JobScheduler js = ctx.getSystemService(JobScheduler.class);
        if (js == null) {
            return;
        }
        JobInfo job = new JobInfo.Builder(JOB_ID,
                new ComponentName(ctx, WatchJob.class))
                .setPersisted(true)
                .setPeriodic(15 * 60 * 1000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .build();
        try {
            js.schedule(job);
        } catch (Throwable ignored) {
        }
    }

    static void cancel(Context ctx) {
        JobScheduler js = ctx.getSystemService(JobScheduler.class);
        if (js != null) {
            js.cancel(JOB_ID);
        }
    }
}
