package com.lieqijun.gcmwatch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * root 看门狗用的唤醒入口。
 *
 * 没有前台服务之后，服务被系统停掉是常态，这个入口让 root 侧的脚本能随时把它叫回来：
 * `am broadcast -a com.lieqijun.gcmwatch.WAKE -n com.lieqijun.gcmwatch/.WakeReceiver`。
 * 走广播而不是 `am start-service`：广播会先把进程拉起来，进程内启动服务不受后台限制。
 */
public class WakeReceiver extends BroadcastReceiver {

    static final String ACTION = "com.lieqijun.gcmwatch.WAKE";

    @Override
    public void onReceive(Context context, Intent intent) {
        SharedPreferences sp = context.getSharedPreferences(
                WatchService.PREF, Context.MODE_PRIVATE);
        if (!WatchService.wantWatch(sp)) {
            return;
        }
        WatchService.start(context);
    }
}
