# Keep JNI native methods and their host classes.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# Looked up by class name in JNI_OnLoad via FindClass + RegisterNatives.
-keep class cn.mirage.mobilehelper.DirectWorkshopNative {
    private static native boolean nativeConfigured();
    private static native java.lang.String[] nativeLoadConfig();
}

# zstd-jni AAR ships no consumer proguard.txt and is accessed via JNI.
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

# ViewModel constructors invoked reflectively by ViewModelProvider.
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}

-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
