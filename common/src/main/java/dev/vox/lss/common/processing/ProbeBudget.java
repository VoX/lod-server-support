package dev.vox.lss.common.processing;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Limits the time a game thread spends serializing loaded columns for LOD requests.
 *
 * <p>A loaded column is served from memory by the thread that owns the chunk: the server
 * thread, or on Folia the chunk's region thread. That thread also runs the game, so the
 * work has to be bounded, and counting columns does not bound it: one column costs a
 * fraction of a millisecond or several, depending on its content and on x-ray masking.
 * The bound is therefore time. In any {@link #WINDOW_NANOS} of wall time a thread spends
 * at most {@link #BUDGET_NANOS} here, plus the one column that crosses the line.
 *
 * <p>A column the budget leaves out is not lost. Its request is answered from disk, off
 * the game threads, and a later tick may still serve the fresher copy from memory.
 *
 * <p>The accounting is per thread: every Folia region gets its own allowance, and all the
 * players in one region share it. Each thread only touches its own slot.
 */
public final class ProbeBudget {
    /** One game tick. */
    public static final long WINDOW_NANOS = 50_000_000L;
    /** 3 ms of each window: six percent of the thread. */
    public static final long BUDGET_NANOS = 3_000_000L;
    /** {@code -Dlss.loadedServeBudgetMicros}: the budget in microseconds, for an operator
     *  who wants more or less of a tick spent here. Read once, when the service starts. */
    public static final String BUDGET_PROPERTY = "lss.loadedServeBudgetMicros";
    private static final long MIN_BUDGET_MICROS = 100;
    private static final long MAX_BUDGET_MICROS = 25_000;

    private static final class Slot {
        boolean open;
        long windowStart;
        long spent;
    }

    private final ThreadLocal<Slot> slots = ThreadLocal.withInitial(Slot::new);
    private final LongSupplier clock;
    private final long windowNanos;
    private final long budgetNanos;
    private final LongAdder cutShort = new LongAdder();

    public ProbeBudget() {
        this(System::nanoTime, WINDOW_NANOS, budgetNanos(Long.getLong(BUDGET_PROPERTY)));
    }

    /** The budget for a configured number of microseconds: the default when none is
     *  given, and never less than a tenth of a millisecond or more than half a window. */
    static long budgetNanos(Long configuredMicros) {
        if (configuredMicros == null) return BUDGET_NANOS;
        return Math.max(MIN_BUDGET_MICROS, Math.min(MAX_BUDGET_MICROS, configuredMicros)) * 1_000L;
    }

    public ProbeBudget(LongSupplier clock, long windowNanos, long budgetNanos) {
        this.clock = clock;
        this.windowNanos = windowNanos;
        this.budgetNanos = budgetNanos;
    }

    /** The clock the budget measures with; callers time their work on it. */
    public long now() {
        return this.clock.getAsLong();
    }

    /** True while the calling thread may serialize another column in the current window. */
    public boolean hasRemaining() {
        return slot(now()).spent < this.budgetNanos;
    }

    /** Books time the calling thread spent serializing, measured with {@link #now()}. */
    public void charge(long elapsedNanos) {
        slot(now()).spent += Math.max(0, elapsedNanos);
    }

    /** Counts one pass over a player's columns that stopped because the budget was spent. */
    public void noteCutShort() {
        this.cutShort.increment();
    }

    public long cutShortTotal() {
        return this.cutShort.sum();
    }

    /** The calling thread's slot, moved to a new window when the old one has ended. Work
     *  that runs across the boundary is booked to the new window, which errs on the side of
     *  the game. */
    private Slot slot(long now) {
        Slot slot = this.slots.get();
        if (!slot.open || now - slot.windowStart >= this.windowNanos) {
            slot.open = true;
            slot.windowStart = now;
            slot.spent = 0;
        }
        return slot;
    }
}
