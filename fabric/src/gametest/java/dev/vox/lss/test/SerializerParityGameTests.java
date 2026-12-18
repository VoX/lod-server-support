package dev.vox.lss.test;

import dev.vox.lss.common.processing.RequestRegistration;

import static dev.vox.lss.test.TestPositions.chunkAt;
import static dev.vox.lss.test.TestPositions.holdChunk;
import static dev.vox.lss.test.TestPositions.releaseChunk;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.PositionUtil;
import dev.vox.lss.common.SharedBandwidthLimiter;
import dev.vox.lss.common.processing.ChunkReadResult;
import dev.vox.lss.common.processing.LoadedColumnData;
import dev.vox.lss.common.processing.TickDiagnostics;
import dev.vox.lss.common.processing.TickSnapshot;
import dev.vox.lss.config.LSSServerConfig;
import dev.vox.lss.networking.server.ChunkDiskReader;
import dev.vox.lss.networking.server.DirtyContentFilter;
import dev.vox.lss.networking.server.FabricOffThreadProcessor;
import dev.vox.lss.networking.server.RequestProcessingService;
import dev.vox.lss.networking.server.SectionSerializer;
import dev.vox.lss.networking.server.XrayMaskManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Content-level serializer truth on a real dedicated server:
 *
 * <ul>
 *   <li><b>Disk/live parity</b> — the wire bytes {@code NbtSectionSerializer} produces from a
 *       chunk's region NBT must byte-equal what {@code SectionSerializer} produces from the same
 *       chunk loaded back into memory. Divergence silently breaks the up-to-date economy (every
 *       disk-served column re-sends after its next save) and blocks seeding the
 *       {@code DirtyContentFilter} from disk serves.</li>
 *   <li><b>Dirty-content gating</b> — {@code DirtyContentFilter.contentChanged} on real chunks:
 *       first observation marks, identical re-saves stay quiet (the filter's entire reason to
 *       exist), edits re-mark, and the End-void ALL_AIR sentinel is stable and consistent with
 *       {@code seed}.</li>
 *   <li><b>All-air End disk read</b> — a FULL all-air End chunk on disk resolves as found
 *       (all-air, real timestamp), not "not found"; the pre-761b3fb regression triaged it as
 *       missing and caused endless re-generation storms in the End void.</li>
 * </ul>
 */
public class SerializerParityGameTests {
    private static final java.util.Map<UUID, RequestRegistration> TEST_REGISTRATIONS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static RequestRegistration registration(UUID uuid) {
        return TEST_REGISTRATIONS.computeIfAbsent(uuid, ignored -> new RequestRegistration());
    }


    /** Distinct far-away chunk offsets per test so concurrently running batch tests never share state. */
    private static final int PARITY_CHUNK_OFFSET = 64;
    private static final int DIRTY_FILTER_CHUNK_OFFSET = 96;
    private static final int READ_AFTER_SAVE_CHUNK_OFFSET = 104;
    private static final int DISK_SEED_CHUNK_OFFSET = 112;
    private static final int ALL_AIR_TRANSITION_CHUNK_OFFSET = 128;
    private static final int BACKGROUND_READ_CHUNK_OFFSET = 144;
    private static final int NATIVE_BODY_CHUNK_OFFSET = 304;

    /** Deprecated upstream without a replacement; it is the only factory that places a real
     *  ServerPlayer (player list entry + embedded-channel connection) inside a gametest. */
    @SuppressWarnings("removal")
    private static net.minecraft.server.level.ServerPlayer placeMockServerPlayer(GameTestHelper helper) {
        return helper.makeMockServerPlayerInLevel();
    }
    // End void: between the main island (~chunk 22) and the outer islands (chunk 64+) the island
    // density function contributes nothing (max |chunk/2 + 12|^2 sum < 4096), so chunks there are
    // guaranteed all-air in every vanilla seed. The disk-read test may use a fixed position
    // because it never modifies blocks (the gametest world PERSISTS across runs — block-writing
    // tests must derive per-run positions instead, see the sentinel test).
    private static final int END_VOID_DISK_CX = 44;
    private static final int END_VOID_DISK_CZ = 8;

    /** LINE FLAVOR (26.3): the gametest server now builds EVERY dimension flat
     *  ({@code WorldPresets.FLAT_ALL_DIMENSIONS}, bytecode-verified 2026-10-12), so the End has
     *  a bedrock floor and no void columns. The all-air tests use this extra dimension instead,
     *  added by the gametest datapack's override of that preset
     *  ({@code data/minecraft/worldgen/world_preset/flat_all_dimensions.json} — vanilla's three
     *  dimensions verbatim plus this one: the End dimension type, so no skylight, over an
     *  air-only flat generator with features off, so no spawn platform). The gametest server
     *  bakes its dimensions from that preset alone — a {@code data/<ns>/dimension} file is
     *  never merged there. */
    static final net.minecraft.resources.ResourceKey<Level> VOID_LEVEL = net.minecraft.resources.ResourceKey.create(
            net.minecraft.core.registries.Registries.DIMENSION,
            net.minecraft.resources.Identifier.fromNamespaceAndPath("lss", "void"));
    static final String VOID_DIM = "lss:void";

