package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class SceneRendererHostTest {
    private static final class FakeNativeBridge implements SceneRendererHost.NativeBridge<Object> {
        final boolean initialPauseSupported;
        long nextHandle = 100L;
        int startCount = 0;
        int stopCount = 0;
        final List<Boolean> pausedCalls = new ArrayList<>();
        final List<Boolean> lastStartPaused = new ArrayList<>();
        final List<Boolean> lastStartWarmFirstFrame = new ArrayList<>();
        final Map<Long, Runnable> firstFrameCallbacks = new HashMap<>();

        FakeNativeBridge(boolean initialPauseSupported) {
            this.initialPauseSupported = initialPauseSupported;
        }

        @Override
        public boolean supportsInitialPause() {
            return initialPauseSupported;
        }

        @Override
        public long start(Object surface, int width, int height, SceneConfig config) {
            return start(surface, width, height, config, false, false);
        }

        @Override
        public long start(
                Object surface,
                int width,
                int height,
                SceneConfig config,
                boolean startPaused,
                boolean warmFirstFrame) {
            startCount++;
            lastStartPaused.add(startPaused);
            lastStartWarmFirstFrame.add(warmFirstFrame);
            return ++nextHandle;
        }

        @Override
        public void stop(long handle) {
            stopCount++;
        }

        @Override
        public void setPaused(long handle, boolean paused) {
            pausedCalls.add(paused);
        }

        @Override
        public void touch(long handle, float x01, float y01, int action) {}

        @Override
        public void setFps(long handle, int fps) {}

        @Override
        public void setMuted(long handle, boolean muted) {}

        @Override
        public void setVolume(long handle, float volume) {}

        @Override
        public void setPosition(long handle, float x, float y) {}

        @Override
        public void setFirstFrameCallback(long handle, Runnable callback) {
            if (callback == null) {
                firstFrameCallbacks.remove(handle);
            } else {
                firstFrameCallbacks.put(handle, callback);
            }
        }
    }

    @Test
    public void configureForceRestartRebuildsEquivalentScene() {
        final FakeNativeBridge bridge = new FakeNativeBridge(true);
        final SceneRendererHost<Object> host = new SceneRendererHost<>(bridge);
        final Object surface = new Object();
        final SceneConfig cfg = new SceneConfig("/pkg/a.pkg", "/assets", "/cache", 60, 1.0f);

        host.configure(cfg, surface, 1080, 2400, null, false);
        assertEquals(1, bridge.startCount);
        assertEquals(0, bridge.stopCount);
        assertTrue(host.isRunning());

        // Equivalent config with forceRestart=false does not restart native renderer.
        host.configure(cfg, surface, 1080, 2400, null, false);
        assertEquals(1, bridge.startCount);
        assertEquals(0, bridge.stopCount);

        // Equivalent config with forceRestart=true cleanly tears down and restarts.
        host.configure(cfg, surface, 1080, 2400, null, true);
        assertEquals(2, bridge.startCount);
        assertEquals(1, bridge.stopCount);
        assertTrue(host.isRunning());
    }

    @Test
    public void initialPauseAndWarmFirstFrameForwardedWithoutExtraSetPaused() {
        final FakeNativeBridge bridge = new FakeNativeBridge(true);
        final SceneRendererHost<Object> host = new SceneRendererHost<>(bridge);
        final Object surface = new Object();
        final SceneConfig cfg = new SceneConfig("/pkg/a.pkg", "/assets", "/cache", 60, 1.0f);

        host.setPaused(true);
        host.setWarmFirstFrameWhenPaused(true);
        host.configure(cfg, surface, 1080, 2400, null, true);

        assertEquals(1, bridge.startCount);
        assertTrue(bridge.lastStartPaused.get(0));
        assertTrue(bridge.lastStartWarmFirstFrame.get(0));
        assertTrue(bridge.pausedCalls.isEmpty());

        // When not paused, warmFirstFrame is forced false even if the flag was set.
        host.setPaused(false);
        bridge.pausedCalls.clear();
        host.configure(cfg, surface, 1080, 2400, null, true);
        assertEquals(2, bridge.startCount);
        assertFalse(bridge.lastStartPaused.get(1));
        assertFalse(bridge.lastStartWarmFirstFrame.get(1));
    }

    @Test
    public void firstFrameListenerFiresOnlyForActiveHandle() {
        final FakeNativeBridge bridge = new FakeNativeBridge(true);
        final SceneRendererHost<Object> host = new SceneRendererHost<>(bridge);
        final AtomicInteger presentedCount = new AtomicInteger();
        host.setFirstFrameListener(presentedCount::incrementAndGet);

        final Object surface = new Object();
        final SceneConfig cfg = new SceneConfig("/pkg/a.pkg", "/assets", "/cache", 60, 1.0f);
        host.configure(cfg, surface, 1080, 2400, null, false);
        final long firstHandle = 101L;
        final Runnable firstCb = bridge.firstFrameCallbacks.get(firstHandle);
        assertNotNull(firstCb);

        host.configure(cfg, surface, 1080, 2400, null, true);
        final long secondHandle = 102L;
        assertFalse(bridge.firstFrameCallbacks.containsKey(firstHandle));
        firstCb.run();
        assertEquals(0, presentedCount.get());

        final Runnable secondCb = bridge.firstFrameCallbacks.get(secondHandle);
        assertNotNull(secondCb);
        secondCb.run();
        assertEquals(1, presentedCount.get());
    }
}
