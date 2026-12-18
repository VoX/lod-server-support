package dev.vox.lss.networking.server;

import dev.vox.lss.common.LogThrottle;
import dev.vox.lss.common.PositionUtil;
import dev.vox.lss.common.processing.IncomingRequest;
import dev.vox.lss.common.processing.LoadedColumnData;
import dev.vox.lss.common.processing.LoadedProbeGuard;
import dev.vox.lss.common.processing.LoadedProbeShare;
import dev.vox.lss.common.processing.ProbeBudget;
import dev.vox.lss.common.processing.RequestRegistration;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A loaded chunk that one player's request just serialized is not serialized again for the next
 * player who wants it. A change to a loaded chunk is announced to every client whose terrain
 * covers it and each asks for the column again within about a second; before this the server
 * thread serialized (and, on a server that hides ores, masked) the chunk once per client.
 */
class SharedProbeServeTest {
    private static final String DIM = "minecraft:overworld";
    private static final long SECOND = 1_000_000_000L;
    private static final net.minecraft.world.level.chunk.LevelChunk LOADED;
    static {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        LOADED = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.LevelChunk.class, org.mockito.Mockito.withSettings().stubOnly());
    }
    private final LogThrottle throttle = new LogThrottle(60_000);
    private final LoadedProbeGuard guard = new LoadedProbeGuard();
    private final LoadedProbeShare share = new LoadedProbeShare(2 * SECOND, 1 << 20);
    private final AtomicInteger serialized = new AtomicInteger();
    private final AtomicLong clock = new AtomicLong();
    private final RequestProcessingService.ProbeColumnSerializer serializer = (level, chunk, cx, cz) -> {
        this.serialized.incrementAndGet();
        return new LoadedColumnData(cx, cz, new byte[]{(byte) this.serialized.get()}, 1);
    };

    private LoadedColumnData serve(RequestRegistration player, int cx, int cz) {
        long packed = PositionUtil.packPosition(cx, cz);
        return RequestProcessingService.serializeSharedProbe(this.share, DIM, packed, this.clock::get,
                () -> this.guard.capture(DIM, packed, player), this.serializer, null, null, cx, cz, this.throttle);
    }

    private boolean current(LoadedColumnData data, RequestRegistration player) throws Exception {
        Method current = LoadedProbeGuard.class.getDeclaredMethod("current", LoadedColumnData.class, String.class, long.class, RequestRegistration.class);
        current.setAccessible(true);
        return (boolean) current.invoke(this.guard, data, DIM, PositionUtil.packPosition(data.cx(), data.cz()), player);
    }

    private void changeDetectedAt(int cx, int cz) throws Exception {
        Method invalidate = LoadedProbeGuard.class.getDeclaredMethod("invalidate", String.class, long[].class);
        invalidate.setAccessible(true);
        invalidate.invoke(this.guard, DIM, new long[]{PositionUtil.packPosition(cx, cz)});
    }

    @Test
    void aSecondPlayersRequestForTheSameLoadedChunkDoesNotSerializeItAgain() throws Exception {
        var first = new RequestRegistration(); var second = new RequestRegistration();
        var a = serve(first, 3, -7);
        this.clock.set(SECOND);
        var b = serve(second, 3, -7);
        assertEquals(1, this.serialized.get());
        assertSame(a.serializedSections(), b.serializedSections());
        assertTrue(current(a, first)); assertTrue(current(b, second), "the second player's column carries their own authority");
        assertFalse(current(b, first));
        assertEquals("Shared serves: reused=1, serialized=1", this.share.diagLineOrNull());
    }

    @Test
    void afterADetectedChangeTheChunkIsSerializedAgain() throws Exception {
        var first = new RequestRegistration(); var second = new RequestRegistration();
        var a = serve(first, 3, -7);
        changeDetectedAt(3, -7);
        var b = serve(second, 3, -7);
        assertEquals(2, this.serialized.get());
        assertNotSame(a.serializedSections(), b.serializedSections());
        assertFalse(current(a, first), "the first copy predates the change"); assertTrue(current(b, second));
        // and what was serialized after the change is shared in its turn
        serve(first, 3, -7);
        assertEquals(2, this.serialized.get());
    }

    @Test
    void afterTwoSecondsTheChunkIsSerializedAgain() {
        serve(new RequestRegistration(), 3, -7);
        this.clock.set(2 * SECOND);
        serve(new RequestRegistration(), 3, -7);
        assertEquals(1, this.serialized.get());
        this.clock.set(2 * SECOND + 1);
        serve(new RequestRegistration(), 3, -7);
        assertEquals(2, this.serialized.get());
    }

    /** The capture comes first, as before a serialization: bytes whose serializer invalidated the
     *  position on its way out are not current for the player who asked and are never handed on. */
    @Test
    void bytesOvertakenDuringTheirOwnSerializationAreNotSharedWithTheNextPlayer() throws Exception {
        var first = new RequestRegistration(); var second = new RequestRegistration();
        long packed = PositionUtil.packPosition(3, -7);
        var overtaken = RequestProcessingService.serializeSharedProbe(this.share, DIM, packed, this.clock::get,
                () -> this.guard.capture(DIM, packed, first), (level, chunk, cx, cz) -> {
                    try { changeDetectedAt(cx, cz); } catch (Exception failure) { throw new AssertionError(failure); }
                    return this.serializer.serialize(level, chunk, cx, cz);
                }, null, null, 3, -7, this.throttle);
        assertNotNull(overtaken); assertFalse(current(overtaken, first));
        var fresh = serve(second, 3, -7);
        assertEquals(2, this.serialized.get(), "the next player's request serializes the chunk as it is now");
        assertTrue(current(fresh, second));
    }

    @Test
    void aSerializerThatThrowsIsContainedAndNothingIsKept() {
        long packed = PositionUtil.packPosition(3, -7);
        assertNull(RequestProcessingService.serializeSharedProbe(this.share, DIM, packed, this.clock::get,
                () -> this.guard.capture(DIM, packed, new RequestRegistration()),
                (level, chunk, cx, cz) -> { throw new java.util.NoSuchElementException("ScopedValue not bound"); },
                null, null, 3, -7, this.throttle));
        assertEquals(0, this.share.size());
        assertNotNull(serve(new RequestRegistration(), 3, -7));
        assertEquals(1, this.serialized.get());
    }

    /** A serializer that answers with another chunk's bytes was contained as "no probe" before; it
     *  still is, for the player who asked and for the next one. */
    @Test
    void bytesOfAnotherPositionAreContainedAndNeverKept() {
        long packed = PositionUtil.packPosition(3, -7);
        for (int i = 0; i < 2; i++) {
            assertNull(RequestProcessingService.serializeSharedProbe(this.share, DIM, packed, this.clock::get,
                    () -> this.guard.capture(DIM, packed, new RequestRegistration()),
                    (level, chunk, cx, cz) -> new LoadedColumnData(cx + 1, cz, new byte[]{2}, 1),
                    null, null, 3, -7, this.throttle));
        }
        assertEquals(0, this.share.size());
    }

    @Test
    void withSharingOffEveryRequestSerializes() throws Exception {
        var off = new LoadedProbeShare(0, 1 << 20);
        long packed = PositionUtil.packPosition(3, -7);
        var player = new RequestRegistration();
        for (int i = 0; i < 3; i++) {
            var data = RequestProcessingService.serializeSharedProbe(off, DIM, packed, this.clock::get,
                    () -> this.guard.capture(DIM, packed, player), this.serializer, null, null, 3, -7, this.throttle);
            assertTrue(current(data, player));
        }
        assertEquals(3, this.serialized.get());
        assertNull(off.diagLineOrNull());
    }

    /** Through the pass itself: the second player's pass over the same loaded chunks produces every
     *  column and costs the thread's allowance next to nothing. */
    @Test
    void theSecondPlayersPassTakesItsColumnsFromTheFirst() {
        var testClock = new AtomicLong();
        var budget = new ProbeBudget(testClock::get, 50_000_000L, 3_000_000L);
        var requests = new IncomingRequest[5];
        for (int i = 0; i < requests.length; i++) requests[i] = new IncomingRequest(i, 0, -1);
        RequestProcessingService.LoadedChunkLookup loaded = (cx, cz) -> LOADED;
        long[] charged = new long[2];
        for (int player = 0; player < 2; player++) {
            var registration = new RequestRegistration();
            long before = testClock.get();
            var pass = RequestProcessingService.probeLoaded(requests, Integer.MAX_VALUE, budget, packed -> false, loaded,
                    (chunk, cx, cz, packed) -> RequestProcessingService.serializeSharedProbe(this.share, DIM, packed, this.clock::get,
                            () -> this.guard.capture(DIM, packed, registration), (level, c, x, z) -> {
                                testClock.addAndGet(500_000L);          // half a millisecond a column
                                return this.serializer.serialize(level, c, x, z);
                            }, null, chunk, cx, cz, this.throttle));
            assertEquals(5, pass.probes().size());
            charged[player] = testClock.get() - before;
        }
        assertEquals(5, this.serialized.get());
        assertEquals(2_500_000L, charged[0]); assertEquals(0L, charged[1]);
    }
}
