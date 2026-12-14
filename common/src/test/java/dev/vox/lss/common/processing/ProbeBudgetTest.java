package dev.vox.lss.common.processing;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The time limit on serving loaded columns from memory. The clock is a counter the test
 * moves, in milliseconds for readability: an allowance of 3 that fills at 3 per 50.
 */
class ProbeBudgetTest {

    private final AtomicLong clock = new AtomicLong(1_000);
    private final ProbeBudget budget = new ProbeBudget(this.clock::get, 50, 3);

    /** Serializes one column that takes {@code cost} on the test clock. */
    private void serve(long cost) {
        long started = this.budget.now();
        this.clock.addAndGet(cost);
        this.budget.charge(this.budget.now() - started);
    }

    /** Serves columns of {@code cost} for as long as the budget allows; returns how many. */
    private int serveWhileAllowed(long cost) {
        int served = 0;
        // The bound is for a budget that is broken: the test then fails instead of hanging.
        while (this.budget.hasRemaining() && served < 100_000) {
            serve(cost);
            served++;
        }
        return served;
    }

    @Test
    void aThreadStopsOnceItsAllowanceIsSpent() {
        assertTrue(this.budget.hasRemaining(), "a thread starts with a full allowance");
        serve(1);
        serve(1);
        assertTrue(this.budget.hasRemaining(), "2 of 3 spent");
        serve(1);
        assertFalse(this.budget.hasRemaining(), "3 of 3 spent");
    }

    @Test
    void oneExpensiveColumnMayCrossTheLineAndNothingFollowsIt() {
        serve(20);
        assertFalse(this.budget.hasRemaining(),
                "the column that crossed the line was allowed; the next one is not");
    }

    @Test
    void theColumnThatCrossedTheLineIsPaidBackFirst() {
        // 20 spent against 3: 17 owed.
        serve(20);
        this.clock.addAndGet(250);
        assertFalse(this.budget.hasRemaining(), "five ticks later 15 of the 17 are back");
        this.clock.addAndGet(50);
        assertTrue(this.budget.hasRemaining(), "one more tick clears the debt");
    }

    @Test
    void theAllowanceFillsWithTimeNotAtAWindowEdge() {
        serve(3);
        assertFalse(this.budget.hasRemaining());
        this.clock.addAndGet(16);
        assertFalse(this.budget.hasRemaining(), "16 of the 17 it takes to fill one unit");
        this.clock.addAndGet(1);
        assertTrue(this.budget.hasRemaining(), "one unit is back; no edge to wait for");
    }

    /** The reason for filling with time: a pass that comes a little early in its tick
     *  (49.8 ms after the last one, not 50) must not find the whole tick's allowance
     *  still spent. With a window that reopened only when a thread asked 50 ms after it
     *  opened, about a third of all ticks under load got nothing. */
    @Test
    void aTickThatComesALittleEarlyStillGetsItsShare() {
        assertEquals(3, serveWhileAllowed(1), "the first tick spends the allowance");
        this.clock.addAndGet(46);                    // the next pass: 49 after the last began
        assertTrue(this.budget.hasRemaining(), "an early tick is not sent away empty");
        int served = serveWhileAllowed(1);
        assertTrue(served == 2 || served == 3, "it gets what has filled since (2, or 3 with what fills meanwhile): " + served);
    }

    @Test
    void overManyTicksAThreadSpendsItsShareAndNoMore() {
        // Columns of 2 against an allowance of 3: every pass overruns by one. Forty
        // ticks of 50 fill 120, and that is what gets spent, to within one allowance.
        long spent = 0;
        for (int tick = 0; tick < 40; tick++) {
            long before = this.clock.get();
            spent += 2L * serveWhileAllowed(2);
            this.clock.set(before + 50);
        }
        assertTrue(spent >= 118 && spent <= 124, "spent " + spent + " of 120 filled");
    }

    @Test
    void aStallIsPaidBackInUnderASecond() {
        // A collection pause inside the measured work: 5000 booked against 3. The debt is
        // capped at sixteen budgets (48), which sixteen ticks pay back.
        serve(5_000);
        assertFalse(this.budget.hasRemaining());
        this.clock.addAndGet(800);
        assertFalse(this.budget.hasRemaining(), "sixteen ticks later the 48 owed are back, and nothing more");
        this.clock.addAndGet(50);
        assertTrue(this.budget.hasRemaining(), "the seventeenth tick serves again: 0.85 s, not 5000 ticks");
    }

    /** The cap is in budgets, not in time, so a small configured budget recovers as fast
     *  as the default. Capped at one window it took a budget of a tenth of a millisecond
     *  25 seconds to serve again after one 50 ms stall. */
    @Test
    void aSmallBudgetRecoversFromAStallJustAsFast() {
        var small = new ProbeBudget(this.clock::get, 50_000, 100);      // microseconds: 0.1 ms per 50 ms
        assertTrue(small.hasRemaining());
        long started = small.now();
        this.clock.addAndGet(50_000);                                    // one 50 ms stall
        small.charge(small.now() - started);
        assertFalse(small.hasRemaining());
        this.clock.addAndGet(800_000);
        assertFalse(small.hasRemaining(), "sixteen windows pay the debt back");
        this.clock.addAndGet(50_000);
        assertTrue(small.hasRemaining(), "and the seventeenth serves again");
    }

