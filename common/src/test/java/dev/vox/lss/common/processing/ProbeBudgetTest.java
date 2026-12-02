package dev.vox.lss.common.processing;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The time limit on serving loaded columns from memory. The clock is a counter the test
 * moves, in milliseconds for readability: a window of 50 with a budget of 3.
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

    @Test
    void aThreadStopsOnceItsBudgetIsSpent() {
        assertTrue(this.budget.hasRemaining(), "a fresh window has budget");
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
    void theBudgetReturnsWithTheNextWindow() {
        // The window opens at a thread's first question, which callers ask before the work.
        assertTrue(this.budget.hasRemaining());
        serve(3);
        assertFalse(this.budget.hasRemaining());
        this.clock.addAndGet(46);
        assertFalse(this.budget.hasRemaining(), "49 into the window: still the same one");
        this.clock.addAndGet(1);
        assertTrue(this.budget.hasRemaining(), "50 into it: a new window");
    }

    @Test
    void workThatRunsPastTheWindowIsBookedToTheNewOne() {
        serve(1);
        serve(60);
        assertFalse(this.budget.hasRemaining(),
                "a column that outlasted the window leaves the new one spent");
        this.clock.addAndGet(50);
        assertTrue(this.budget.hasRemaining());
    }

    @Test
    void everyThreadHasItsOwnAllowance() throws Exception {
        serve(3);
        assertFalse(this.budget.hasRemaining());
        var otherThreadHasBudget = new AtomicBoolean();
        var other = new Thread(() -> otherThreadHasBudget.set(this.budget.hasRemaining()));
        other.start();
        other.join();
        assertTrue(otherThreadHasBudget.get(), "another region's thread is not charged for this one");
    }

    @Test
    void theConfiguredBudgetIsClamped() {
        assertEquals(ProbeBudget.BUDGET_NANOS, ProbeBudget.budgetNanos(null), "unset: the default");
        assertEquals(5_000_000L, ProbeBudget.budgetNanos(5_000L));
        assertEquals(100_000L, ProbeBudget.budgetNanos(0L), "never nothing at all");
        assertEquals(100_000L, ProbeBudget.budgetNanos(-7L));
        assertEquals(25_000_000L, ProbeBudget.budgetNanos(1_000_000L), "never more than half a tick");
    }

    @Test
    void passesCutShortAreCounted() {
        assertEquals(0, this.budget.cutShortTotal());
        this.budget.noteCutShort();
        this.budget.noteCutShort();
        assertEquals(2, this.budget.cutShortTotal());
    }
}
