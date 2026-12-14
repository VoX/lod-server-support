package dev.vox.lss.common.processing;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Limits the time a game thread spends serializing loaded columns for LOD requests.
 *
 * <p>A loaded column is served from memory by the thread that owns the chunk: the server
 * thread, or on Folia the thread that is ticking the chunk's region. That thread also runs
 * the game, so the work has to be bounded, and counting columns does not bound it: one
 * column costs a fraction of a millisecond or several, depending on its content and on
 * x-ray masking. The bound is therefore time.
 *
 * <p>Each thread has an allowance that fills at {@link #BUDGET_NANOS} per
 * {@link #WINDOW_NANOS} of wall time and holds at most one {@code BUDGET_NANOS}. A thread
 * may start a column while its allowance is above zero, and the column's whole cost is
 * taken from it, so the one that crosses the line is paid back before the next one
 * starts. Over any long stretch a thread therefore spends at most that share of its time
 * here (six percent by default), whatever a single column costs, and a tick that comes a
 * little early or late changes nothing: there is no window edge to fall on either side
 * of. The debt is capped at {@link #DEBT_BUDGETS} budgets, so a single stall (a collection
 * pause inside the measured work) silences a thread for under a second, whatever the
 * budget is set to, and not for minutes.
 *
 * <p>A column the allowance leaves out is not lost. It is served on a later tick, or its
 * request is answered from disk, off the game threads; the caller decides which.
 *
 * <p>The accounting is per thread, and each thread only touches its own slot. On Paper
 * that is the server thread. On Folia it is each thread of the region pool: regions
 * ticked by the same thread share its allowance, and all the players in them with it.
 */
public final class ProbeBudget {
    /** One game tick. */
    public static final long WINDOW_NANOS = 50_000_000L;
    /** 3 ms of each window: six percent of the thread. */
    public static final long BUDGET_NANOS = 3_000_000L;
    /** {@code -Dlss.loadedServeBudgetMicros}: the budget in microseconds (a plain whole
     *  number), for an operator who wants more or less of a tick spent here; {@code 0}
     *  removes the time limit and leaves the count caps alone. Read once, when the service
     *  starts, which logs what a flag that is set came to. Without the limit the pass is
     *  not quite 0.24.0's: it still skips positions whose disk read is under way, Folia
     *  tasks still take at most 64 handed-back claims, and on Fabric a generated chunk
     *  that is ready is served even past its timeout. */
    public static final String BUDGET_PROPERTY = "lss.loadedServeBudgetMicros";
    private static final long MIN_BUDGET_MICROS = 100;
    /** The most a thread can owe, in budgets. Paying that back and filling up again takes
     *  one window more than this many: 0.85 s. */
    static final long DEBT_BUDGETS = 16;
    private static final long MAX_BUDGET_MICROS = 25_000;

    private static final class Slot {
        boolean open;
        long last;
        /** Nanoseconds this thread may still spend; negative while a column is being paid back. */
        long available;
        /** What the last refill's division left over, so that small steps add up exactly. */
        long remainder;
    }

    private final ThreadLocal<Slot> slots = ThreadLocal.withInitial(Slot::new);
    private final LongSupplier clock;
    private final long windowNanos;
    private final long budgetNanos;
    /** The most a slot can owe. */
    private final long debtFloorNanos;
    /** The clock time after which a slot is full again whatever it owed. */
    private final long fullRefillNanos;
    private final LongAdder cutShort = new LongAdder();

    public ProbeBudget() {
        this(System::nanoTime, WINDOW_NANOS, budgetNanos(configuredMicros(System.getProperty(BUDGET_PROPERTY))));
        // An operator who sets the flag gets told what it came to: a value that is not a
        // number used to become the default without a word, and nothing said "off".
        String flag = System.getProperty(BUDGET_PROPERTY);
        String said = describeFlag(flag);
        if (said != null) {
            if (configuredMicros(flag) == null) dev.vox.lss.common.LSSLogger.warn(said);
            else dev.vox.lss.common.LSSLogger.info(said);
        }
    }

    /** The flag's value as a whole number of microseconds, in plain decimal; null when the
     *  flag is not set or is not such a number. */
    static Long configuredMicros(String flag) {
        if (flag == null) return null;
        String digits = flag.trim();
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException notALong) {
            // More digits than a long holds is still a number: far out of range, on one side.
            if (digits.matches("[+-]?\\d+")) return digits.startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE;
            return null;
        }
    }

    /** One line for the log about a flag that is set: the limit in force, and why when
     *  that is not the number given. Null when the flag is not set. */
    static String describeFlag(String flag) {
        if (flag == null) return null;
        String given = "-D" + BUDGET_PROPERTY + "=" + flag;
        Long micros = configuredMicros(flag);
        if (micros == null) {
            return "Time limit for sending loaded chunks: " + given + " is not a whole number of microseconds; the default of "
                    + BUDGET_NANOS / 1_000L + " applies";
        }
        long inForce = budgetNanos(micros) / 1_000L;
        if (inForce == 0) return "Time limit for sending loaded chunks: off (" + given + ")";
        return "Time limit for sending loaded chunks: " + inForce + " microseconds per tick (" + given
                + (inForce == micros ? ")" : "; the least is " + MIN_BUDGET_MICROS + " and the most " + MAX_BUDGET_MICROS + ")");
    }

    /** The budget for a configured number of microseconds: the default when none is
     *  given, no limit for zero or less, and otherwise never less than a tenth of a
     *  millisecond or more than half a window. */
    static long budgetNanos(Long configuredMicros) {
        if (configuredMicros == null) return BUDGET_NANOS;
        if (configuredMicros <= 0) return 0;
        return Math.max(MIN_BUDGET_MICROS, Math.min(MAX_BUDGET_MICROS, configuredMicros)) * 1_000L;
    }

    /** A budget of zero or less is no limit at all. */
    public ProbeBudget(LongSupplier clock, long windowNanos, long budgetNanos) {
        this.clock = clock;
        this.windowNanos = windowNanos;
        this.budgetNanos = Math.max(0, budgetNanos);
        this.debtFloorNanos = this.budgetNanos * DEBT_BUDGETS;
        // From the deepest debt to full, plus one unit for the division.
        this.fullRefillNanos = (DEBT_BUDGETS + 1) * windowNanos + 1;
    }

    /** False when the time limit is switched off. */
    public boolean limited() {
        return this.budgetNanos > 0;
    }

    /** The clock the budget measures with; callers time their work on it. */
    public long now() {
        return this.clock.getAsLong();
    }

    /** True while the calling thread may serialize another column. */
    public boolean hasRemaining() {
        return this.budgetNanos == 0 || refilled().available > 0;
    }

    /** Books time the calling thread spent serializing, measured with {@link #now()}. */
    public void charge(long elapsedNanos) {
        if (this.budgetNanos == 0) return;
        Slot slot = refilled();
        slot.available = Math.max(-this.debtFloorNanos, slot.available - Math.max(0, elapsedNanos));
    }

    /** Counts one pass over a player's columns that stopped because the budget was spent. */
    public void noteCutShort() {
        this.cutShort.increment();
    }

    public long cutShortTotal() {
        return this.cutShort.sum();
    }

    /** The calling thread's slot with the time since its last use credited. A thread's
     *  first use starts it full. */
    private Slot refilled() {
        Slot slot = this.slots.get();
        long now = now();
        if (!slot.open) {
            slot.open = true;
            slot.last = now;
            slot.available = this.budgetNanos;
            return slot;
        }
        long elapsed = now - slot.last;
        if (elapsed <= 0) return slot;
        slot.last = now;
        if (elapsed >= this.fullRefillNanos) {
            slot.available = this.budgetNanos;
            slot.remainder = 0;
            return slot;
        }
        long credit = elapsed * this.budgetNanos + slot.remainder;
        slot.available += credit / this.windowNanos;
        slot.remainder = credit % this.windowNanos;
        if (slot.available >= this.budgetNanos) {
            slot.available = this.budgetNanos;
            slot.remainder = 0;
        }
        return slot;
    }
}
