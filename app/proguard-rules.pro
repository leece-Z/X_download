# JS 桥通过反射按方法名查找，必须保留 public 成员
-keepclassmembers class net.twitterdownload.app.WebBridge {
    public *;
}
-keep class net.twitterdownload.app.WebBridge { *; }

# 数据类字段通过手写 JSON 读写，无反射依赖；保留类名便于崩溃归因
-keepnames class net.twitterdownload.app.core.** { *; }
-keepnames class net.twitterdownload.app.download.** { *; }

# 去掉调试日志（release 不保留 verbose/debug）
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
