package cn.mirage.scene;

/**
 * Normalizes view touch coordinates to the engine's {@code [0, 1]} range.
 */
final class TouchMapper {
    private TouchMapper() {}

    static float normalize(float v, int extent) {
        if (extent <= 0 || Float.isNaN(v)) {
            return 0.0f;
        }
        float normalized = v / (float) extent;
        return Math.max(0.0f, Math.min(1.0f, normalized));
    }
}
