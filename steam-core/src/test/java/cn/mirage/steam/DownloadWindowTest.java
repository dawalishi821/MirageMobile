package cn.mirage.steam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

public final class DownloadWindowTest {
    private static final int MIB = 1024 * 1024;
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private static void sample(DownloadWindow window, int second, int bytes, long headroom) {
        for (int i = 1; i <= 12; i++) {
            window.completed(bytes, (second - 1) * SECOND + i * SECOND / 12, headroom);
        }
    }

    @Test
    public void growsOnlyForMeasuredGainsAndBacksOffForErrorsAndHeapPressure() {
        var window = new DownloadWindow(6, MIB, 256L * MIB, 180L * MIB, 0);
        assertEquals(3, window.limit());
        for (int step = 1; step <= 3; step++) {
            sample(window, step, step * MIB, 128L * MIB);
            assertEquals(3 + step, window.limit());
        }
        sample(window, 4, MIB, 128L * MIB);
        assertEquals(5, window.limit());
        window.backOff(4 * SECOND);
        assertEquals(4, window.limit());
        sample(window, 5, 2 * MIB, 128L * MIB);
        assertEquals(4, window.limit());
        for (int i = 0; i < 6; i++) {
            window.completed(MIB, 5 * SECOND, MIB);
        }
        assertEquals(1, window.limit());
        assertEquals(1, new DownloadWindow(6, 16 * MIB, 64L * MIB, 64L * MIB, 0).maximum());
        assertEquals(2, new DownloadWindow(6, 16 * MIB, 128L * MIB, 128L * MIB, 0).maximum());
        assertEquals(1, new DownloadWindow(6, 16 * MIB, 256L * MIB, 50L * MIB, 0).limit());
        assertEquals(1, new DownloadWindow(1, MIB, 256L * MIB, 128L * MIB, 0).limit());
    }

    @Test
    public void everyIncreaseMustFitTheCurrentHeapBudget() {
        // 24 MiB reserved plus 48 MiB per worker. 74 MiB fits one and 120 MiB fits two.
        var window = new DownloadWindow(6, 16 * MIB, 256L * MIB, 74L * MIB, 0);
        assertEquals(1, window.limit());
        sample(window, 1, MIB, 74L * MIB);
        assertEquals(1, window.limit());
        sample(window, 2, MIB, 120L * MIB);
        assertEquals(2, window.limit());
        sample(window, 3, 2 * MIB, 120L * MIB);
        assertEquals(2, window.limit());
    }

    @Test
    public void reducedHeapBudgetShrinksTheWindowAndDelaysRecovery() {
        var window = new DownloadWindow(6, MIB, 256L * MIB, 120L * MIB, 0);
        assertFalse(window.completed(MIB, SECOND, 36L * MIB));
        assertEquals(2, window.limit());
        sample(window, 2, MIB, 120L * MIB);
        assertEquals(2, window.limit());
    }

    @Test
    public void secondWorkerIsRolledBackWhenItsProbeDoesNotImproveThroughput() {
        var window = new DownloadWindow(6, MIB, 256L * MIB, 30L * MIB, 0);
        assertEquals(1, window.limit());
        sample(window, 1, MIB, 128L * MIB);
        assertEquals(2, window.limit());
        sample(window, 2, MIB, 128L * MIB);
        assertEquals(1, window.limit());
        sample(window, 3, 2 * MIB, 128L * MIB);
        assertEquals(1, window.limit());
    }
}
