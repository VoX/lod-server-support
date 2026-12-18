package dev.vox.lss.test;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.config.LSSServerConfig;
import dev.vox.lss.networking.server.LSSServerNetworking;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;

public class LSSGameTests {

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void serviceStartsOnDedicatedServer(GameTestHelper helper) {
        helper.assertTrue(
                LSSServerNetworking.getRequestService() != null,
                "RequestProcessingService should be active"
        );
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void noPlayersInitially(GameTestHelper helper) {
        var service = LSSServerNetworking.getRequestService();
        helper.assertTrue(service != null, "RequestProcessingService should be active");
        helper.assertTrue(
                service.getPlayers().isEmpty(),
                "No players should be registered initially"
        );
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void lsslodCommandRegistered(GameTestHelper helper) {
        // LINE FLAVOR (26.4): Commands hands out no dispatcher; the ParseBox parses, and
        // unpack() is the game's own "valid and complete" check.
        var result = helper.getLevel().getServer().getCommands().parseBox().parse(
                "lsslod diag",
                net.minecraft.commands.ParseContext.of(helper.getLevel().getServer().createCommandSourceStack())
        );
        boolean parsed = !result.isEmpty();
        try {
            result.unpack();
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            parsed = false;
        }
        helper.assertTrue(
                parsed,
                "lsslod diag command should parse without errors"
        );
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void diskReaderAlwaysCreated(GameTestHelper helper) {
        var service = LSSServerNetworking.getRequestService();
        helper.assertTrue(service != null, "Service should be active");
        helper.assertTrue(service.getDiskReader() != null,
                "DiskReader should always be created");
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void generationServiceCreatedWhenEnabled(GameTestHelper helper) {
        var service = LSSServerNetworking.getRequestService();
        helper.assertTrue(service != null, "Service should be active");
        helper.assertTrue(service.getGenerationService() != null,
                "GenerationService should be created when enableChunkGeneration=true");
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void bandwidthUsageZeroInitially(GameTestHelper helper) {
        var service = LSSServerNetworking.getRequestService();
        helper.assertTrue(service != null, "Service should be active");
        helper.assertTrue(service.getBandwidthLimiter().getTotalBytesSent() == 0,
                "Bandwidth usage should be zero with no players");
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void dirtyTrackerDrainClearsState(GameTestHelper helper) {
        var service = LSSServerNetworking.getRequestService();
        helper.assertTrue(service != null, "Service should be active");
        var tracker = service.getDirtyTracker();
        // First drain may return data (chunks marked dirty during startup) — that's fine
        tracker.drainDirty(LSSConstants.DIM_STR_OVERWORLD);
        // Second drain should be empty since drainDirty clears the set
        long[] second = tracker.drainDirty(LSSConstants.DIM_STR_OVERWORLD);
        helper.assertTrue(second == null || second.length == 0,
                "Dirty tracker should be empty after drain");
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void diagnosticsContainAllFields(GameTestHelper helper) {
        var service = LSSServerNetworking.getRequestService();
        helper.assertTrue(service != null, "Service should be active");
        String diag = service.getTickDiagnostics();
        helper.assertTrue(diag.contains("sent="), "Should contain sent=");
        helper.assertTrue(diag.contains("disk="), "Should contain disk=");
        helper.assertTrue(diag.contains("utd="), "Should contain utd=");
        helper.assertTrue(diag.contains("gen="), "Should contain gen=");
        helper.succeed();
    }

    /**
     * WP-024: the VoxelColumn wire format writes each sectionY as a single signed byte
     * ({@code buf.writeByte(sectionY)} in both serializers). Every registered dimension
     * type's section range must fit [-128, 127] — a future world-height bump past that
     * range would alias section coordinates silently on the wire; this fails loudly first.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void registeredDimensionTypeSectionRangesFitTheWireByte(GameTestHelper helper) {
        var registry = helper.getLevel().getServer().registryAccess()
                .lookupOrThrow(Registries.DIMENSION_TYPE);
        int checked = 0;
        for (var entry : registry.entrySet()) {
            var type = entry.getValue();
            int minSection = SectionPos.blockToSectionCoord(type.minY());
            int maxSection = SectionPos.blockToSectionCoord(type.minY() + type.height() - 1);
            helper.assertTrue(minSection >= Byte.MIN_VALUE && maxSection <= Byte.MAX_VALUE,
                    entry.getKey().identifier() + " section range [" + minSection + ".."
                            + maxSection + "] no longer fits the single-byte sectionY wire "
                            + "field — the protocol needs a wider encoding before this "
                            + "dimension can ship");
            checked++;
        }
        helper.assertTrue(checked >= 3,
                "premise: vanilla's three dimension types must be registered, saw " + checked);
        helper.succeed();
    }

    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void allConfigFieldsInValidRange(GameTestHelper helper) {
        var c = LSSServerConfig.CONFIG;
        // The bandwidth pair reads through the resolved accessors (2026-08-08 rename):
        // the raw fields are a file-format concern and sit at the -1 sentinel post-validate.
        helper.assertTrue(c.bytesPerSecondPerPlayer() >= LSSConstants.MIN_BYTES_PER_SECOND && c.bytesPerSecondPerPlayer() <= LSSConstants.MAX_BYTES_PER_SECOND_PER_PLAYER, "bytesPerSecondPerPlayer");
        helper.assertTrue(c.sendQueueLimitPerPlayer() >= LSSConstants.MIN_SEND_QUEUE_SIZE && c.sendQueueLimitPerPlayer() <= LSSConstants.MAX_SEND_QUEUE_SIZE, "sendQueueLimitPerPlayer");
        helper.assertTrue(c.bytesPerSecondGlobal() >= LSSConstants.MIN_BYTES_PER_SECOND && c.bytesPerSecondGlobal() <= LSSConstants.MAX_BYTES_PER_SECOND_GLOBAL_LIMIT, "bytesPerSecondGlobal");
        helper.assertTrue(c.generationConcurrencyLimitGlobal() >= LSSConstants.MIN_CONCURRENT_GENERATIONS && c.generationConcurrencyLimitGlobal() <= LSSConstants.MAX_CONCURRENT_GENERATIONS, "generationConcurrencyLimitGlobal");
        helper.assertTrue(c.generationTimeoutTicks() >= (20 * LSSConstants.MIN_GENERATION_TIMEOUT) && c.generationTimeoutTicks() <= (20 * LSSConstants.MAX_GENERATION_TIMEOUT), "generationTimeoutSeconds");
        // 0 = dirty pushes disabled (v0.11.0) — a first-class value beside the sending band.
        helper.assertTrue(c.dirtyBroadcastIntervalTicks() == 0 || (c.dirtyBroadcastIntervalTicks() >= (20 * LSSConstants.MIN_DIRTY_BROADCAST_INTERVAL) && c.dirtyBroadcastIntervalTicks() <= (20 * LSSConstants.MAX_DIRTY_BROADCAST_INTERVAL)), "dirtyBroadcastIntervalSeconds");
        // The real clamp semantic (R-2 / config review 9.1): per-player is bounded by the
        // configured GLOBAL cap, not a protocol constant (MAX_CONCURRENCY_LIMIT is deleted).
        helper.assertTrue(c.generationConcurrencyLimitPerPlayer() >= LSSConstants.MIN_CONCURRENCY_LIMIT && c.generationConcurrencyLimitPerPlayer() <= c.generationConcurrencyLimitGlobal(), "generationConcurrencyLimitPerPlayer");
        helper.succeed();
    }
}