    /**
     * R2-5's production range gate feeds {@code level.getMinSectionY()}/{@code getMaxSectionY()}
     * into the NBT serializers as an INCLUSIVE [min, max]. Nothing else would red if a future MC
     * version flipped the max accessor to exclusive (the 1.20-era {@code getMaxSection()} WAS
     * exclusive — a live hazard given this project's backport habit): the gate would silently
     * drop every chunk's top section on the disk path only. Pin the inclusivity against the
     * live section array — {@code getSectionsCount()} is what the live serializer iterates,
     * with sectionY = minSectionY + index.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty")
    public void worldSectionRangeAccessorsAreInclusive(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        int min = level.getMinSectionY();
        int max = level.getMaxSectionY();
        int count = level.getSectionsCount();
        helper.assertTrue(max - min + 1 == count,
                "getMaxSectionY must stay INCLUSIVE: min=" + min + " max=" + max
                        + " sectionsCount=" + count
                        + " — if this reds, the R2-5 disk range gate is dropping top sections");
        helper.succeed();
    }

    /**
     * A column served from disk must be byte-identical to the same column served live after the
     * chunk loads back from that disk state. The chunk is generated, given a torch that is placed
     * and removed (leaving the light engine's allocated-but-all-zero BlockLight array in the
     * non-air section — the classic source of disk/live light asymmetry), then unloaded so the
     * save normalizes it; the comparison runs against the reloaded chunk because vanilla's save
     * path re-palettizes containers (first-appearance order), so a never-reloaded chunk differs
     * from its own save for reasons outside LSS's serializers.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 1200)
    public void diskReadBytesMatchLiveBytesForDiskLoadedColumn(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + PARITY_CHUNK_OFFSET;
        int cz = origin.z() + 7;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        // Superflat surface: bedrock -64, dirt -63/-62, grass -61; first air block is -60.
        var torchPos = new BlockPos(cx * 16 + 8, -60, cz * 16 + 8);

        // Hold the chunk loaded for the torch dance (plain getChunk tickets expire after 1 tick).
        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        level.setBlock(torchPos, Blocks.TORCH.defaultBlockState(), 3);
        helper.runAfterDelay(4, () -> level.setBlock(torchPos, Blocks.AIR.defaultBlockState(), 3));
        helper.runAfterDelay(8, () -> releaseChunk(chunkSource, chunkPos));

        var reader = new ChunkDiskReader(1, false);
        var readerId = UUID.randomUUID();
        reader.registerPlayer(readerId, registration(readerId));
        var step = new AtomicInteger();
        var diskBytes = new AtomicReference<byte[]>();

        // succeedWhen re-runs every tick until no assertion throws; assertTrue(false, ...) is the
        // "not yet, retry next tick" idiom and its message names the stuck phase on timeout.
        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 10, "waiting for the torch dance to finish");
            switch (step.get()) {
                case 0 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null,
                            "waiting for the chunk to unload");
                    // The unload save may still sit in the unload queue; saveAllChunks drains it
                    // and flushes storage so the region state is final before the read.
                    level.save(null, true, false);
                    reader.submitReadDirect(readerId, registration(readerId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                    step.set(1);
                    helper.assertTrue(false, "disk read submitted, awaiting result");
                }
                case 1 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the disk read result");
                    reader.shutdown();
                    helper.assertTrue(!result.notFound(), "generated chunk must exist on disk after unload");
                    helper.assertTrue(!result.saturated(), "single read on a fresh reader must not saturate");
                    helper.assertTrue(result.sectionBytes() != null,
                            "superflat chunk must have non-air content on disk");
                    diskBytes.set(result.sectionBytes());
                    step.set(2);
                    helper.assertTrue(false, "disk bytes captured, reloading chunk");
                }
                // Re-evaluated until equal or timeout, so one tick of post-load light settling
                // only delays success instead of failing the test.
                case 2 -> {
                    var chunk = level.getChunk(cx, cz);
                    var live = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
                    helper.assertTrue(live != null, "reloaded superflat chunk must serialize live content");
                    helper.assertTrue(Arrays.equals(diskBytes.get(), live),
                            describeMismatch(diskBytes.get(), live));
                }
                default -> helper.fail("unexpected parity test step " + step.get());
            }
        });
    }

    private static final int XRAY_PARITY_CHUNK_OFFSET = 160;

    /**
     * Masked disk/live parity (docs/planning/antixray-compat-design.md §3): with
     * {@code xrayObfuscation: "on"}, an ore-bearing chunk must serialize byte-identically
     * from disk (NbtSectionSerializer + mask) and from memory (SectionSerializer +
     * mask) — the same parity contract the unmasked test above pins, now through the
     * full masking wiring (manager activation, submit-time entry capture, choke-point
     * hooks). Also pins engagement: masked bytes must differ from unmasked bytes of the
     * same chunk, and the manager's section counter must move.
     *
     * <p>Static-manager discipline: OTHER gametests construct RequestProcessingServices
     * concurrently, and every service ctor re-publishes the manager with the real (auto,
     * inactive) config — so the masked manager cannot be assumed to survive across ticks.
     * Everything runs on the single server thread, so each case re-activates the masked
     * manager at its top and does all mask-dependent work synchronously in that same tick
     * (the disk submit captures its entry at submit time). The stomping is also why a
     * failed run cannot leave masking stuck on. The live-side counter is asserted
     * same-tick; the disk side's masking is proven by byte-equality to the masked live
     * bytes plus the engagement check.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 1200)
    public void xrayMaskedDiskReadBytesMatchMaskedLiveBytes(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + XRAY_PARITY_CHUNK_OFFSET;
        int cz = origin.z() + 7;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();

        var maskedValues = new java.util.LinkedHashMap<>(new LSSServerConfig().snapshot().values());
        maskedValues.put("privacy.xray.mode", "on");
        var maskedConfig = new LSSServerConfig(dev.vox.lss.common.config.ServerSettings.fromValues(maskedValues));

        // Ore cluster below the default cutoff (superflat surface sits at -60): diamond +
        // a lit redstone state, so the all-states rule is on the wire too.
        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        for (int i = 0; i < 6; i++) {
            level.setBlock(new BlockPos(cx * 16 + 4 + i, -61, cz * 16 + 5),
                    Blocks.DIAMOND_ORE.defaultBlockState(), 3);
        }
        level.setBlock(new BlockPos(cx * 16 + 4, -62, cz * 16 + 5),
                Blocks.REDSTONE_ORE.defaultBlockState(), 3);
        helper.runAfterDelay(8, () -> releaseChunk(chunkSource, chunkPos));

        var reader = new ChunkDiskReader(1, false);
        var readerId = UUID.randomUUID();
        reader.registerPlayer(readerId, registration(readerId));
        var step = new AtomicInteger();
        var diskBytes = new AtomicReference<byte[]>();
        var maskedLive = new AtomicReference<byte[]>();

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 10, "waiting for the ore placement to settle");
            switch (step.get()) {
                case 0 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null,
                            "waiting for the ore chunk to unload");
                    level.save(null, true, false);
                    // Same tick as the submit: the entry is captured synchronously inside
                    // submitReadDirect, immune to later manager stomps. finally-restored so
                    // a throwing submit cannot leave "on" published across ticks.
                    XrayMaskManager.activate(maskedConfig);
                    try {
                        reader.submitReadDirect(readerId, registration(readerId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                    } finally {
                        XrayMaskManager.activate(LSSServerConfig.CONFIG);
                    }
                    step.set(1);
                    helper.assertTrue(false, "masked disk read submitted, awaiting result");
                }
                case 1 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the masked disk read result");
                    reader.shutdown();
                    helper.assertTrue(!result.notFound(), "ore chunk must exist on disk after unload");
                    helper.assertTrue(result.sectionBytes() != null, "ore chunk must have content on disk");
                    diskBytes.set(result.sectionBytes());
                    step.set(2);
                    helper.assertTrue(false, "masked disk bytes captured, reloading chunk");
                }
                case 2 -> {
                    var chunk = level.getChunk(cx, cz);
                    // Same-tick window: activate → serialize → restore (finally: a throwing
                    // serialize must not leave "on" published across ticks) → assert.
                    var manager = XrayMaskManager.activate(maskedConfig);
                    byte[] live;
                    try {
                        live = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
                    } finally {
                        XrayMaskManager.activate(LSSServerConfig.CONFIG);
                    }
                    long counted = manager.maskedSections();
                    helper.assertTrue(live != null, "reloaded ore chunk must serialize live content");
                    helper.assertTrue(Arrays.equals(diskBytes.get(), live),
                            "masked parity: " + describeMismatch(diskBytes.get(), live));
                    helper.assertTrue(counted > 0,
                            "the live masking hook must count masked sections, saw " + counted);
                    maskedLive.set(live);
                    step.set(3);
                    helper.assertTrue(false, "masked parity verified, checking engagement");
                }
                case 3 -> {
                    var chunk = level.getChunk(cx, cz);
                    var unmasked = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
                    helper.assertTrue(unmasked != null, "unmasked serialize must produce content");
                    helper.assertTrue(!Arrays.equals(maskedLive.get(), unmasked),
                            "masking must actually change the ore chunk's bytes (engagement)");
                }
                default -> helper.fail("unexpected masked parity step " + step.get());
            }
        });
    }

    /**
     * A BACKGROUND-priority read (scheduled on the IOWorker's own executor at priority 1, reading
     * straight from RegionFileStorage) must return byte-identical section bytes to the default
     * FOREGROUND read of the same on-disk chunk. This is the live check on the whole accessor-mixin
     * path: a renamed field fails the mixin apply at server boot, and a reordered
     * {@code IOWorker$Priority} enum — the one silent risk behind the pinned ordinal — lands the
     * read on the wrong priority, which this parity assertion is positioned to catch.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 1200)
    public void backgroundPriorityReadMatchesForegroundReadForDiskLoadedColumn(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + BACKGROUND_READ_CHUNK_OFFSET;
        int cz = origin.z() + 5;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();

        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        helper.runAfterDelay(4, () -> releaseChunk(chunkSource, chunkPos));

        var foreground = new ChunkDiskReader(1, false);
        var background = new ChunkDiskReader(1, true);
        var fgId = UUID.randomUUID();
        var bgId = UUID.randomUUID();
        foreground.registerPlayer(fgId, registration(fgId));
        background.registerPlayer(bgId, registration(bgId));
        var step = new AtomicInteger();
        // Each result is polled exactly once and cached: succeedWhen re-runs this block on every
        // retry tick, and a reader's queue is gone once it is shut down, so re-polling would turn
        // a genuine byte-mismatch failure into an NPE on the following tick.
        var fgResult = new AtomicReference<ChunkReadResult>();
        var bgResult = new AtomicReference<ChunkReadResult>();
        var nativeSavedRead = new AtomicReference<java.util.concurrent.CompletableFuture<
                java.util.Optional<net.minecraft.nbt.CompoundTag>>>();
        var nativeReadyDeadline = new java.util.concurrent.atomic.AtomicLong();
        var nativeReadyStatus = new AtomicReference<String>("not yet read");

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 6, "waiting for the ticket release");
            switch (step.get()) {
                case 0 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null,
                            "waiting for the chunk to unload");
                    level.save(null, true, false);
                    // C2ME can remove a loaded holder before its asynchronous save is visible.
                    // Establish the saved-FULL premise before either LSS read, without retrying
                    // a failed LSS result. The native readiness phase is bounded in wall time.
                    step.set(10);
                    helper.assertTrue(false, "awaiting native saved-FULL readiness");
                }
                case 10 -> {
                    // The 10 s budget starts at the FIRST readiness tick and is checked only
                    // after this tick's poll (2026-10-14 fold): set at the save, a game-test
                    // server-thread stall between two ticks spent it before the read was ever
                    // issued ("deadline exceeded ...: not yet read" right after a 101 s freeze),
                    // and a read that completed during a stall must still count.
                    if (nativeReadyDeadline.get() == 0L) {
                        nativeReadyDeadline.set(System.nanoTime()
                                + java.util.concurrent.TimeUnit.SECONDS.toNanos(10));
                    }
                    if (nativeSavedRead.get() == null) {
                        var map = ((dev.vox.lss.mixin.AccessorServerChunkCache) chunkSource).getChunkMap();
                        nativeSavedRead.set(map.read(chunkPos.pos()));
                    }
                    var pending = nativeSavedRead.get();
                    if (pending.isCompletedExceptionally()) {
                        // An I/O error is not an absent save and must not be retried as readiness.
                        try { pending.join(); }
                        catch (java.util.concurrent.CompletionException | java.util.concurrent.CancellationException failure) {
                            helper.fail("native saved-FULL readiness read failed: " + failure);
                        }
                    }
                    if (pending.isDone()) {
                        var tag = pending.join();
                        String status = tag.isPresent() ? tag.get().getStringOr(dev.vox.lss.common.wire.NativeSectionShape.CHUNK_STATUS_KEY, "missing") : "absent";
                        nativeReadyStatus.set(status);
                        if (tag.isPresent() && net.minecraft.world.level.chunk.status.ChunkStatus.byName(status)
                                == net.minecraft.world.level.chunk.status.ChunkStatus.FULL) {
                            foreground.submitReadDirect(fgId, registration(fgId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                            background.submitReadDirect(bgId, registration(bgId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                            step.set(1);
                            helper.assertTrue(false, "foreground + background reads submitted");
                        }
                        nativeSavedRead.set(null);
                    }
                    helper.assertTrue(System.nanoTime() < nativeReadyDeadline.get(),
                            "native saved-FULL readiness deadline exceeded for " + cx + "," + cz
                                    + ": " + nativeReadyStatus.get());
                    // Unthrottled GameTest ticks otherwise exhaust the budget while real I/O
                    // is still pending. This wait applies only to the native save premise.
                    try { Thread.sleep(50); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        helper.fail("native saved-FULL readiness wait interrupted");
                    }
                    helper.assertTrue(false, "waiting for native saved-FULL readiness: " + nativeReadyStatus.get());
                }
                case 1 -> {
                    if (fgResult.get() == null) {
                        fgResult.set(foreground.getPlayerQueue(fgId).poll());
                    }
                    var fg = fgResult.get();
                    if (fg == null) waitWallClock(helper);
                    helper.assertTrue(fg != null, "waiting for the foreground read result");
                    if (fg.timedOut()) {
                        // See the background read below: a read that ran out of time is read again.
                        fgResult.set(null);
                        foreground.submitReadDirect(fgId, registration(fgId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                        helper.assertTrue(false, "the foreground read ran out of time; reading again; reader="
                                + foreground.getDiagnostics());
                    }
                    helper.assertTrue(!fg.notFound() && !fg.saturated() && fg.sectionBytes() != null,
                            "foreground read of the saved superflat chunk must return content: " + fg
                                    + "; reader=" + foreground.getDiagnostics());
                    // Shut down only once this reader's result is validated: shutdown() clears the
                    // player-results map, so an earlier call would strand a retried assertion.
                    foreground.shutdown();
                    step.set(2);
                    helper.assertTrue(false, "foreground bytes captured, awaiting background result");
                }
                case 2 -> {
                    if (bgResult.get() == null) {
                        bgResult.set(background.getPlayerQueue(bgId).poll());
                    }
                    var bg = bgResult.get();
                    if (bg == null) waitWallClock(helper);
                    helper.assertTrue(bg != null, "waiting for the background read result; reader="
                            + background.getDiagnostics());
                    if (bg.timedOut()) {
                        // The reader gave this read up after its own 10 s. On a loaded machine a
                        // background-priority read waits behind every other test's saves, and
                        // that says the disk was slow, nothing about what the read returns
                        // (2026-11-23: the gate's one red, with "Disk read timed out (>10s)" for
                        // exactly this chunk nine seconds earlier). Read again; the test's tick
                        // budget bounds it, and a result that is not a timeout is judged below.
                        bgResult.set(null);
                        background.submitReadDirect(bgId, registration(bgId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                        helper.assertTrue(false, "the background read ran out of time; reading again; reader="
                                + background.getDiagnostics());
                    }
                    helper.assertTrue(!bg.notFound() && !bg.saturated() && bg.sectionBytes() != null,
                            "background-priority read must return content, not not-found/saturated");
                    // B3 liveness receipt (review F2): byte parity alone cannot distinguish
                    // the SPLIT path from a silently-inert dispatcher falling back to the
                    // full-read closure — the identical bytes are the point. The counter
                    // proves the raw fetch actually served this read.
                    if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("c2me")) {
                        // The C2ME runtime profiles replace IOWorker: its vanilla executor
                        // is absent, so the intended protected route is adaptive fallback.
                        // Do not select this arm merely because the raw dispatcher is idle:
                        // vanilla must retain the raw-path liveness receipt below.
                        helper.assertTrue(background.adaptiveThrottleLimitOrDisabled() > 0,
                                "C2ME's replacement IO must engage adaptive read protection: "
                                        + background.getDiagnostics());
                        helper.assertTrue(background.getDiagnostics().contains("read_throttle=ENGAGED")
                                        && !background.getDiagnostics().contains("read_path=bg-split")
                                        && background.rawServesForTest() == 0,
                                "C2ME fallback must report its actual route: " + background.getDiagnostics());
                    } else {
                        helper.assertTrue(background.rawServesForTest() > 0,
                                "the split raw path must have served the background read"
                                        + " (raw_serves=0 means the dispatcher went inert)");
                        helper.assertTrue(background.getDiagnostics().contains("read_path=bg-split"),
                                "the split's diag receipt must be visible");
                    }
                    background.shutdown();
                    helper.assertTrue(Arrays.equals(fgResult.get().sectionBytes(), bg.sectionBytes()),
                            describeMismatch(fgResult.get().sectionBytes(), bg.sectionBytes()));
                }
                default -> helper.fail("unexpected background-read step " + step.get());
            }
        });
    }

    /**
     * {@code DirtyContentFilter.contentChanged} ladder on a real superflat chunk:
     * first observation marks dirty, identical content stays quiet within a tick and across
     * ticks (pins SectionSerializer's call-to-call determinism — the suppress direction that
     * makes the filter worth having), a real block edit re-marks, and the post-edit baseline
     * suppresses again.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 200)
    public void dirtyContentFilterSuppressesIdenticalResavesAndCatchesEdits(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + DIRTY_FILTER_CHUNK_OFFSET;
        int cz = origin.z() + 13;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var dim = LSSConstants.DIM_STR_OVERWORLD;
        var filter = new DirtyContentFilter();
        // Grass surface block of the default superflat preset.
        var editPos = new BlockPos(cx * 16 + 4, -61, cz * 16 + 4);

        // Keep the chunk loaded across the ladder so every step hashes the same live chunk
        // (a getChunk ticket lasts 1 tick; an unload+reload between steps would re-palettize
        // the sections and fake a content change).
        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);

        // Tick 2: generation-time light has settled; take the baseline and pin same-tick quiet.
        helper.runAfterDelay(2, () -> {
            var chunk = level.getChunk(cx, cz);
            helper.assertTrue(filter.contentChanged(level, chunk, dim),
                    "first observation of a column is always a change");
            helper.assertTrue(!filter.contentChanged(level, chunk, dim),
                    "identical re-save in the same tick must stay quiet");
            helper.assertTrue(!filter.contentChanged(level, chunk, dim),
                    "suppression must hold across repeated identical saves");
        });

        // Tick 4: cross-tick quiet on untouched content, then edit the surface.
        helper.runAfterDelay(4, () -> {
            var chunk = level.getChunk(cx, cz);
            helper.assertTrue(!filter.contentChanged(level, chunk, dim),
                    "identical content two ticks later must still stay quiet (cross-tick determinism)");
            level.setBlock(editPos, Blocks.STONE.defaultBlockState(), 3);
        });

        // Tick 6: the edit must mark dirty exactly once, then suppression resumes.
        helper.runAfterDelay(6, () -> {
            var chunk = level.getChunk(cx, cz);
            helper.assertTrue(filter.contentChanged(level, chunk, dim),
                    "a real block edit must re-mark the column dirty");
            helper.assertTrue(!filter.contentChanged(level, chunk, dim),
                    "the save after the edit is absorbed must stay quiet again");
            releaseChunk(chunkSource, chunkPos);
            helper.succeed();
        });
    }

    /**
     * End-void ALL_AIR sentinel: all-air columns serialize to null bytes, which the filter must
     * hash as a stable sentinel — air-to-air saves stay quiet, an all-air serve seed agrees with
     * the next all-air save, and an air-to-built transition still marks dirty.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 200)
    public void dirtyContentFilterAllAirSentinelInEndVoid(GameTestHelper helper) {
        ServerLevel endLevel = helper.getLevel().getServer().getLevel(VOID_LEVEL);
        helper.assertTrue(endLevel != null, "the lss:void gametest dimension must exist on the gametest server");
        var dim = VOID_DIM;

        // This test builds a block, and the gametest world persists across runs — so derive the
        // chunk from the per-run random batch position (cx 28..43, cz -16..-9: inside the void
        // guarantee band, disjoint from the disk-read test's chunk) and scan down-z past any
        // column a previous run already built in.
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int salt = Math.floorMod(origin.x() * 31 + origin.z(), 256);
        int cx = 28 + (salt & 15);
        int baseCz = -16 + ((salt >> 4) & 7);
        int cz = baseCz;
        var chunk = endLevel.getChunk(cx, cz);
        for (int remaining = 8; remaining > 0
                && SectionSerializer.serializeColumn(endLevel, chunk, cx, cz).serializedSections() != null;
                remaining--) {
            cz--;
            chunk = endLevel.getChunk(cx, cz);
        }
        var live = SectionSerializer.serializeColumn(endLevel, chunk, cx, cz);
        helper.assertTrue(SectionSerializer.nativeColumn(endLevel, chunk, cx, cz) == null
                        && SectionSerializer.nativeColumnHash(endLevel, chunk, cx, cz, 77L) == 77L,
                "an all-air column has no native body and hashes to the empty value");
        helper.assertTrue(live.serializedSections() == null,
                "premise: no all-air End void column found near chunk (" + cx + ", " + baseCz + ")"
                        + describeColumn(endLevel, chunk, cx, cz));

        var filter = new DirtyContentFilter();
        helper.assertTrue(filter.contentChanged(endLevel, chunk, dim),
                "first observation of the all-air column is a change");
        helper.assertTrue(!filter.contentChanged(endLevel, chunk, dim),
                "air-to-air save must stay quiet (ALL_AIR sentinel is stable)");

        // A serve of this all-air column seeds its (empty) content; the next save of the same
        // all-air chunk must hash to the same sentinel, or every void column re-marks after
        // every save.
        var seededFilter = new DirtyContentFilter();
        seededFilter.seedServed(endLevel, chunk, dim);
        helper.assertTrue(!seededFilter.contentChanged(endLevel, chunk, dim),
                "all-air save after an all-air serve seed must stay quiet");

        var built = new BlockPos(cx * 16 + 8, 80, cz * 16 + 8);
        endLevel.setBlock(built, Blocks.END_STONE.defaultBlockState(), 3);
        helper.assertTrue(filter.contentChanged(endLevel, chunk, dim),
                "air-to-built transition must mark dirty (the sentinel must not swallow it)");
        // Revert the built block: the gametest world persists across dev-box runs and the
        // batch grid slot (hence the salt) is DETERMINISTIC, so each run used to leave one
        // more END_STONE down the SAME walk path — the 8-column budget above exhausted
        // after ~8 local runs and the premise failed permanently until the world was wiped.
        endLevel.setBlock(built, Blocks.AIR.defaultBlockState(), 3);
        helper.succeed();
    }

    /**
     * The 761b3fb End-void chain at disk-reader level: an all-air FULL End chunk on disk resolves
     * as found (all-air triage, null section bytes, real timestamp for the up-to-date economy),
     * never as "not found" — which would re-trigger generation forever.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 200)
    public void allAirEndChunkDiskReadResolvesFoundNotMissing(GameTestHelper helper) {
        ServerLevel endLevel = helper.getLevel().getServer().getLevel(VOID_LEVEL);
        helper.assertTrue(endLevel != null, "the lss:void gametest dimension must exist on the gametest server");
        int cx = END_VOID_DISK_CX;
        int cz = END_VOID_DISK_CZ;

        var chunk = endLevel.getChunk(cx, cz);
        helper.assertTrue(
                SectionSerializer.serializeColumn(endLevel, chunk, cx, cz).serializedSections() == null,
                "premise: the End void chunk serializes as all-air" + describeColumn(endLevel, chunk, cx, cz));
        // Flush the freshly generated chunk to its region file so the read below hits real disk state.
        endLevel.save(null, true, false);

        var reader = new ChunkDiskReader(1, false);
        var readerId = UUID.randomUUID();
        reader.registerPlayer(readerId, registration(readerId));
        reader.submitReadDirect(readerId, registration(readerId), VOID_DIM, endLevel, cx, cz, 0, 0L);

        var result = new AtomicReference<dev.vox.lss.common.processing.ChunkReadResult>();
        helper.succeedWhen(() -> {
            if (result.get() == null) {
                var polled = reader.getPlayerQueue(readerId).poll();
                helper.assertTrue(polled != null, "waiting for the async disk read to complete");
                result.set(polled);
                reader.shutdown();
            }
            var r = result.get();
            helper.assertTrue(!r.notFound(),
                    "all-air FULL chunk on disk must resolve as found, not not-found (not-found re-triggers generation forever)");
            helper.assertTrue(!r.saturated(), "single read on a fresh reader must not saturate");
            helper.assertTrue(r.sectionBytes() == null, "all-air result carries null section bytes (nothing to send)");
            helper.assertTrue(r.columnTimestamp() > 0,
                    "all-air result must carry a real timestamp so the client can mark the column up-to-date");
            helper.assertTrue(reader.getDiag().getAllAirCount() == 1, "diagnostics must triage the read as all-air");
            helper.assertTrue(reader.getDiag().getNotFoundCount() == 0, "diagnostics must not count the read as not-found");
        });
    }

    /**
     * FP-028: a disk read fired right after a forced save — WITHOUT unloading the chunk —
     * must observe the saved edit, never silently-stale bytes (the IO-worker pending-write
     * visibility window). Baseline bytes are read after a first save, the chunk is edited
     * and force-saved while still loaded, and the second read must differ from the
     * baseline. Both reads run against the same settled-light chunk, so the edit is the
     * only delta between them.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 400)
    public void readAfterSaveWithoutUnloadSeesTheLatestBytes(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + READ_AFTER_SAVE_CHUNK_OFFSET;
        int cz = origin.z() + 3;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var editPos = new BlockPos(cx * 16 + 4, -61, cz * 16 + 4);

        // Held for the whole test: the read must hit disk state while the chunk is loaded.
        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);

        var reader = new ChunkDiskReader(1, false);
        var readerId = UUID.randomUUID();
        reader.registerPlayer(readerId, registration(readerId));
        var step = new AtomicInteger();
        var baseline = new AtomicReference<byte[]>();

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 4, "waiting for generation light to settle");
            switch (step.get()) {
                case 0 -> {
                    level.save(null, true, false);
                    reader.submitReadDirect(readerId, registration(readerId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 0, 0L);
                    step.set(1);
                    helper.assertTrue(false, "baseline read submitted");
                }
                case 1 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the baseline read");
                    helper.assertTrue(!result.notFound() && result.sectionBytes() != null,
                            "premise: the saved superflat chunk must read back with content");
                    baseline.set(result.sectionBytes());
                    // Edit while loaded, force-save, read again — all within one callback so
                    // nothing else can touch the chunk between the save and the read.
                    var edit = level.getBlockState(editPos).is(Blocks.STONE)
                            ? Blocks.COBBLESTONE : Blocks.STONE;
                    level.setBlock(editPos, edit.defaultBlockState(), 3);
                    level.save(null, true, false);
                    reader.submitReadDirect(readerId, registration(readerId), LSSConstants.DIM_STR_OVERWORLD, level, cx, cz, 1, 0L);
                    step.set(2);
                    helper.assertTrue(false, "post-edit read submitted");
                }
                case 2 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the post-edit read");
                    reader.shutdown();
                    helper.assertTrue(!result.notFound() && result.sectionBytes() != null,
                            "the post-edit read must resolve with content");
                    helper.assertTrue(!Arrays.equals(baseline.get(), result.sectionBytes()),
                            "a read fired right after a forced save of a still-loaded chunk "
                                    + "must see the edit — byte-identical results mean the "
                                    + "read silently served stale pre-save state");
                    releaseChunk(chunkSource, chunkPos);
                }
                default -> helper.fail("unexpected read-after-save step " + step.get());
            }
        });
    }

    private static final int UNMASKED_HASH_CHUNK_OFFSET = 312;

    /**
     * The change detector hashes the chunk's body before x-ray masking (#455). Masking
     * rebuilds every section under the cutoff, and the detector runs at every chunk load
     * and save on the server thread; with an anti-xray engine that was most of the
     * thread's work in a burst of chunk loads, for bytes that were hashed and dropped.
     *
     * <p>On an ore chunk with a mask switched on: the serve is masked and counted, the
     * hash is the one the chunk has with no mask at all and counts nothing, a save of
     * unchanged content stays quiet, and an edit that swaps one hidden ore for another
     * marks although the served bytes are the same (the one inexact direction: a
     * spurious re-send, never a missed one).
     *
     * <p>Everything that depends on the mask runs in one tick between activate and
     * restore, for the reason given at {@link #xrayMaskedDiskReadBytesMatchMaskedLiveBytes}.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 200)
    public void changeDetectorHashIsTakenBeforeXrayMasking(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + UNMASKED_HASH_CHUNK_OFFSET;
        int cz = origin.z() + 5;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var dim = LSSConstants.DIM_STR_OVERWORLD;

        var maskedValues = new java.util.LinkedHashMap<>(new LSSServerConfig().snapshot().values());
        maskedValues.put("privacy.xray.mode", "on");
        var maskedConfig = new LSSServerConfig(dev.vox.lss.common.config.ServerSettings.fromValues(maskedValues));

        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        var orePos = new BlockPos(cx * 16 + 4, -61, cz * 16 + 5);
        for (int i = 0; i < 6; i++) {
            level.setBlock(orePos.east(i), Blocks.DIAMOND_ORE.defaultBlockState(), 3);
        }

        helper.runAfterDelay(4, () -> {
            var chunk = level.getChunk(cx, cz);
            byte[] plainBody = SectionSerializer.nativeColumn(level, chunk, cx, cz);
            long plainHash = SectionSerializer.nativeColumnHash(level, chunk, cx, cz, 0L);
            var detector = new DirtyContentFilter();

            byte[] maskedBody;
            byte[] maskedBodyAfterSwap;
            long countedByTheServe;
            long countedAfterTheHash;
            long hashUnderTheMask;
            boolean unchangedSaveMarked;
            boolean oreSwapMarked;
            var manager = XrayMaskManager.activate(maskedConfig);
            try {
                maskedBody = SectionSerializer.nativeColumn(level, chunk, cx, cz);
                countedByTheServe = manager.maskedSections();
                hashUnderTheMask = SectionSerializer.nativeColumnHash(level, chunk, cx, cz, 0L);
                countedAfterTheHash = manager.maskedSections();
                detector.seedLoaded(level, chunk, dim);
                unchangedSaveMarked = detector.observeSave(level, chunk, dim).changed();
                // One hidden ore for another: nothing a client is sent changes.
                level.setBlock(orePos, Blocks.REDSTONE_ORE.defaultBlockState(), 3);
                maskedBodyAfterSwap = SectionSerializer.nativeColumn(level, chunk, cx, cz);
                oreSwapMarked = detector.observeSave(level, chunk, dim).changed();
            } finally {
                XrayMaskManager.activate(LSSServerConfig.CONFIG);
            }

            helper.assertTrue(plainBody != null && maskedBody != null, "premise: the ore column has content");
            helper.assertTrue(!Arrays.equals(plainBody, maskedBody) && countedByTheServe > 0,
                    "premise: the mask is engaged and the serve is masked (counted " + countedByTheServe + ")");
            helper.assertTrue(plainHash == dev.vox.lss.common.ContentHash64.hash(plainBody),
                    "premise: with no mask the hash is the hash of the native body");
            helper.assertTrue(hashUnderTheMask == plainHash,
                    "the detector's hash must not depend on the mask: it is taken before masking");
            helper.assertTrue(countedAfterTheHash == countedByTheServe,
                    "a hash masks nothing and counts nothing, saw " + countedByTheServe + " then " + countedAfterTheHash);
            helper.assertTrue(!unchangedSaveMarked, "a save of unchanged content must stay quiet under a mask");
            helper.assertTrue(Arrays.equals(maskedBody, maskedBodyAfterSwap),
                    "premise: swapping one hidden ore for another leaves the served body unchanged");
            helper.assertTrue(oreSwapMarked,
                    "the swap changed the chunk, so the detector marks it: a re-send too many, never one too few");

            for (int i = 0; i < 6; i++) {
                level.setBlock(orePos.east(i), Blocks.GRASS_BLOCK.defaultBlockState(), 3);
            }
            releaseChunk(chunkSource, chunkPos);
            helper.succeed();
        });
    }

    /**
     * What the change detector hashes ({@code SectionSerializer.nativeColumn}) is the body
     * the served bytes are translated from, on a real chunk: translating it gives exactly
     * the served bytes, before and after an edit, and the edit changes both. So a hash of
     * the native body decides "changed" exactly as a hash of the served bytes would, without
     * the translation. Also pins the serve seed on a live chunk: a save of the content
     * that was just served stays quiet, and an edit after the serve still marks.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 200)
    public void changeDetectorHashesTheBodyTheServedBytesAreTranslatedFrom(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + NATIVE_BODY_CHUNK_OFFSET;
        int cz = origin.z() + 5;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var dim = LSSConstants.DIM_STR_OVERWORLD;
        var editPos = new BlockPos(cx * 16 + 7, -61, cz * 16 + 9);
        var before = new AtomicReference<byte[]>();
        var seeded = new DirtyContentFilter();

        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);

        helper.runAfterDelay(2, () -> {
            var chunk = level.getChunk(cx, cz);
            byte[] nativeBody = SectionSerializer.nativeColumn(level, chunk, cx, cz);
            byte[] served = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
            helper.assertTrue(nativeBody != null && served != null, "premise: a superflat column has content");
            helper.assertTrue(Arrays.equals(SectionSerializer.translate(nativeBody, level), served),
                    "the served bytes must be the translation of the native body");
            helper.assertTrue(Arrays.equals(nativeBody, SectionSerializer.nativeColumn(level, chunk, cx, cz)),
                    "the native body must be the same bytes on a second read");
            // The detector's own path writes into a reused buffer and hashes in place: it
            // must be the hash of exactly these bytes, call after call.
            long expected = dev.vox.lss.common.ContentHash64.hash(nativeBody);
            for (int i = 0; i < 3; i++) {
                helper.assertTrue(SectionSerializer.nativeColumnHash(level, chunk, cx, cz, 0L) == expected,
                        "the in-place hash must be the hash of the native body (call " + i + ")");
            }
            before.set(nativeBody);
            // The generation serve's seed, then the save of the same content.
            seeded.seedServed(level, chunk, dim);
            helper.assertTrue(!seeded.observeSave(level, chunk, dim).changed(),
                    "a save of the content that was just served must not mark");
            level.setBlock(editPos, Blocks.STONE.defaultBlockState(), 3);
        });

        helper.runAfterDelay(4, () -> {
            var chunk = level.getChunk(cx, cz);
            byte[] nativeBody = SectionSerializer.nativeColumn(level, chunk, cx, cz);
            byte[] served = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
            helper.assertTrue(!Arrays.equals(before.get(), nativeBody), "an edit must change the native body");
            helper.assertTrue(SectionSerializer.nativeColumnHash(level, chunk, cx, cz, 0L)
                            == dev.vox.lss.common.ContentHash64.hash(nativeBody),
                    "after the edit the in-place hash is still the hash of the native body");
            helper.assertTrue(Arrays.equals(SectionSerializer.translate(nativeBody, level), served),
                    "after the edit the served bytes are still the translation of the native body");
            helper.assertTrue(seeded.observeSave(level, chunk, dim).changed(),
                    "an edit after the serve must still mark");
            helper.assertTrue(!seeded.observeSave(level, chunk, dim).changed(),
                    "and the next save of the edited content is quiet");
            level.setBlock(editPos, Blocks.GRASS_BLOCK.defaultBlockState(), 3);
            releaseChunk(chunkSource, chunkPos);
            helper.succeed();
        });
    }

    /**
     * FP-042: disk-read serves do NOT seed the {@code DirtyContentFilter} — a conscious pin
     * of current behavior. The consequence is the warm-rejoin re-send wave: the first save
     * after a disk serve counts as "first observed save" and re-marks the column even
     * though the client already holds identical bytes. If seeding is ever added (the fix),
     * this test fails and must be flipped deliberately. The reloaded chunk hashes equal to
     * the disk-served bytes (pinned by the parity test), so a seeded filter would return
     * false here.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 2400)
    public void diskReadServesDoNotSeedTheDirtyContentFilter(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var server = level.getServer();
        var playerList = server.getPlayerList();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + DISK_SEED_CHUNK_OFFSET;
        int cz = origin.z() + 9;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var dim = LSSConstants.DIM_STR_OVERWORLD;
        long packed = PositionUtil.packPosition(cx, cz);

        // Generate, then let the chunk unload so the serve must come from disk.
        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        helper.runAfterDelay(4, () -> releaseChunk(chunkSource, chunkPos));

        var mock = placeMockServerPlayer(helper);
        var serviceRef = new java.util.concurrent.atomic.AtomicReference<>(new RequestProcessingService(server));
        var stateRef = new java.util.concurrent.atomic.AtomicReference<>(
                serviceRef.get().registerPlayer(mock, LSSConstants.CAPABILITY_VOXEL_COLUMNS));
        var step = new AtomicInteger();
        var settle = new AtomicInteger();
        var askedAgain = new AtomicInteger();

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 6, "waiting for the ticket release");
            var service = serviceRef.get();
            var state = stateRef.get();
            switch (step.get()) {
                case 0 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null,
                            "waiting for the chunk to unload");
                    level.save(null, true, false);
                    GameTestSeeding.seedRequest(state, packed, -1L);
                    step.set(1);
                    helper.assertTrue(false, "request queued, awaiting the disk serve");
                }
                case 1 -> {
                    service.tick();
                    if (service.getDiskReader().getDiag().getErrorCount() > 0) {
                        // The one disk read ran out of time (the reader gives up after its
                        // own 10 s on a loaded machine and reports not-found), so the service
                        // took the generation road, which loads the chunk: nothing here can
                        // come from disk any more. Ask again from the start on a fresh
                        // service once the chunk has unloaded (its shutdown drops the
                        // generation ticket). 2026-11-27: the 0.24.0 gate's one red, with
                        // "Disk read timed out (>10s)" for exactly this chunk. Three reads at
                        // most; the budget (2400 ticks) leaves room for three timeouts.
                        helper.assertTrue(askedAgain.incrementAndGet() <= 2,
                                "the disk read failed or ran out of time three times: look at the host and the reader log");
                        service.shutdown();
                        var fresh = new RequestProcessingService(server);
                        serviceRef.set(fresh);
                        stateRef.set(fresh.registerPlayer(mock, LSSConstants.CAPABILITY_VOXEL_COLUMNS));
                        step.set(0);
                        helper.assertTrue(false, "the disk read ran out of time; asking again; reader="
                                + service.getDiskReader().getDiag());
                    }
                    helper.assertTrue(state.getTotalSectionsSent() >= 1,
                            "waiting for the disk serve to flush");
                    helper.assertTrue(
                            service.getDiskReader().getDiag().getSuccessfulReadCount() == 1
                                    && service.getOffThreadProcessor().getDiagnostics().getTotalInMemory() == 0,
                            "premise: the serve must come from DISK, not the in-memory probe");
                    // Reload for the filter check; settle light before hashing.
                    holdChunk(chunkSource, chunkPos);
                    level.getChunk(cx, cz);
                    step.set(2);
                    helper.assertTrue(false, "chunk reloading for the filter probe");
                }
                case 2 -> {
                    helper.assertTrue(settle.incrementAndGet() >= 2,
                            "waiting for post-reload light to settle (byte determinism)");
                    var chunk = level.getChunk(cx, cz);
                    var filter = service.getDirtyContentFilter();
                    helper.assertTrue(filter.contentChanged(level, chunk, dim),
                            "PINNED GAP: a disk-read serve must NOT seed the dirty filter "
                                    + "(today's behavior — the warm-rejoin re-send wave source). "
                                    + "If seeding was added intentionally, flip this pin.");
                    helper.assertTrue(!filter.contentChanged(level, chunk, dim),
                            "control: the check above must have baselined the live filter");
                    releaseChunk(chunkSource, chunkPos);
                    service.shutdown();
                    playerList.remove(mock);
                }
                default -> helper.fail("unexpected disk-seed step " + step.get());
            }
        });
    }

    /**
     * FP-054: a served column that becomes ALL-AIR re-resolves — after the dirty
     * invalidation + done-bit clear the broadcaster performs — as a single UP_TO_DATE
     * status with NO column payload: the server never ships an empty-section
     * VoxelColumn frame ({@code enqueueLoadedColumn} rejects null/empty bytes). Pinned at
     * the captured SendAction; consumer-visible emptiness therefore depends entirely on
     * the client's handling of up-to-date for a dirty position (cross-ref CL-074, the
     * H-11/H-25 stale-geometry class). The send-action drain is captured manually — the
     * service is never ticked, so the recorder is the only drainer.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 600)
    public void becomesAllAirReServeSendsClearingColumnWhenClientClaimsData(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var server = level.getServer();
        var playerList = server.getPlayerList();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + ALL_AIR_TRANSITION_CHUNK_OFFSET;
        int cz = origin.z() + 11;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var dim = LSSConstants.DIM_STR_OVERWORLD;
        long packed = PositionUtil.packPosition(cx, cz);

        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);

        var mock = placeMockServerPlayer(helper);
        var service = new RequestProcessingService(server);
        var state = service.registerPlayer(mock, LSSConstants.CAPABILITY_VOXEL_COLUMNS);
        var proc = (FabricOffThreadProcessor) service.getOffThreadProcessor();
        var uuid = mock.getUUID();
        var limiter = new SharedBandwidthLimiter(1_073_741_824L);
        var flushDiag = new TickDiagnostics();
        var recordedTypes = new ArrayList<Byte>();
        var recordedPositions = new ArrayList<Long>();
        var step = new AtomicInteger();

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 2, "waiting for generation light to settle");
            switch (step.get()) {
                case 0 -> {
                    var chunk = level.getChunk(cx, cz);
                    var capture = proc.captureLoadedProbe(dim, packed, state.registration());
                    var built = capture.bind(SectionSerializer.serializeColumn(level, chunk, cx, cz));
                    helper.assertTrue(built.serializedSections() != null,
                            "premise: the superflat column serves non-air content first");
                    GameTestSeeding.seedRequest(state, packed, -1L);
                    Long2ObjectMap<LoadedColumnData> probes = new Long2ObjectOpenHashMap<>();
                    probes.put(packed, built);
                    proc.postSnapshot(new TickSnapshot(Map.of(uuid, dim), Map.of(uuid, probes),
                            LSSServerConfig.CONFIG.sendQueueLimitPerPlayer(), false), List.of());
                    step.set(1);
                    helper.assertTrue(false, "first serve posted, awaiting flush");
                }
                case 1 -> {
                    state.flushSendQueue(1_073_741_824L, limiter, flushDiag, p -> {});
                    helper.assertTrue(state.getTotalSectionsSent() == 1,
                            "waiting for the built column to serve and flush");
                    // The column becomes all-air: strip every layer up to the surface heightmap.
                    // LINE FLAVOR (26.3): the gametest flat preset is no longer the classic
                    // four layers (bedrock + sandstone up to y=15 here), so derive the top.
                    var stripChunk = level.getChunk(cx, cz);
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            int top = stripChunk.getHeight(
                                    net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
                            for (int y = level.getMinY(); y <= top; y++) {
                                level.setBlock(new BlockPos(cx * 16 + x, y, cz * 16 + z),
                                        Blocks.AIR.defaultBlockState(), 3);
                            }
                        }
                    }
                    // Queue the completed mutation's invalidation before capturing a fresh probe.
                    proc.invalidateTimestamps(dim, new long[]{packed});
                    proc.clearDiskReadDone(uuid, new long[]{packed});
                    var chunk = level.getChunk(cx, cz);
                    var capture = proc.captureLoadedProbe(dim, packed, state.registration());
                    var emptied = capture.bind(SectionSerializer.serializeColumn(level, chunk, cx, cz));
                    helper.assertTrue(emptied.serializedSections() == null,
                            "premise: the stripped column must serialize as all-air"
                                    + describeColumn(level, chunk, cx, cz));
                    // Client re-request with its stored stamp; invalidation and fresh probe
                    // remain posted before one snapshot = one mailbox take.
                    GameTestSeeding.seedRequest(state, packed, LSSConstants.epochSeconds() + 10_000);
                    Long2ObjectMap<LoadedColumnData> probes = new Long2ObjectOpenHashMap<>();
                    probes.put(packed, emptied);
                    proc.postSnapshot(new TickSnapshot(Map.of(uuid, dim), Map.of(uuid, probes),
                            LSSServerConfig.CONFIG.sendQueueLimitPerPlayer(), false), List.of());
                    step.set(2);
                    helper.assertTrue(false, "all-air re-serve posted, awaiting the answer");
                }
                case 2 -> {
                    proc.drainSendActions((st, types, positions, count) -> {
                        for (int i = 0; i < count; i++) {
                            recordedTypes.add(types[i]);
                            recordedPositions.add(positions[i]);
                        }
                    });
                    // WS3: a ts>0 all-air re-serve (the client claims data) now ships a CLEARING
                    // 0-section column so the client drops ghost terrain — NOT an up_to_date
                    // status. Emptiness for a data-claiming client travels as a column payload.
                    helper.assertTrue(recordedPositions.isEmpty(),
                            "the clearing re-serve travels as a column payload, not a batch status; "
                                    + "got types=" + recordedTypes + " positions=" + recordedPositions);
                    helper.assertTrue(state.hasEnqueuedColumn(packed),
                            "waiting for the all-air re-serve to enqueue its clearing 0-section column");
                    state.flushSendQueue(1_073_741_824L, limiter, flushDiag, p -> {});
                    helper.assertTrue(state.getTotalSectionsSent() == 2,
                            "the clearing column flushes as a second payload (present serve + "
                                    + "clearing re-serve), got " + state.getTotalSectionsSent());
                    helper.assertTrue(proc.getDiagnostics().getTotalInMemory() == 2,
                            "premise: both requests must have taken the probe route, got "
                                    + proc.getDiagnostics().getTotalInMemory());
                    releaseChunk(chunkSource, chunkPos);
                    service.shutdown();
                    playerList.remove(mock);
                }
                default -> helper.fail("unexpected all-air transition step " + step.get());
            }
        });
    }

    private static String describeMismatch(byte[] disk, byte[] live) {
        if (disk == null || live == null) {
            return "disk/live serialization mismatch: disk=" + (disk == null ? "null" : disk.length + " bytes")
                    + ", live=" + (live == null ? "null" : live.length + " bytes");
        }
        int at = Arrays.mismatch(disk, live);
        return "disk-read wire bytes diverge from live-serialized bytes (serializer asymmetry breaks the "
                + "up-to-date economy): lengths disk=" + disk.length + " live=" + live.length
                + ", first mismatch at byte " + at
                + ", disk[..]=" + hexWindow(disk, at) + ", live[..]=" + hexWindow(live, at);
    }

    private static String hexWindow(byte[] bytes, int around) {
        int from = Math.max(0, around - 4);
        int to = Math.min(bytes.length, around + 8);
        var sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) sb.append(' ');
            sb.append(String.format("%02x", bytes[i]));
        }
        return sb.toString();
    }

    private static final int STORE_PARITY_CHUNK_OFFSET = 220;

    /**
     * LOD-store parity (docs/planning/lod-store-implementation-plan.md Phase 2 gate): a
     * store hit through the REAL reader path must serve section bytes byte-identical to
     * the NBT-served bytes it was deposited from, carry the STORED timestamp (delivery
     * honesty — never freshly stamped), and be marked {@code fromStore}. Runs the real
     * SQLite engine inside the real Fabric server JVM (Knot classloader + native load —
     * the environment fabric-loader-junit only approximates), with the store rooted in
     * the gametest world and swept against the world's real region directory.
     */
    @GameTest(structure = "fabric-gametest-api-v1:empty", maxTicks = 1200)
    public void storeHitBytesMatchNbtServedBytesThroughTheReaderPath(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + STORE_PARITY_CHUNK_OFFSET;
        int cz = origin.z() + 7;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        var torchPos = new BlockPos(cx * 16 + 8, -60, cz * 16 + 8);
        long packed = PositionUtil.packPosition(cx, cz);
        final long storedTs = 424_242L;

        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        level.setBlock(torchPos, Blocks.TORCH.defaultBlockState(), 3);
        helper.runAfterDelay(4, () -> level.setBlock(torchPos, Blocks.AIR.defaultBlockState(), 3));
        helper.runAfterDelay(8, () -> releaseChunk(chunkSource, chunkPos));

        var server = level.getServer();
        var worldRoot = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                .normalize();
        String dim = level.dimension().identifier().toString();
        var regionDir = net.minecraft.world.level.dimension.DimensionType
                .getStorageFolder(level.dimension(), worldRoot).resolve("region").normalize();
        var env = new dev.vox.lss.common.store.SqliteLodStore.Environment(
                worldRoot.resolve("lss-lod-gametest-" + UUID.randomUUID()),
                server.getServerVersion(), LSSConstants.PROTOCOL_VERSION,
                d -> regionDir, d -> "off", 0);
        var store = dev.vox.lss.common.store.SqliteLodStore.createOrNull(
                dev.vox.lss.common.store.LodStoreMode.FULL, env,
                new dev.vox.lss.common.store.LodStoreDiagnostics());
        helper.assertTrue(store != null, "SQLite store engine must be available in-game");

        var reader = new ChunkDiskReader(1, false, true);
        reader.attachStore(store);
        var readerId = UUID.randomUUID();
        reader.registerPlayer(readerId, registration(readerId));
        var step = new AtomicInteger();
        var nbtBytes = new AtomicReference<byte[]>();

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 10, "waiting for the torch dance to finish");
            switch (step.get()) {
                case 0 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null,
                            "waiting for the chunk to unload");
                    level.save(null, true, false);
                    try {
                        helper.assertTrue(store.awaitSweep(1),
                                "waiting for the store's startup sweep");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        helper.fail("interrupted awaiting the store sweep");
                    }
                    // First read: the store is empty, so this is the NBT path (the
                    // deposit source in production rides the delivery path; here the
                    // test deposits the same bytes directly).
                    reader.submitReadDirect(readerId, registration(readerId), dim, level, cx, cz, 0, 0L);
                    step.set(1);
                    helper.assertTrue(false, "NBT read submitted, awaiting result");
                }
                case 1 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the NBT read result");
                    helper.assertTrue(!result.notFound() && result.sectionBytes() != null,
                            "superflat chunk must resolve with content from disk");
                    helper.assertTrue(!result.fromStore(),
                            "an empty store must not answer the first read");
                    nbtBytes.set(result.sectionBytes());
                    store.deposit(dim, packed, result.sectionBytes(), storedTs);
                    step.set(2);
                    helper.assertTrue(false, "deposited, awaiting batcher visibility");
                }
                case 2 -> {
                    if (store.get(dim, packed) == null) {
                        // The batcher is a wall-clock thread: an unthrottled gametest server
                        // can burn every remaining tick before it commits under load, so this
                        // wait (and only this one) is wall-denominated (the TwoPlayer fix family).
                        waitWallClock(helper);
                        helper.assertTrue(false, "waiting for the deposit to commit (batcher)");
                    }
                    reader.submitReadDirect(readerId, registration(readerId), dim, level, cx, cz, 1, 0L);
                    step.set(3);
                    helper.assertTrue(false, "store-rung read submitted, awaiting result");
                }
                case 3 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the store-rung read result");
                    reader.shutdown();
                    store.shutdown();
                    helper.assertTrue(result.fromStore(),
                            "second read must be answered by the store rung");
                    helper.assertTrue(result.columnTimestamp() == storedTs,
                            "a store hit must serve the STORED timestamp (got "
                                    + result.columnTimestamp() + ")");
                    helper.assertTrue(Arrays.equals(nbtBytes.get(), result.sectionBytes()),
                            describeMismatch(nbtBytes.get(), result.sectionBytes()));
                }
                default -> helper.fail("unexpected store parity step " + step.get());
            }
        });
    }

    /** Diagnostic for the all-air premises: every section that keeps a column from being
     *  all-air (its first non-air block, or which light layer is non-zero). */
    static String describeColumn(net.minecraft.server.level.ServerLevel level,
                                 net.minecraft.world.level.chunk.LevelChunk chunk, int cx, int cz) {
        var out = new StringBuilder();
        var sections = chunk.getSections();
        var engine = level.getLightEngine();
        for (int i = 0; i < sections.length; i++) {
            int sy = level.getMinSectionY() + i;
            var pos = net.minecraft.core.SectionPos.of(cx, sy, cz);
            var bl = engine.getLayerListener(net.minecraft.world.level.LightLayer.BLOCK).getDataLayerData(pos);
            var sl = engine.getLayerListener(net.minecraft.world.level.LightLayer.SKY).getDataLayerData(pos);
            boolean blOn = bl != null && !bl.isEmpty();
            boolean slOn = sl != null && !sl.isEmpty();
            String block = null;
            if (!sections[i].hasOnlyAir()) {
                find:
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    var st = sections[i].getBlockState(x, y, z);
                    if (!st.isAir()) { block = st + "@" + x + "," + y + "," + z; break find; }
                }
            }
            if (block != null || blOn) {
                out.append(" [y=").append(sy).append(block != null ? " " + block : "")
                        .append(blOn ? " blockLight" : "").append(slOn ? " skyLight" : "").append(']');
            }
        }
        return out.length() == 0 ? " (no non-air/block-lit sections)" : out.toString();
    }

    /** Wall-denominate a tick-polled wait on real disk I/O (the TwoPlayerGameTests fix family):
     *  an unthrottled gametest server burns its maxTicks budget in well under a second, while
     *  a BACKGROUND-priority IOWorker read can queue behind a generation batch's saves. */
    private static void waitWallClock(GameTestHelper helper) {
        try {
            Thread.sleep(50);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            helper.fail("wall-clock wait interrupted");
        }
    }
}
