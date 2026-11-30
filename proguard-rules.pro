# ---------------- R8 / ProGuard 规则 ----------------

# Kotlin 运行时
-keep class kotlin.** { *; }
-dontwarn kotlin.**

# 应用自身的类全部保留：项目里大量用字符串 slug 做分支、动态取资源、
# 自定义 View 直接 new，全保留最稳，只让 R8 裁剪依赖库
-keep class com.video.myvideo.** { *; }

# 自定义 View 如果以后从 XML 里用，反射构造需要保留这几个构造函数
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# WebView 的 JS 接口方法（以后加 @JavascriptInterface 时不会被裁）
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# 通过资源名动态取台标（resources.getIdentifier），R 字段名不能混淆
-keep class **.R$* { *; }

# Media3 / ExoPlayer 自带 consumer rules，这里只压掉缺省引用告警
-dontwarn androidx.media3.**
-dontwarn com.google.common.**

# Crosswalk 是 2017 年的库，里面还残留老 support-multidex 的引用，
# 实际嵌入模式不会走到，压掉缺类告警即可
-dontwarn android.support.**
-dontwarn org.chromium.**

# 台标异步解码用了 BitmapFactory / LruCache，保住 AndroidX 的注释信息
-keepattributes *Annotation*
