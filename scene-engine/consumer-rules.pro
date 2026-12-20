-keepclasseswithmembernames,includedescriptorclasses class cn.mirage.scene.SceneNative {
    native <methods>;
}
# Invoked exclusively from native C++ (SceneBridge.cpp) via JNI; must not be shrunk by R8.
-keep class cn.mirage.scene.SceneNative {
    static void onNativeRenderFailure(long, int);
    static void onNativeAudioDemand(long, boolean);
    static void onNativeFirstFrame(long);
}
-keepclassmembers class cn.mirage.scene.WebWallpaperView$AudioBridge {
    @android.webkit.JavascriptInterface <methods>;
}
