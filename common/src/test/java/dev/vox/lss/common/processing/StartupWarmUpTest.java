package dev.vox.lss.common.processing;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StartupWarmUpTest {
    @Test void theBuildRunsOnItsOwnDaemonThreadAndTheCallerDoesNotWait() throws Exception {
        var release = new CountDownLatch(1); var ran = new AtomicReference<Thread>();
        Thread caller = Thread.currentThread();
        Thread warm = StartupWarmUp.start("a table", () -> {
            ran.set(Thread.currentThread());
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        // start() has returned while the build still waits: the caller was not held.
        assertTrue(warm.isAlive()); assertTrue(warm.isDaemon());
        // The game thread may come to wait for this build: it must not wait behind a thread scheduled last.
        assertEquals(caller.getPriority(), warm.getPriority());
        release.countDown(); warm.join(10_000);
        assertFalse(warm.isAlive()); assertSame(warm, ran.get()); assertNotSame(caller, ran.get());
    }

    @Test void aBuildThatFailsStaysOnItsThread() throws Exception {
        var uncaught = new AtomicReference<Throwable>();
        Thread warm = StartupWarmUp.start("a table", () -> { throw new IllegalStateException("a modded property collides state names"); });
        warm.setUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
        warm.join(10_000);
        assertFalse(warm.isAlive());
        assertNull(uncaught.get(), "the first real use fails where the failure means something; this thread only went ahead of it");
    }
}
