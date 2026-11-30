package dev.vox.lss.networking.server;

import dev.vox.lss.common.FaultCounters;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * The chunk hooks run inside the game's own save and load, and nothing they throw may
 * reach it.
 *
 * <p>The save hook is the one that matters for a world's contents. Vanilla's
 * {@code ChunkMap.save} clears the chunk's unsaved flag and only then calls
 * {@code SerializableChunkData.copyOf}, where the hook is injected; an exception from
 * there is caught, reported as "Failed to save chunk", and the save is given up with
 * the flag already cleared. The chunk's changes are then never written. A hook that
 * throws would turn any fault in LSS into a rolled-back chunk.
 *
 * <p>Each test makes the first call the hook body makes on the service fail, and
 * expects the hook to return normally and the failure to be counted.
 */
class ChunkHookContainmentTest {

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
