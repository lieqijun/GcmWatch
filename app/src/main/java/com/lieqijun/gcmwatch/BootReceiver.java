package com.lieqijun.gcmwatch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        SharedPreferences sp = context.getSharedPreferences(WatchService.PREF, Context.MODE_PRIVATE);
        if (!sp.getBoolean("running", false)) {
            return;
        }
        String action = intent == null ? null : intent.getAction();
        // 「开机自动启动」只拦真正的开机广播；
        // 应用自己被覆盖安装（MY_PACKAGE_REPLACED）时无论如何都要把服务接回来
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) && !sp.getBoolean("boot_start", true)) {
            return;
        }
        WatchService.start(context);
        WatchJob.schedule(context);
    }
}
