package dev.vox.lss.common.wire;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one saved-chunk state besides {@code minecraft:full} that is finished terrain
 * ({@link ChunkStatusNbt}): what Minecraft 26.4's upgrade writes for a chunk that was
 * full, and nothing wider. The values are the ones read out of a force-upgraded world
 * ({@code upgraded-chunks/README.md} in the fabric test resources); the serializer
 * suites ({@code UpgradedChunkTest}) hold the rule to those real chunks.
 */
class ChunkStatusNbtTest {

    private static final List<String> BIOMES_ONLY = List.of("minecraft:biomes");

    @Test
    void whatTheUpgradeWritesForAFullChunkIsFinished() {
        assertTrue(ChunkStatusNbt.finishedAwaitingBiomes(
                "minecraft:noise_biomes", "minecraft:full", false, BIOMES_ONLY));
    }

    @Test
    void aChunkThatWasNotFullIsNotFinished() {
        // Seen in the same world: chunks that were at terrain and at initialize_light.
        for (String target : new String[] {"minecraft:terrain", "minecraft:initialize_light",
                "minecraft:light", "minecraft:spawn", "minecraft:features", "minecraft:empty", "full", ""}) {
            assertFalse(ChunkStatusNbt.finishedAwaitingBiomes(
                    "minecraft:noise_biomes", target, false, BIOMES_ONLY), target);
        }
        // A chunk that was at biomes has no retrogen entry at all.
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", null, false, null));
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", null, false, BIOMES_ONLY));
    }

    @Test
    void onlyTheStatusTheUpgradeLeavesIsAsked() {
        // A retrogen entry that targets full does not make any other status finished:
        // a chunk from before 1.18 waits at minecraft:empty with the same target, and
        // its blocks below Y=0 do not exist yet.
        for (String status : new String[] {"minecraft:empty", "minecraft:structure_starts",
                "minecraft:biomes", "minecraft:terrain", "minecraft:features", "minecraft:light",
                "noise_biomes", "", null}) {
            assertFalse(ChunkStatusNbt.finishedAwaitingBiomes(
                    status, "minecraft:full", false, BIOMES_ONLY), String.valueOf(status));
        }
    }

    @Test
    void aChunkThatStillNeedsBlocksBelowZeroIsNotFinished() {
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes(
                "minecraft:noise_biomes", "minecraft:full", true, BIOMES_ONLY));
    }

    @Test
    void anyStepToRerunBesidesBiomesMeansBlocksAreStillToCome() {
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", "minecraft:full",
                false, List.of("minecraft:biomes", "minecraft:features")));
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", "minecraft:full",
                false, List.of("minecraft:terrain")));
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", "minecraft:full",
                false, Arrays.asList("minecraft:biomes", null)), "an entry that is no string");
        // Not what the fix writes: no list, an empty list.
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", "minecraft:full", false, null));
        assertFalse(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", "minecraft:full", false, List.of()));
        // The same step named twice is still only that step.
        assertTrue(ChunkStatusNbt.finishedAwaitingBiomes("minecraft:noise_biomes", "minecraft:full",
                false, List.of("minecraft:biomes", "minecraft:biomes")));
    }
}
