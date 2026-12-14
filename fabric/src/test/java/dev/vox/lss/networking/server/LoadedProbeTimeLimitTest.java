package dev.vox.lss.networking.server;

import dev.vox.lss.common.PositionUtil;
import dev.vox.lss.common.processing.IncomingRequest;
import dev.vox.lss.common.processing.LoadedColumnData;
import dev.vox.lss.common.processing.ProbeBudget;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * The time limit on serving loaded chunks from memory on the server thread (#455).
 *
 * <p>The pass over a player's wanted positions used to be capped by count alone (512
 * positions a player, 2048 serializations a tick), and a column costs anything from a
 * fraction of a millisecond to several with x-ray masking, so the pass could take most of
 * a tick. It now stops when the thread's allowance is spent. The clock is a counter the
 * serializer moves, in milliseconds for readability: 3 in every 50.
 */
class LoadedProbeTimeLimitTest {

    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final LevelChunk LOADED = mock(LevelChunk.class, withSettings().stubOnly());
    private static final LongPredicate SKIP_NOTHING = packed -> false;
    private static final int NO_COUNT_LIMIT = Integer.MAX_VALUE;

    private final AtomicLong clock = new AtomicLong(1_000);
    private final ProbeBudget budget = new ProbeBudget(this.clock::get, 50, 3);
    private final AtomicInteger serialized = new AtomicInteger();

    private static IncomingRequest[] wanted(int count) {
        var requests = new IncomingRequest[count];
        for (int i = 0; i < count; i++) requests[i] = new IncomingRequest(i, 0, -1);
        return requests;
    }

    /** A serializer whose every column takes {@code cost} on the test clock. */
    private RequestProcessingService.LoadedChunkSerializer columnsThatCost(long cost) {
        return (chunk, cx, cz, packed) -> {
            this.serialized.incrementAndGet();
            this.clock.addAndGet(cost);
            return new LoadedColumnData(cx, cz, new byte[]{1}, 1);
        };
    }

    private RequestProcessingService.ProbePass fullPass(IncomingRequest[] requests,
            RequestProcessingService.LoadedChunkLookup chunks,
            RequestProcessingService.LoadedChunkSerializer serializer) {
        return RequestProcessingService.probeLoaded(requests, NO_COUNT_LIMIT, this.budget,
                SKIP_NOTHING, chunks, serializer);
    }

    private Long2ObjectMap<LoadedColumnData> pass(IncomingRequest[] requests,
            RequestProcessingService.LoadedChunkLookup chunks,
            RequestProcessingService.LoadedChunkSerializer serializer) {
        return fullPass(requests, chunks, serializer).probes();
    }

    @Test
    void aPassStopsWhenTheThreadHasSpentItsTime() {
        var probes = pass(wanted(5), (cx, cz) -> LOADED, columnsThatCost(2));

        assertEquals(2, this.serialized.get(),
                "2 spent leaves room for one more column; 4 spent ends the pass");
        assertEquals(2, probes.size(), "what was serialized is returned; the rest are probe misses");
        assertTrue(probes.containsKey(PositionUtil.packPosition(0, 0)));
        assertTrue(probes.containsKey(PositionUtil.packPosition(1, 0)));
        assertEquals(1, this.budget.cutShortTotal());
    }

    /** What the pass had no time for is not sent to disk. The disk has an older copy of a
     *  chunk that changed since its last save, and none of one that was never saved; the
     *  pass names the loaded positions it left, and the router holds them for a tick. */
    @Test
    void loadedChunksThePassHadNoTimeForAreNamedSoThatTheyWait() {
        // Position 3 is not loaded: it is a probe miss like any other, and reads from disk.
        var pass = fullPass(wanted(6), (cx, cz) -> cx == 3 ? null : LOADED, columnsThatCost(2));

        assertEquals(2, pass.probes().size());
        assertEquals(3, pass.unserved().size(), "2, 4 and 5 are loaded and wait");
        assertTrue(pass.unserved().contains(PositionUtil.packPosition(2, 0)));
        assertTrue(pass.unserved().contains(PositionUtil.packPosition(4, 0)));
        assertTrue(pass.unserved().contains(PositionUtil.packPosition(5, 0)));
        assertFalse(pass.unserved().contains(PositionUtil.packPosition(3, 0)));
        assertEquals(2, this.serialized.get(), "looking up what is loaded serializes nothing");
        assertEquals(1, this.budget.cutShortTotal(), "one pass was stopped, however many positions wait");
    }

