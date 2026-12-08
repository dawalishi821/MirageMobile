package cn.mirage.scene;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ScenePreviewDragLockTest {
    @Test
    public void viewportGestureInterceptBlockedWhenLockedOrInHud() {
        assertTrue(ScenePreviewActivity.shouldInterceptViewportGesture(false, false, 3200, 2136));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportGesture(true, false, 3200, 2136));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportGesture(false, true, 3200, 2136));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportGesture(true, true, 3200, 2136));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportGesture(false, false, 0, 2136));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportGesture(false, false, 3200, 0));
    }

    @Test
    public void viewportScrollInterceptBlockedWhenLockedOrInactive() {
        assertTrue(ScenePreviewActivity.shouldInterceptViewportScroll(
                false, false, false, true, false));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportScroll(
                true, false, false, true, false));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportScroll(
                false, true, false, true, false));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportScroll(
                false, false, true, true, false));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportScroll(
                false, false, false, false, false));
        assertFalse(ScenePreviewActivity.shouldInterceptViewportScroll(
                false, false, false, true, true));
    }
}
