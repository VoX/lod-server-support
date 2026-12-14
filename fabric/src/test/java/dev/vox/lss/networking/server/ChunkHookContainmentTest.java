package dev.vox.lss.networking.server;

import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.config.LSSServerConfig;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * The chunk hooks run inside the game's own save and load, and nothing they throw may
 * reach it.
 *
 * <p>The save hook is the one that matters for a world's contents. Vanilla's
 * {@code ChunkMap.save} clears the chunk's unsaved flag and only then calls
 * {@code ChunkSerializer.write} (this line's save method), where the hook is injected; an exception from
 * there is caught, reported as "Failed to save chunk", and the save is given up with
 * the flag already cleared. The chunk's changes are then never written. A hook that
 * throws would turn any fault in LSS into a rolled-back chunk.
 *
 * <p>Each test makes the first call the hook body makes on the service fail, and
 * expects the hook to return normally and the failure to be counted.
 */
class ChunkHookContainmentTest {

    /** The baseline test names a dimension, and {@code Level} only loads once the
     *  registries are up. */
    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static LevelChunk chunk() {
        return mock(LevelChunk.class, withSettings().stubOnly());
    }

    private static RequestProcessingService serviceThatFailsWith(Throwable failure) {
        var service = mock(RequestProcessingService.class, withSettings().stubOnly());
        when(service.settingsConfig()).thenThrow(failure);
        return service;
    }

    private static long count(FaultCounters.Site site) {
        return FaultCounters.global().count(site);
    }

    @Test
    void saveHookSurvivesAnException() {
        long before = count(FaultCounters.Site.SAVE_HOOK);
        var service = serviceThatFailsWith(new IllegalStateException("store closed"));

        assertDoesNotThrow(() -> ServerReceiverGlue.onChunkSaveData(null, chunk(), service));

        assertEquals(before + 1, count(FaultCounters.Site.SAVE_HOOK));
    }

    @Test
    void saveHookSurvivesAnError() {
        // Vanilla catches Exception only, so an Error would take the server down with
        // the chunk's unsaved flag already cleared; Moonrise would log it and skip the save.
        long before = count(FaultCounters.Site.SAVE_HOOK);
        var service = serviceThatFailsWith(new LinkageError("another mod changed this class"));

        assertDoesNotThrow(() -> ServerReceiverGlue.onChunkSaveData(null, chunk(), service));

        assertEquals(before + 1, count(FaultCounters.Site.SAVE_HOOK));
    }

    /** The hook stores the chunk's new hash before it marks the column dirty. If it fails
     *  in between, the edit would count as already seen: no client is told, the store
     *  keeps the old row, and the next save of the same content is "unchanged". So a
     *  failing hook forgets the chunk's baseline, and the next save marks it. */
    @Test
    void aSaveHookThatFailsAfterStoringTheHashForgetsIt() {
        long before = count(FaultCounters.Site.SAVE_HOOK);
        var detector = new DirtyContentFilter((level, chunk, cx, cz) -> new byte[]{1, 2, 3});
        var level = mock(ServerLevel.class, withSettings().stubOnly());
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        var chunk = chunk();
        when(chunk.getPos()).thenReturn(new ChunkPos(4, 9));
        var service = mock(RequestProcessingService.class, withSettings().stubOnly());
        when(service.settingsConfig()).thenReturn(new LSSServerConfig());
        when(service.hasEverRegisteredPlayer()).thenReturn(true);
        when(service.getDirtyContentFilter()).thenReturn(detector);
        when(service.getDirtyTracker()).thenThrow(new IllegalStateException("tracker gone"));

        assertDoesNotThrow(() -> ServerReceiverGlue.onChunkSaveData(level, chunk, service));

        assertEquals(before + 1, count(FaultCounters.Site.SAVE_HOOK), "premise: the hook failed past the hash");
        assertEquals(0, detector.entryCount(), "the hash it stored is forgotten, so the next save marks");
    }

    /** A hash that dies with an Error is not one of the failures the change detector
     *  turns into "changed" itself (it catches exceptions). Dropping the baseline and
     *  waiting for the chunk's next save is not enough then: a chunk that is saved
     *  because it unloads has no next save, and its next load takes the edited content
     *  as the baseline. So the hook marks the column and drops its store row at once,
     *  as it does for any save it could not judge. */
    @Test
    void aHashThatDiesWithAnErrorStillMarksTheChunkAndDropsItsStoreRow() {
        long before = count(FaultCounters.Site.SAVE_HOOK);
        var detector = new DirtyContentFilter((level, chunk, cx, cz) -> {
            throw new LinkageError("the anti-xray binding found another class");
        });
        var tracker = new dev.vox.lss.common.tracking.DirtyColumnTracker();
        var store = mock(dev.vox.lss.common.store.LodStoreService.class);
        var level = mock(ServerLevel.class, withSettings().stubOnly());
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        var chunk = chunk();
        when(chunk.getPos()).thenReturn(new ChunkPos(4, 9));
        var service = mock(RequestProcessingService.class, withSettings().stubOnly());
        when(service.settingsConfig()).thenReturn(new LSSServerConfig());
        when(service.hasEverRegisteredPlayer()).thenReturn(true);
        when(service.getDirtyContentFilter()).thenReturn(detector);
        when(service.getDirtyTracker()).thenReturn(tracker);
        when(service.getLodStore()).thenReturn(store);

        assertDoesNotThrow(() -> ServerReceiverGlue.onChunkSaveData(level, chunk, service));

        long packed = dev.vox.lss.common.PositionUtil.packPosition(4, 9);
        assertEquals(before + 1, count(FaultCounters.Site.SAVE_HOOK), "the failure is counted");
        assertTrue(tracker.isPending("minecraft:overworld", packed), "the column is marked: its clients are told");
        org.mockito.Mockito.verify(store).delete("minecraft:overworld", packed);
    }

    @Test
    void loadHookSurvivesAFailure() {
        long before = count(FaultCounters.Site.LOAD_HOOK);
        var service = serviceThatFailsWith(new IllegalStateException("store closed"));

        assertDoesNotThrow(() -> ServerReceiverGlue.onChunkLoaded(null, chunk(), service, false));

        assertEquals(before + 1, count(FaultCounters.Site.LOAD_HOOK));
    }

    @Test
    void generatedHookSurvivesAFailure() {
        // A stub chunk has no position, so the body fails on its first read of it.
        long before = count(FaultCounters.Site.LOAD_HOOK);

        assertDoesNotThrow(() -> ServerReceiverGlue.onChunkGenerated(null, chunk(), null));

        assertEquals(before + 1, count(FaultCounters.Site.LOAD_HOOK));
    }
}
