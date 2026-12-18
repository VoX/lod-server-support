package dev.vox.lss.common.processing;

import dev.vox.lss.common.PositionUtil;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** What one player's request serialized stands in for the next player's, while it is current. */
class LoadedProbeShareTest {
    private static final String DIM = "minecraft:overworld";
    private static final long SECOND = 1_000_000_000L;
    private static final long P = PositionUtil.packPosition(3, 4);

    private static LoadedColumnData column(int bytes) { return new LoadedColumnData(3, 4, new byte[bytes], bytes); }

    @Test void theNextPlayerGetsTheSameBytesBoundToTheirOwnCapture() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        var first = new RequestRegistration(); var second = new RequestRegistration();
        var taken = guard.capture(DIM, P, first);
        var serialized = column(100);
        share.offer(DIM, P, taken, serialized, 10);

        var mine = guard.capture(DIM, P, second);
        var reused = share.reuse(DIM, P, mine, 10 + SECOND);
        assertNotNull(reused);
        assertSame(serialized.serializedSections(), reused.serializedSections(), "the bytes are shared, not copied");
        assertTrue(guard.current(reused, DIM, P, second), "the reuse carries the asking player's own authority");
        assertFalse(guard.current(reused, DIM, P, first));
        assertNull(serialized.probeCapture(), "what is kept stays unbound");
        assertEquals(1, share.reusedTotal()); assertEquals(1, share.serializedTotal());
        assertEquals("Shared serves: reused=1, serialized=1", share.diagLineOrNull());
    }

    @Test void theLineCountsChunksWithUnsavedChangesOnlyWhereThePlatformReportsThem() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        share.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(100), 0);
        share.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 1);
        assertEquals("Shared serves: reused=1, serialized=1", share.diagLineOrNull());
        share.noteUnsaved(false); share.noteUnsaved(true); share.noteUnsaved(true);
        assertEquals("Shared serves: reused=1, serialized=1, unsaved=2", share.diagLineOrNull());
    }

    @Test void anInvalidationOfThePositionEndsTheEntryAtOnce() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        share.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(100), 0);
        guard.invalidate(DIM, new long[]{P});     // a change to the chunk was detected
        assertNull(share.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 1));
        assertEquals(0, share.size(), "and it is dropped, not kept for a later epoch");
        assertEquals(0, share.heldBytes()); assertNull(share.diagLineOrNull());
    }

    /** The serializer itself may invalidate the position before it returns (the guard's own test
     *  has the case): what it returned was captured before that and is never shared. */
    @Test void bytesWhoseCaptureWasOvertakenDuringSerializationAreNeverShared() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        var before = guard.capture(DIM, P, new RequestRegistration());
        guard.invalidate(DIM, new long[]{P});
        share.offer(DIM, P, before, column(100), 0);
        assertNull(share.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 1));
    }

    @Test void anEntryStandsInForTwoSecondsAndNoLonger() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare();
        assertTrue(share.enabled());
        share.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(100), 1_000);
        assertNotNull(share.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 1_000 + LoadedProbeShare.DEFAULT_TTL_NANOS));
        assertNull(share.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 1_001 + LoadedProbeShare.DEFAULT_TTL_NANOS));
        assertEquals(0, share.size());
        assertEquals(2 * SECOND, LoadedProbeShare.DEFAULT_TTL_NANOS);
    }

    @Test void anotherPositionDimensionOrGuardIsNeverAnswered() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        share.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(100), 0);
        long other = PositionUtil.packPosition(4, 4);
        assertNull(share.reuse(DIM, other, guard.capture(DIM, other, new RequestRegistration()), 1));
        assertNull(share.reuse("minecraft:the_nether", P, guard.capture("minecraft:the_nether", P, new RequestRegistration()), 1));
        assertNull(share.reuse(DIM, P, new LoadedProbeGuard().capture(DIM, P, new RequestRegistration()), 1),
                "a capture of another processor's guard proves nothing about this one's epochs");
    }

    @Test void theBytesHeldAreBoundedAndTheOldestGoFirst() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(60 * SECOND, 1000);
        long a = PositionUtil.packPosition(0, 0), b = PositionUtil.packPosition(1, 0), c = PositionUtil.packPosition(2, 0);
        share.offer(DIM, a, guard.capture(DIM, a, new RequestRegistration()), new LoadedColumnData(0, 0, new byte[300], 300), 1);
        share.offer(DIM, b, guard.capture(DIM, b, new RequestRegistration()), new LoadedColumnData(1, 0, new byte[300], 300), 2);
        assertEquals(2, share.size());
        share.offer(DIM, c, guard.capture(DIM, c, new RequestRegistration()), new LoadedColumnData(2, 0, new byte[300], 300), 3);
        assertEquals(2, share.size()); assertTrue(share.heldBytes() <= 1000);
        assertNull(share.reuse(DIM, a, guard.capture(DIM, a, new RequestRegistration()), 4), "the oldest made room");
        assertNotNull(share.reuse(DIM, c, guard.capture(DIM, c, new RequestRegistration()), 4));
        // One column larger than the whole allowance is not kept, and evicts nothing.
        long d = PositionUtil.packPosition(3, 0);
        share.offer(DIM, d, guard.capture(DIM, d, new RequestRegistration()), new LoadedColumnData(3, 0, new byte[2000], 2000), 5);
        assertEquals(2, share.size());
    }

    @Test void expiryDropsWhatIsTooOldAndASecondOfferReplacesTheFirst() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        share.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(100), 0);
        share.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(200), SECOND);
        assertEquals(1, share.size()); assertEquals(200 + 128, share.heldBytes());
        share.expire(3 * SECOND); assertEquals(1, share.size());
        share.expire(3 * SECOND + 1); assertEquals(0, share.size()); assertEquals(0, share.heldBytes());
    }

    @Test void aFailedOrAlreadyBoundSerializationIsNotKept() {
        var guard = new LoadedProbeGuard(); var share = new LoadedProbeShare(2 * SECOND, 1 << 20);
        var capture = guard.capture(DIM, P, new RequestRegistration());
        share.offer(DIM, P, capture, null, 0);
        share.offer(DIM, P, capture, capture.bind(column(10)), 0);
        share.offer(DIM, P, capture, new LoadedColumnData(9, 9, new byte[10], 10), 0); // bytes of another position
        assertEquals(0, share.size()); assertEquals(0, share.serializedTotal());
        // An all-air column (no bytes) is shared like any other.
        share.offer(DIM, P, capture, new LoadedColumnData(3, 4, null, 0), 0);
        assertNotNull(share.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 1));
    }

    @Test void zeroTurnsSharingOffAndTheFlagsAreReadLeniently() {
        var guard = new LoadedProbeGuard();
        for (var off : new LoadedProbeShare[]{new LoadedProbeShare(0, 1 << 20), new LoadedProbeShare(2 * SECOND, 0)}) {
            assertFalse(off.enabled());
            off.offer(DIM, P, guard.capture(DIM, P, new RequestRegistration()), column(100), 0);
            assertEquals(0, off.size());
            assertNull(off.reuse(DIM, P, guard.capture(DIM, P, new RequestRegistration()), 0));
        }
        assertEquals(2000, LoadedProbeShare.millisFlag(null)); assertEquals(2000, LoadedProbeShare.millisFlag("soon"));
        assertEquals(0, LoadedProbeShare.millisFlag("0")); assertEquals(0, LoadedProbeShare.millisFlag("-5"));
        assertEquals(60_000, LoadedProbeShare.millisFlag("999999")); assertEquals(500, LoadedProbeShare.millisFlag(" 500 "));
        assertEquals(16, LoadedProbeShare.mibFlag(null)); assertEquals(0, LoadedProbeShare.mibFlag("0"));
        assertEquals(1024, LoadedProbeShare.mibFlag("5000")); assertEquals(16, LoadedProbeShare.mibFlag("x"));
    }
}
