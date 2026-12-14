package dev.vox.lss.test;

import dev.vox.lss.common.processing.ProbeBudget;
import net.fabricmc.api.ModInitializer;

/**
 * Game tests count in ticks, and a game-test server ticks as fast as it can; the time limit on
 * serving loaded chunks counts wall time. The two do not mix: one stall inside a serialization
 * (a cold JVM's first column, a collection) leaves a thread owing up to sixteen allowances,
 * which is 0.85 s without a loaded serve or a finished generation, and at a tick every half
 * millisecond that is more ticks than a test may take. It is the family of the region-fault
 * test's race (docs/operations/test-flakes.md): a deadline in ticks against work in wall time.
 *
 * <p>So the services game tests build have no time limit. The tests of the limit itself bring
 * their own budget and their own clock, and the limit on real servers is exercised by the
 * soaks and the real-stack runs. A flag given on the command line is left alone.
 */
public final class GameTestSetup implements ModInitializer {
    @Override
    public void onInitialize() {
        if (System.getProperty(ProbeBudget.BUDGET_PROPERTY) == null) {
            System.setProperty(ProbeBudget.BUDGET_PROPERTY, "0");
        }
    }
}
