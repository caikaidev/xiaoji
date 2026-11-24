# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# 讯飞 AIKit：JNI 回调与反射依赖类名，整体保留
-keep class com.iflytek.aikit.** { *; }
-dontwarn com.iflytek.aikit.**

# 海康车载终端 SDK：AIDL 接口与 Parcelable 依赖类名，整体保留；摄像头页面会反射读取 HikCameraManager 的内部状态
-keep class com.hikauto.** { *; }
-keep class com.hikvision.** { *; }
-dontwarn com.hikauto.**
-dontwarn com.hikvision.**
# 海康内嵌 simple-xml 的可选 StAX 解析器，Android 走 XmlPullParser。
-dontwarn javax.xml.stream.**
# 海康系统服务使用车机 ROM 提供的隐藏接口。
-dontwarn android.os.SystemProperties
-dontwarn android.os.ServiceManager


# 本地首页通过固定名称调用此方法，release 混淆时保留 JS 接口。
-keepclassmembers class com.fuji.xiaoji.web.HomeBridge {
    @android.webkit.JavascriptInterface public <methods>;
}
