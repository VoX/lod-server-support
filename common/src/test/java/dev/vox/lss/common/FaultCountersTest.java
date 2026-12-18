package dev.vox.lss.common;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FaultCountersTest {

    private final AtomicLong now = new AtomicLong();
    private final List<String> logged = new ArrayList<>();
    private final FaultCounters counters = new FaultCounters(this.now::get, this.logged::add);

    @Test
    void nothingFailedPrintsNothing() {
        assertEquals("", this.counters.diagLine());
    }

    /** The test seam for suites that make production code record into the process-wide
     *  registry: a forgotten site is off the line, and the others stay. */
    @Test
    void aForgottenSiteIsOffTheDiagnosticsLine() {
        this.counters.record(FaultCounters.Site.BIOME_SHAPE, "a layout nobody knows");
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "kept");
        assertEquals("Recovered errors: store.maintenance=1 biome.shape=1", this.counters.diagLine());
        this.counters.forgetForTest(FaultCounters.Site.BIOME_SHAPE);
        assertEquals(0, this.counters.count(FaultCounters.Site.BIOME_SHAPE));
        assertEquals("Recovered errors: store.maintenance=1", this.counters.diagLine());
    }

    @Test
    void everySurvivedFailureIsCountedUnderItsSite() {
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, new IllegalStateException("disk full"));
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "checkpoint failed");
        this.counters.record(FaultCounters.Site.PERMISSION_CHECK, (Throwable) null);
        assertEquals(2, this.counters.count(FaultCounters.Site.STORE_MAINTENANCE));
        assertEquals(1, this.counters.count(FaultCounters.Site.PERMISSION_CHECK));
        assertEquals(0, this.counters.count(FaultCounters.Site.VANISH_CHECK));
        assertEquals("Recovered errors: store.maintenance=2 permission.check=1", this.counters.diagLine());
    }

    /** A survived failure is logged as one line, with no stack trace. The line has to say
     *  where the failure came from, or a NullPointerException in it cannot be found. */
    @Test
    void aLoggedFailureNamesTheFramesItCameFrom() {
        this.counters.record(FaultCounters.Site.SAVE_HOOK, new IllegalStateException("store closed"));

        assertEquals(1, this.logged.size());
        String line = this.logged.get(0);
        assertTrue(line.contains("IllegalStateException: store closed"), line);
        assertTrue(line.contains(" at " + FaultCountersTest.class.getName() + ".aLoggedFailureNamesTheFramesItCameFrom("),
                "the first frame is where it was thrown: " + line);
        assertTrue(line.contains(" < "), "and the callers follow: " + line);
        assertTrue(line.split(" < ").length <= 10, "a handful of frames, not the whole stack: " + line);
    }

    @Test
    void theFirstFailureIsLoggedAtOnceAndARepeatingOneAtMostOnceEveryTenMinutesPerSite() {
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "first");
        for (int i = 0; i < 50; i++) {
            this.now.addAndGet(1_000);
            this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "again");
        }
        assertEquals(1, this.logged.size(), "50 seconds of repeats stay quiet");
        assertTrue(this.logged.get(0).contains("store.maintenance") && this.logged.get(0).contains("first"));

        // Another site is not silenced by the first one's window.
        this.counters.record(FaultCounters.Site.VANISH_CHECK, "other site");
        assertEquals(2, this.logged.size());

        this.now.addAndGet(540_000);
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "still inside the window");
        assertEquals(2, this.logged.size(), "590 seconds: a backend that fails on every call is not a line a minute");
        this.now.addAndGet(10_000);
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "after the window");
        assertEquals(3, this.logged.size());
        assertTrue(this.logged.get(2).contains("(52 since the last report)"), this.logged.get(2));
        assertTrue(this.logged.get(2).contains("Total so far: 53"), this.logged.get(2));
        assertEquals(53, this.counters.count(FaultCounters.Site.STORE_MAINTENANCE));
    }

    @Test
    void aDescriptionIsBuiltOnlyForALineThatIsWrittenAndACauseThatCannotBePrintedNeverEscapes() {
        var built = new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < 1000; i++) {
            this.counters.record(FaultCounters.Site.PERMISSION_CHECK, () -> "check " + built.incrementAndGet());
        }
        assertEquals(1, built.get(), "a check that throws on every call must not build a string per call");
        assertEquals(1000, this.counters.count(FaultCounters.Site.PERMISSION_CHECK));

        // The dirty listener's catch used to swallow everything; counting must not change that.
        var unprintable = new RuntimeException() {
            @Override
            public String toString() {
                throw new IllegalStateException("toString failed");
            }
        };
        this.counters.record(FaultCounters.Site.DIRTY_LISTENER, unprintable);
        this.counters.record(FaultCounters.Site.VANISH_CHECK, () -> {
            throw new IllegalStateException("supplier failed");
        });
        assertEquals(1, this.counters.count(FaultCounters.Site.DIRTY_LISTENER));
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("dirty") && !line.contains("toString failed")),
                this.logged.toString());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("could not be described")), this.logged.toString());
    }

    /** A failure inside the game's own save reads as a threat to the world. The line says that
     *  the chunk was saved all the same, and asks for the report that would get it fixed. */
    @Test
    void aSurvivedHookFailureSaysTheChunkItselfIsSafe() {
        this.counters.record(FaultCounters.Site.SAVE_HOOK, new IllegalStateException("store closed"));
        this.counters.record(FaultCounters.Site.LOAD_HOOK, new IllegalStateException("store closed"));
        this.counters.record(FaultCounters.Site.STORE_MAINTENANCE, "checkpoint failed");

        assertEquals(3, this.logged.size());
        assertTrue(this.logged.get(0).endsWith("Total so far: 1. The chunk itself was saved as usual; only its distant terrain "
                + "may be out of date. Please report this line."), this.logged.get(0));
        assertTrue(this.logged.get(1).endsWith("Total so far: 1. The chunk itself loaded as usual. Please report this line."),
                this.logged.get(1));
        assertTrue(this.logged.get(2).endsWith("Total so far: 1."), "other sites say nothing more: " + this.logged.get(2));
    }
}
