package cn.mirage.mobilehelper;

final class SceneNativeLibrary {
    static {
        System.loadLibrary("mirage_scene_decoder");
    }

    private SceneNativeLibrary() {}

    static void load() {}
}
