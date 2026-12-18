package dev.vox.lss.common.processing;

import dev.vox.lss.common.LSSLogger;

/**
 * Builds a lazily built table before the game thread first needs it.
 *
 * <p>The table of block-state names is built on first use and guarded by a lock, so whoever
 * asks first pays for it. That was the server thread's first in-memory serve after a start:
 * about 90 ms there with the game's own blocks (measured on a join), and more with every mod
 * that adds blocks. Started when the service starts, the build runs on its own thread, and a
 * serve that arrives before it is done waits for that build instead of doing it alone.
 */
public final class StartupWarmUp {
    private StartupWarmUp() {}

    /**
     * Runs {@code build} on a daemon thread. Its priority is the one of the thread that starts
     * it (the game thread's own, as it happens): the game thread may come to wait for this very
     * build, and must not wait behind a thread the system schedules last (Windows honours
     * priorities; this thread once asked for the lowest). A failure is logged once and
     * otherwise left alone: the first real use runs the same build and fails the way it always
     * did, where the code around it knows what that means.
     */
    public static Thread start(String what, Runnable build) {
        var thread = new Thread(() -> {
            try {
                build.run();
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError error) throw error;
                LSSLogger.warn("Preparing " + what + " ahead of the first use failed; the first use will try again", failure);
            }
        }, "LSS Warm-up");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