    @Test
    void anIdleThreadHoldsOneAllowanceNotMany() {
        assertTrue(this.budget.hasRemaining());
        this.clock.addAndGet(60_000);
        assertEquals(3, serveWhileAllowed(1), "a minute of idling saves up no more than one allowance");
    }

    @Test
    void everyThreadHasItsOwnAllowance() throws Exception {
        serve(3);
        assertFalse(this.budget.hasRemaining());
        var otherThreadHasBudget = new AtomicBoolean();
        var other = new Thread(() -> otherThreadHasBudget.set(this.budget.hasRemaining()));
        other.start();
        other.join();
        assertTrue(otherThreadHasBudget.get(), "another thread is not charged for this one");
    }

    @Test
    void theConfiguredBudgetIsClamped() {
        assertEquals(ProbeBudget.BUDGET_NANOS, ProbeBudget.budgetNanos(null), "unset: the default");
        assertEquals(5_000_000L, ProbeBudget.budgetNanos(5_000L));
        assertEquals(100_000L, ProbeBudget.budgetNanos(1L), "never less than a tenth of a millisecond");
        assertEquals(25_000_000L, ProbeBudget.budgetNanos(1_000_000L), "never more than half a tick");
        assertEquals(0L, ProbeBudget.budgetNanos(0L), "zero switches the limit off");
        assertEquals(0L, ProbeBudget.budgetNanos(-7L));
    }

    @Test
    void aBudgetOfZeroIsNoLimit() {
        var off = new ProbeBudget(this.clock::get, 50, ProbeBudget.budgetNanos(0L));
        assertFalse(off.limited());
        for (int i = 0; i < 1_000; i++) {
            assertTrue(off.hasRemaining());
            long started = off.now();
            this.clock.addAndGet(20);
            off.charge(off.now() - started);
        }
        assertTrue(this.budget.limited());
    }

    @Test
    void passesCutShortAreCounted() {
        assertEquals(0, this.budget.cutShortTotal());
        this.budget.noteCutShort();
        this.budget.noteCutShort();
        assertEquals(2, this.budget.cutShortTotal());
    }

    /** The flag is a plain whole number of microseconds; anything else is no value at all. */
    @Test
    void theFlagIsReadAsAPlainDecimalNumber() {
        assertEquals(null, ProbeBudget.configuredMicros(null), "not set");
        assertEquals(5_000L, ProbeBudget.configuredMicros(" 5000 "));
        assertEquals(500L, ProbeBudget.configuredMicros("0500"), "decimal, not octal");
        assertEquals(0L, ProbeBudget.configuredMicros("0"));
        assertEquals(null, ProbeBudget.configuredMicros("3ms"));
        assertEquals(null, ProbeBudget.configuredMicros("1e4"));
        assertEquals(null, ProbeBudget.configuredMicros(""));
        assertEquals(null, ProbeBudget.configuredMicros("0x10"));
        assertEquals(5L, ProbeBudget.configuredMicros("+5"));
        assertEquals(Long.MAX_VALUE, ProbeBudget.configuredMicros("99999999999999999999"), "too long for a long, still a number");
        assertEquals(0L, ProbeBudget.budgetNanos(ProbeBudget.configuredMicros("-99999999999999999999")), "and far below zero is off");
        assertEquals("Time limit for sending loaded chunks: 25000 microseconds per tick "
                        + "(-Dlss.loadedServeBudgetMicros=99999999999999999999; the least is 100 and the most 25000)",
                ProbeBudget.describeFlag("99999999999999999999"));
    }

    /** An operator who sets the flag is told what it came to; a flag that is not set says nothing. */
    @Test
    void aFlagThatIsSetSaysWhatItCameTo() {
        assertEquals(null, ProbeBudget.describeFlag(null));
        assertEquals("Time limit for sending loaded chunks: off (-Dlss.loadedServeBudgetMicros=0)",
                ProbeBudget.describeFlag("0"));
        assertEquals("Time limit for sending loaded chunks: off (-Dlss.loadedServeBudgetMicros=-1)",
                ProbeBudget.describeFlag("-1"));
        assertEquals("Time limit for sending loaded chunks: 5000 microseconds per tick (-Dlss.loadedServeBudgetMicros=5000)",
                ProbeBudget.describeFlag("5000"));
        assertEquals("Time limit for sending loaded chunks: 25000 microseconds per tick "
                        + "(-Dlss.loadedServeBudgetMicros=999999; the least is 100 and the most 25000)",
                ProbeBudget.describeFlag("999999"));
        assertEquals("Time limit for sending loaded chunks: -Dlss.loadedServeBudgetMicros=3ms is not a whole number of "
                        + "microseconds; the default of 3000 applies",
                ProbeBudget.describeFlag("3ms"));
    }
}
