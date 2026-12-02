# 本项目体量极小，混淆没有收益，全部保留，避免反射入口被裁掉
-keep class com.lieqijun.gcmwatch.** { *; }

# 保留 Manifest 引用的组件（AGP 会自动加 keep，这里只是把它写明，防止规则变动）
-keep class com.lieqijun.gcmwatch.MainActivity { *; }
-keep class com.lieqijun.gcmwatch.WatchService { *; }
-keep class com.lieqijun.gcmwatch.WatchJob { *; }
-keep class com.lieqijun.gcmwatch.BootReceiver { *; }
-keep class com.lieqijun.gcmwatch.WakeReceiver { *; }

# 只去掉 v/d 级日志的字符串拼接开销；i/w/e 留着，排查问题全靠它
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