    @Test
    void aSkippedPositionIsNotHeld() {
        // Position 4's column is already on its way to the client: nothing to wait for.
        var pass = RequestProcessingService.probeLoaded(wanted(6), NO_COUNT_LIMIT, this.budget,
                packed -> packed == PositionUtil.packPosition(4, 0),
                (cx, cz) -> LOADED, columnsThatCost(2));

        assertFalse(pass.unserved().contains(PositionUtil.packPosition(4, 0)));
        assertEquals(3, pass.unserved().size(), "2, 3 and 5");
    }

    @Test
    void cheapColumnsAreAllServed() {
        // A thousandth of the budget each: the count caps are what bound a pass like this.
        var cheap = new ProbeBudget(this.clock::get, 50_000, 3_000);
        var pass = RequestProcessingService.probeLoaded(wanted(400), NO_COUNT_LIMIT, cheap,
                SKIP_NOTHING, (cx, cz) -> LOADED, columnsThatCost(3));

        assertEquals(400, pass.probes().size());
        assertTrue(pass.unserved().isEmpty(), "nothing waits when there was time for everything");
        assertEquals(0, cheap.cutShortTotal());
    }

    /** Who goes first in the next tick depends on whether a pass spent the thread's time
     *  ({@code ProbeRotation}), and a column that fails to serialize spends it like any other:
     *  a player whose chunks all fail has had its turn, and must not keep the front. */
    @Test
    void aPassSaysWhetherItSpentTheThreadsTime() {
        var failed = RequestProcessingService.probeLoaded(wanted(5), NO_COUNT_LIMIT, this.budget,
                SKIP_NOTHING, (cx, cz) -> LOADED, (chunk, cx, cz, packed) -> { this.clock.addAndGet(2); return null; });
        assertTrue(failed.probes().isEmpty() && !failed.unserved().isEmpty(), "premise: nothing served, the rest waits");
        assertTrue(failed.spentTime(), "two columns were tried and charged");

        var nothingLoaded = RequestProcessingService.probeLoaded(wanted(5), NO_COUNT_LIMIT, this.budget,
                SKIP_NOTHING, (cx, cz) -> null, columnsThatCost(2));
        assertFalse(nothingLoaded.spentTime(), "lookups are not the thread's time");

        var noTimeLeft = RequestProcessingService.probeLoaded(wanted(5), NO_COUNT_LIMIT, this.budget,
                SKIP_NOTHING, (cx, cz) -> LOADED, columnsThatCost(2));
        assertTrue(!noTimeLeft.unserved().isEmpty() && !noTimeLeft.spentTime(), "a pass that found the time gone got none of it");
    }

    @Test
    void theDiagLineAppearsOnceTheLimitHasDoneSomething() {
        assertNull(RequestProcessingService.loadedServesLine(0, 0, 0), "nothing happened: no line");
        assertEquals("Loaded serves: time_limited=3, waited=7, generation_waited=0",
                RequestProcessingService.loadedServesLine(3, 7, 0));
        assertEquals("Loaded serves: time_limited=0, waited=0, generation_waited=5",
                RequestProcessingService.loadedServesLine(0, 0, 5), "a finished generation that waited shows too");
    }

