-keepclasseswithmembernames,includedescriptorclasses class cn.mirage.scene.SceneNative {
    native <methods>;
    static void onNativeRenderFailure(long, int);
}
-keepclassmembers class cn.mirage.scene.WebWallpaperView$AudioBridge {
    @android.webkit.JavascriptInterface <methods>;
}
