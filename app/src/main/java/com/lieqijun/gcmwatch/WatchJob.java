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
 * 能「进程死了还能拉起来」的只有进程之外的东西：JobScheduler、AlarmManager，
 * 或者 root 侧的看门狗脚本。应用内的任何手段（包括 hook 系统进程）都做不到，
 * 因为进程被 MIUI 杀掉之后它们也一起消失了。
 */
public class WatchJob extends JobService {

    static final int JOB_ID = 7711;

    @Override
    public boolean onStartJob(JobParameters params) {
        SharedPreferences sp = getSharedPreferences(WatchService.PREF, MODE_PRIVATE);
        if (sp.getBoolean("running", false)) {
            try {
                startForegroundService(new Intent(this, WatchService.class));
            } catch (Throwable ignored) {
            }
        }
        return false;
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