    @Test
    void theNextPlayerInTheSameTickFindsNoTimeLeft() {
        pass(wanted(5), (cx, cz) -> LOADED, columnsThatCost(2));
        int afterTheFirst = this.serialized.get();

        var second = pass(wanted(5), (cx, cz) -> LOADED, columnsThatCost(2));

        assertEquals(afterTheFirst, this.serialized.get(), "the allowance is the thread's, not the player's");
        assertTrue(second.isEmpty());
        assertEquals(2, this.budget.cutShortTotal(), "each pass the limit stopped is counted");
    }

    @Test
    void theTimeReturnsWithTheNextTick() {
        pass(wanted(5), (cx, cz) -> LOADED, columnsThatCost(2));
        this.clock.addAndGet(50);

        var next = pass(wanted(5), (cx, cz) -> LOADED, columnsThatCost(2));

        assertFalse(next.isEmpty(), "a tick later the thread serves from memory again");
    }

    @Test
    void aPassWithNothingLoadedIsNotCountedAsCutShort() {
        pass(wanted(5), (cx, cz) -> LOADED, columnsThatCost(2));
        long cutsBefore = this.budget.cutShortTotal();

        // No time left, but nothing to serialize either: every position is unloaded.
        var probes = pass(wanted(5), (cx, cz) -> null, columnsThatCost(2));

        assertTrue(probes.isEmpty());
        assertEquals(cutsBefore, this.budget.cutShortTotal(),
                "the limit stopped nothing here, so it counts nothing");
    }

    @Test
    void skippedAndUnloadedPositionsCostNoTime() {
        // Positions 0 and 1 are skipped, 2 is not loaded: only 3 and 4 reach the serializer.
        var probes = RequestProcessingService.probeLoaded(wanted(5), NO_COUNT_LIMIT, this.budget,
                packed -> packed == PositionUtil.packPosition(0, 0) || packed == PositionUtil.packPosition(1, 0),
                (cx, cz) -> cx == 2 ? null : LOADED, columnsThatCost(1)).probes();

        assertEquals(2, probes.size());
        assertTrue(probes.containsKey(PositionUtil.packPosition(3, 0)));
        assertTrue(probes.containsKey(PositionUtil.packPosition(4, 0)));
        assertTrue(this.budget.hasRemaining(), "2 of 3 spent");
    }

    @Test
    void aColumnThatCouldNotBeSerializedStillCostsItsTime() {
        RequestProcessingService.LoadedChunkSerializer failing = (chunk, cx, cz, packed) -> {
            this.serialized.incrementAndGet();
            this.clock.addAndGet(2);
            return null;
        };

        var probes = pass(wanted(5), (cx, cz) -> LOADED, failing);

        assertTrue(probes.isEmpty());
        assertEquals(2, this.serialized.get(), "the time is charged whether or not a column came out");
    }

    @Test
    void timeIsChargedWhenTheSerializerThrows() {
        // Only VM errors get this far (serializeProbeContained holds the rest), and the
        // tick is lost with them; the booking must still be honest for the thread.
        RequestProcessingService.LoadedChunkSerializer dying = (chunk, cx, cz, packed) -> {
            this.clock.addAndGet(5);
            throw new OutOfMemoryError("test");
        };

        assertThrows(OutOfMemoryError.class, () -> pass(wanted(5), (cx, cz) -> LOADED, dying));

        assertFalse(this.budget.hasRemaining());
    }

    @Test
    void theSerializationCeilingStillApplies() {
        var roomy = new ProbeBudget(this.clock::get, 50_000, 3_000);

        var pass = RequestProcessingService.probeLoaded(wanted(10), 4, roomy,
                SKIP_NOTHING, (cx, cz) -> LOADED, columnsThatCost(1));

        assertEquals(4, pass.probes().size(), "the tick's remaining serialization count still ends a pass");
        assertEquals(0, roomy.cutShortTotal(), "and that is not the time limit acting");
        assertTrue(pass.unserved().isEmpty(),
                "positions a count cap left unexamined are not held: they take the disk-read path, as before");
    }
}
