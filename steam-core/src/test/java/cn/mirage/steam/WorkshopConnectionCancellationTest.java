package cn.mirage.steam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class WorkshopConnectionCancellationTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test(timeout = 7_000)
    public void cancellingAConnectionWaiterDoesNotWaitForOrInterruptTheOwner() throws Exception {
        var ownerEntered = new CountDownLatch(1);
        var waiterStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var store = new SteamCore.CredentialStore() {
            @Override public SteamCore.Credentials load() throws Exception {
                loads.incrementAndGet();
                ownerEntered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                throw new IOException("Offline connection fixture");
            }
            @Override public void save(SteamCore.Credentials ignored) {}
            @Override public void clear() {}
        };
        var pool = Executors.newFixedThreadPool(2);
        try (var core = new SteamCore(store, ignored -> {})) {
            var owner = pool.submit(() -> assertThrows(IOException.class, () -> core.details("1")));
            assertTrue(ownerEntered.await(1, TimeUnit.SECONDS));
            var download = new WorkshopDownload(core);
            var waiter = pool.submit(() -> assertThrows(IOException.class, () ->
                    download.download("2", temp.getRoot(), (phase, done, total) -> waiterStarted.countDown())));
            assertTrue(waiterStarted.await(1, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> waiter.get(100, TimeUnit.MILLISECONDS));
            download.cancel();
            waiter.get(1, TimeUnit.SECONDS);
            assertFalse(owner.isDone());
            assertEquals(1, loads.get());
            release.countDown();
            owner.get(1, TimeUnit.SECONDS);
            assertThrows(IOException.class, () -> core.details("3"));
            assertEquals(2, loads.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void cancelStopsOnlyTheOwnersDirectoryLookupEvenWhenReadsIgnoreThreadInterrupts() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var directory = new AtomicReference<Call>();
        var offline = new OkHttpClient.Builder()
                .dns(host -> { throw new AssertionError("Unexpected network access"); })
                .addInterceptor(chain -> {
                    if (chain.request().url().encodedPath().contains("GetCMListForConnect")) {
                        directory.set(chain.call());
                    }
                    entered.countDown();
                    while (!chain.call().isCanceled()) {
                        try {
                            if (release.await(10, TimeUnit.MILLISECONDS)) {
                                break;
                            }
                        } catch (InterruptedException ignored) {
                            // A blocking socket may need an explicit Call.cancel() to wake up.
                        }
                    }
                    throw new IOException("Offline directory fixture");
                }).build();
        var store = new SteamCore.CredentialStore() {
            @Override public SteamCore.Credentials load() {
                return new SteamCore.Credentials("fixture", "fixture", null);
            }
            @Override public void save(SteamCore.Credentials ignored) {}
            @Override public void clear() {}
        };
        var pool = Executors.newFixedThreadPool(2);
        try (var core = new SteamCore(store, ignored -> {})) {
            var field = SteamCore.class.getDeclaredField("http");
            field.setAccessible(true);
            field.set(core, offline);
            assertSame(offline, field.get(core));
            var unrelated = offline.newCall(new Request.Builder().url("https://other.invalid/").build());
            var other = pool.submit(() -> assertThrows(IOException.class, unrelated::execute));
            var download = new WorkshopDownload(core);
            var result = pool.submit(() -> assertThrows(IOException.class,
                    () -> download.download("123", temp.getRoot(), (phase, done, total) -> {})));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            download.cancel();
            result.get(1, TimeUnit.SECONDS);
            assertTrue(directory.get().isCanceled());
            assertFalse(unrelated.isCanceled());
            assertFalse(other.isDone());
            release.countDown();
            other.get(1, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
