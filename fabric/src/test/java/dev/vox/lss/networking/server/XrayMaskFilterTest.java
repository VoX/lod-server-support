package dev.vox.lss.networking.server;

import com.mojang.serialization.Lifecycle;
import dev.vox.lss.common.XrayMaskPolicy.FallbackKind;
import dev.vox.lss.common.config.ServerConfigBase;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins {@link XrayMaskFilter} (docs/planning/antixray-compat-design.md §3): the height
 * gate, the palette fast path, dominant-state replacement with the deterministic
 * registry-id tie-break, the dimension fallback ladder, the never-air invariant, live-copy
 * vs in-place path equivalence, and the {@code xray-masked} golden fixture — the byte
 * artifact the cross-module corpus parity test diffs against the Paper twin
 * ({@code PaperXrayMaskFilterTest} builds the IDENTICAL sections; keep them in sync).
 */
class XrayMaskFilterTest {

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RegistryAccess REGISTRY_ACCESS;
    private static net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> FACTORY; // 1.21.1 line: the seam handle is the biome registry

    @BeforeAll
    static void setup() {
        REGISTRY_ACCESS = buildRegistryAccess();
        FACTORY = REGISTRY_ACCESS.registryOrThrow(Registries.BIOME);
    }

    /** Same fixed 4-biome registry as the NbtSectionSerializerTest corpus — golden bytes
     *  embed biome palette ids. Never reorder; regenerate all goldens on BOTH modules if
     *  this changes. */
    private static RegistryAccess buildRegistryAccess() {
        HolderLookup.Provider provider = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> src = provider.lookupOrThrow(Registries.BIOME);
        MappedRegistry<Biome> biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        for (var key : List.of(Biomes.PLAINS, Biomes.DESERT, Biomes.JUNGLE, Biomes.SNOWY_TAIGA)) {
            biomes.register(key, src.getOrThrow(key).value(), RegistrationInfo.BUILT_IN);
        }
        biomes.freeze();
        return new RegistryAccess.ImmutableRegistryAccess(List.of(biomes));
    }

    /**
     * The v0.13.1 wiring pin (fix-review fold): {@code MaskSet.fingerprint()} must be
     * the {@code XrayMaskPolicy.maskContentFingerprint} of the hidden states'
     * IDENTITY strings — permutation-stable (resolve-order independent here as the
     * unit-testable proxy for registry-order independence) yet content-sensitive. A
     * backport that drops the identity collection makes every mask fingerprint
     * identical (empty list + cutoff), so a real mask change stops dropping the
     * dimension's rows and the store serves under-masked columns — an x-ray leak.
     */
    @Test
    void fingerprintIsTheContentHashOfTheHiddenIdentities() {
        assertEquals(dev.vox.lss.common.XrayMaskPolicy.maskContentFingerprint(
                        net.minecraft.world.level.block.Blocks.DIAMOND_ORE
                                .getStateDefinition().getPossibleStates().stream()
                                .map(String::valueOf).toList(), 64),
                mask(64, "diamond_ore").fingerprint(),
                "the fingerprint must hash the hidden-state identity strings through"
                        + " the shared seam — not ids, not a constant");
        assertEquals(mask(64, "diamond_ore", "gold_ore").fingerprint(),
                mask(64, "gold_ore", "diamond_ore").fingerprint(),
                "resolve order must not matter");
        assertEquals(mask(64, "diamond_ore", "diamond_ore").fingerprint(),
                mask(64, "diamond_ore").fingerprint(),
                "a doubled config entry is the same mask");
        assertNotEquals(mask(64, "diamond_ore").fingerprint(),
                mask(64, "gold_ore").fingerprint(),
                "different hidden blocks must fingerprint apart");
        assertNotEquals(mask(64, "diamond_ore").fingerprint(),
                mask(65, "diamond_ore").fingerprint(),
                "a moved cutoff must fingerprint apart");
    }

    // ---- helpers ----

    /** A mask from the production default list with a cutoff high enough to be inert. */
    private static XrayMaskFilter.MaskSet defaultMask() {
        return XrayMaskFilter.MaskSet.resolve(ServerConfigBase.defaultXrayHiddenBlocks(), 2048);
    }

    private static XrayMaskFilter.MaskSet mask(int maxHeight, String... blockIds) {
        return XrayMaskFilter.MaskSet.resolve(List.of(blockIds), maxHeight);
    }

    private static LevelChunkSection newSection() {
        return new LevelChunkSection(FACTORY);
    }

    private static void fillAll(LevelChunkSection s, BlockState state) {
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    s.setBlockState(x, y, z, state);
    }

    /** Deterministic sprinkle — every {@code step}-th cell in x-z-y scan order. */
    private static int sprinkle(LevelChunkSection s, BlockState state, int step, int offset) {
        int n = 0;
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    if ((x + 16 * z + 256 * y) % step == offset) {
                        s.setBlockState(x, y, z, state);
                        n++;
                    }
        return n;
    }

    private static int countCells(LevelChunkSection s, Predicate<BlockState> p) {
        int n = 0;
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    if (p.test(s.getBlockState(x, y, z))) n++;
        return n;
    }

    // ---- masking semantics ----

    @Test
    void hiddenStatesReplacedByDominantStateAndOriginalUntouched() {
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        int ores = sprinkle(section, Blocks.DIAMOND_ORE.defaultBlockState(), 37, 0);

        var masked = XrayMaskFilter.mask(section, 0, defaultMask(), FallbackKind.OVERWORLD, FACTORY);

        assertNotSame(section, masked, "an ore-bearing section must be copied");
        assertEquals(0, countCells(masked, s -> s.is(Blocks.DIAMOND_ORE)), "every ore masked");
        assertEquals(4096, countCells(masked, s -> s.is(Blocks.STONE)), "dominant stone replaces ore");
        assertEquals(ores, countCells(section, s -> s.is(Blocks.DIAMOND_ORE)),
                "the LIVE section must never be mutated");
    }

    @Test
    void allStatesOfAHiddenBlockAreMasked() {
        var section = newSection();
        fillAll(section, Blocks.DEEPSLATE.defaultBlockState());
        section.setBlockState(1, 1, 1, Blocks.REDSTONE_ORE.defaultBlockState().setValue(BlockStateProperties.LIT, true));
        section.setBlockState(2, 2, 2, Blocks.REDSTONE_ORE.defaultBlockState());

        var masked = XrayMaskFilter.mask(section, 0, mask(2048, "redstone_ore"), FallbackKind.OVERWORLD, FACTORY);

        assertEquals(0, countCells(masked, s -> s.is(Blocks.REDSTONE_ORE)),
                "hiding a block must hide ALL its states (lit and unlit)");
        assertEquals(4096, countCells(masked, s -> s.is(Blocks.DEEPSLATE)));
    }

    @Test
    void oreFreeSectionReturnsTheSameInstance() {
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        assertSame(section, XrayMaskFilter.mask(section, 0, defaultMask(), FallbackKind.OVERWORLD, FACTORY),
                "the palette fast path must not copy ore-free sections");
    }

    @Test
    void stalePaletteRebuildsForThePruneButReportsZeroReplacedCells() {
        // Live containers never prune: a mined-out section keeps listing its ore in the
        // palette forever, so the maybeHas pre-gate fires with ZERO hidden cells present.
        // The rebuild must still run (shipping the stale palette is the section-resolution
        // ore-presence oracle the rebuild exists to prune) but must report zero replaced
        // cells so masked_sections doesn't count a no-op — the counter's runaway meaning
        // depends on it (R2-6).
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        section.setBlockState(3, 3, 3, Blocks.DIAMOND_ORE.defaultBlockState());
        section.setBlockState(3, 3, 3, Blocks.STONE.defaultBlockState()); // mined out — palette keeps the ore

        int[] replaced = new int[1];
        var masked = XrayMaskFilter.mask(section, 0, defaultMask(), FallbackKind.OVERWORLD, FACTORY, replaced);

        assertNotSame(section, masked, "the stale-palette section still rebuilds (palette prune)");
        assertEquals(0, replaced[0], "zero cells were hidden — masked_sections must not count this");
        assertEquals(4096, countCells(masked, s -> s.is(Blocks.STONE)), "content is untouched");

        // Contrast: a real ore section reports its hidden-cell count.
        var withOre = newSection();
        fillAll(withOre, Blocks.STONE.defaultBlockState());
        int ores = sprinkle(withOre, Blocks.DIAMOND_ORE.defaultBlockState(), 11, 0);
        XrayMaskFilter.mask(withOre, 0, defaultMask(), FallbackKind.OVERWORLD, FACTORY, replaced);
        assertEquals(ores, replaced[0], "a genuinely ore-bearing section reports its replaced cells");
    }

    @Test
    void sectionAtOrAboveCutoffReturnsTheSameInstance() {
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        sprinkle(section, Blocks.GOLD_ORE.defaultBlockState(), 50, 0);

        // Cutoff 64: sectionY 4 starts AT world 64 — entirely public in vanilla packets.
        assertSame(section, XrayMaskFilter.mask(section,
                4, mask(64, "gold_ore"), FallbackKind.OVERWORLD, FACTORY));
        // Gated means untouched: same instance back, ores intact (no rebuild happened).
        assertTrue(countCells(section, s -> s.is(Blocks.GOLD_ORE)) > 0);
    }

    @Test
    void straddlingSectionMasksOnlyBelowTheCutoff() {
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        for (int y = 0; y < 16; y++) section.setBlockState(3, y, 3, Blocks.IRON_ORE.defaultBlockState());

        // sectionY 4 spans world 64..79; cutoff 72 masks local y 0..7 only.
        var masked = XrayMaskFilter.mask(section, 4, mask(72, "iron_ore"), FallbackKind.OVERWORLD, FACTORY);

        for (int y = 0; y < 8; y++) {
            assertTrue(masked.getBlockState(3, y, 3).is(Blocks.STONE),
                    "below the cutoff (world " + (64 + y) + ") must be masked");
        }
        for (int y = 8; y < 16; y++) {
            assertTrue(masked.getBlockState(3, y, 3).is(Blocks.IRON_ORE),
                    "at/above the cutoff (world " + (64 + y) + ") must stay real — vanilla packets already reveal it");
        }
    }

    @Test
    void fallbackLadderWhenNoDominantCandidateExists() {
        record Case(FallbackKind kind, int sectionY, Block expected) {}
        for (var c : List.of(
                new Case(FallbackKind.OVERWORLD, 0, Blocks.STONE),
                new Case(FallbackKind.OVERWORLD, -1, Blocks.DEEPSLATE),
                new Case(FallbackKind.NETHER, 0, Blocks.NETHERRACK),
                new Case(FallbackKind.END, 0, Blocks.END_STONE))) {
            var section = newSection();
            fillAll(section, Blocks.DIAMOND_ORE.defaultBlockState());
            var masked = XrayMaskFilter.mask(section, c.sectionY(),
                    mask(2048, "diamond_ore"), c.kind(), FACTORY);
            assertEquals(4096, countCells(masked, s -> s.is(c.expected())),
                    c.kind() + "/sectionY=" + c.sectionY() + " must fall back to " + c.expected());
        }
    }

    @Test
    void dominantTieBreaksOnLowestGlobalStateId() {
        var granite = Blocks.GRANITE.defaultBlockState();
        var diorite = Blocks.DIORITE.defaultBlockState();
        var section = newSection();
        // Exactly equal counts of the two candidates, rest ore.
        fillAll(section, Blocks.DIAMOND_ORE.defaultBlockState());
        for (int x = 0; x < 8; x++) {
            section.setBlockState(x, 0, 0, granite);
            section.setBlockState(x, 0, 1, diorite);
        }
        var expected = Block.BLOCK_STATE_REGISTRY.getId(granite) < Block.BLOCK_STATE_REGISTRY.getId(diorite)
                ? granite : diorite;

        var masked = XrayMaskFilter.mask(section, 0, mask(2048, "diamond_ore"), FallbackKind.OVERWORLD, FACTORY);

        // Live and NBT-parsed palettes order entries differently for the same content, so a
        // palette-order-dependent winner would break live-vs-disk byte parity.
        assertEquals(4096 - 8, countCells(masked, s -> s == expected));
    }

    @Test
    void maskIsDeterministicAcrossSectionInstances() {
        var a = newSection();
        var b = newSection();
        for (var s : List.of(a, b)) {
            fillAll(s, Blocks.STONE.defaultBlockState());
            sprinkle(s, Blocks.DIAMOND_ORE.defaultBlockState(), 31, 0);
            sprinkle(s, Blocks.GRANITE.defaultBlockState(), 53, 1);
            for (int x = 0; x < 16; x++) s.setBlockState(x, 15, 15, Blocks.AIR.defaultBlockState());
        }
        var m = defaultMask();

        var maskedA = XrayMaskFilter.mask(a, 0, m, FallbackKind.OVERWORLD, FACTORY);
        var maskedB = XrayMaskFilter.mask(b, 0, m, FallbackKind.OVERWORLD, FACTORY);

        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    assertSame(maskedA.getBlockState(x, y, z), maskedB.getBlockState(x, y, z),
                            "two builds over identical content must match at " + x + "," + y + "," + z);
    }

    @Test
    void maskedBytesAreIdenticalAcrossPathsIncludingCountHeaders() {
        var a = newSection();
        var b = newSection();
        for (var s : List.of(a, b)) {
            fillAll(s, Blocks.STONE.defaultBlockState());
            sprinkle(s, Blocks.DIAMOND_ORE.defaultBlockState(), 31, 0);
            // The regression shape (Phase-2 review finding 1): a waterlogged hidden block
            // below the cutoff changes the section's FLUID census when masked to stone —
            // write() leads with nonEmptyBlockCount + fluidCount, so both paths must
            // recalculate or live-vs-disk bytes diverge at the header.
            s.setBlockState(2, 3, 4, Blocks.CHEST.defaultBlockState()
                    .setValue(BlockStateProperties.WATERLOGGED, true));
            for (int x = 0; x < 16; x++) s.setBlockState(x, 15, 15, Blocks.AIR.defaultBlockState());
        }
        var m = defaultMask();

        var maskedA = XrayMaskFilter.mask(a, 0, m, FallbackKind.OVERWORLD, FACTORY);
        var maskedB = XrayMaskFilter.mask(b, 0, m, FallbackKind.OVERWORLD, FACTORY);

        assertArrayEquals(sectionBytes(maskedA), sectionBytes(maskedB),
                "live-copy and in-place masking must serialize byte-identically — "
                        + "DirtyContentFilter hashes and live-vs-disk parity depend on it");
    }

    @Test
    void maskedSectionPaletteCarriesNoHiddenStates() {
        // The palette-residue fix (review 2026-07-27): set() never prunes, so before the
        // rebuild a masked section still LISTED the hidden ores in its serialized palette —
        // a section-resolution ore-presence oracle across the LOD radius. maybeHas answers
        // from palette ENTRIES (which makes it the right assertion HERE and the wrong
        // ground truth for cell counts): the rebuilt container must carry no hidden state
        // at all, referenced or not.
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        sprinkle(section, Blocks.DIAMOND_ORE.defaultBlockState(), 31, 0);
        sprinkle(section, Blocks.IRON_ORE.defaultBlockState(), 17, 2);
        var m = defaultMask();

        var masked = XrayMaskFilter.mask(section, 0, m, FallbackKind.OVERWORLD, FACTORY);

        assertFalse(masked.getStates().maybeHas(m::contains),
                "the masked palette must not name any hidden state");
    }


    @Test
    void maskedPaletteDropsTheRecreateSeedResidue() {
        // The recreate() trap (final review 2026-07-27): recreate() seeds the fresh
        // container with the SOURCE palette's entry 0 — for any disk-order palette that is
        // the block at local (0,0,0) — and the seed survives in the palette even with zero
        // referencing cells. A section whose corner block is itself hidden therefore still
        // shipped that one ore id. The replacement-seeded rebuild must not: this source
        // container is seeded on the ore (palette entry 0 == DIAMOND_ORE), exactly the
        // disk shape that leaked.
        // 1.21.1 line: the (IdMap, T, Strategy) ctor (no 2-arg registry-carrying form).
        var oreSeeded = new PalettedContainer<>(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                Blocks.DIAMOND_ORE.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (x + y + z > 0) oreSeeded.set(x, y, z, Blocks.STONE.defaultBlockState());
                }
            }
        }
        var section = new LevelChunkSection(oreSeeded, dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(FACTORY));
        var m = defaultMask();
        var masked = XrayMaskFilter.mask(section, 0, m, FallbackKind.OVERWORLD, FACTORY);

        assertNotSame(section, masked, "the corner ore must trigger masking");
        assertFalse(masked.getStates().maybeHas(m::contains),
                "the ex-palette-entry-0 ore must not survive as an unreferenced palette seed");
        assertEquals(Blocks.STONE.defaultBlockState(), masked.getStates().get(0, 0, 0),
                "the corner cell masks to the section's dominant state");
    }

    private static byte[] sectionBytes(LevelChunkSection s) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            s.write(buf);
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    @Test
    void negativeSectionHeightGateAndStraddle() {
        // sectionY -4 spans world -64..-49; cutoff -60 masks local y 0..3 only.
        var section = newSection();
        fillAll(section, Blocks.DEEPSLATE.defaultBlockState());
        for (int y = 0; y < 16; y++) section.setBlockState(6, y, 6, Blocks.DEEPSLATE_GOLD_ORE.defaultBlockState());

        var masked = XrayMaskFilter.mask(section, -4, mask(-60, "deepslate_gold_ore"), FallbackKind.OVERWORLD, FACTORY);
        for (int y = 0; y < 4; y++) {
            assertTrue(masked.getBlockState(6, y, 6).is(Blocks.DEEPSLATE),
                    "below the negative cutoff (world " + (-64 + y) + ") must be masked");
        }
        for (int y = 4; y < 16; y++) {
            assertTrue(masked.getBlockState(6, y, 6).is(Blocks.DEEPSLATE_GOLD_ORE),
                    "at/above the negative cutoff (world " + (-64 + y) + ") must stay real");
        }

        // Cutoff at the section's own bottom: fully gated, same instance.
        assertSame(section, XrayMaskFilter.mask(section, -4,
                mask(-64, "deepslate_gold_ore"), FallbackKind.OVERWORLD, FACTORY));
    }

    @Test
    void airBlocksCannotBeHidden() {
        assertTrue(mask(2048, "air", "cave_air").isEmpty(),
                "air blocks must not resolve — hiding air would fill caves");
        var m = mask(2048, "air", "diamond_ore");
        assertFalse(m.isEmpty());
        assertTrue(m.contains(Blocks.DIAMOND_ORE.defaultBlockState()));
        assertFalse(m.contains(Blocks.AIR.defaultBlockState()));
    }

    @Test
    void maskingNeverIntroducesOrRemovesAir() {
        var section = newSection();
        fillAll(section, Blocks.STONE.defaultBlockState());
        sprinkle(section, Blocks.DIAMOND_ORE.defaultBlockState(), 19, 0);
        for (int x = 0; x < 16; x++)
            for (int z = 0; z < 16; z++)
                section.setBlockState(x, 15, z, Blocks.AIR.defaultBlockState());

        var masked = XrayMaskFilter.mask(section, 0, defaultMask(), FallbackKind.OVERWORLD, FACTORY);

        assertFalse(masked.hasOnlyAir());
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    assertEquals(section.getBlockState(x, y, z).isAir(),
                            masked.getBlockState(x, y, z).isAir(),
                            "air-ness must be preserved at " + x + "," + y + "," + z
                                    + " — nonEmptyBlockCount honesty and the all-air sentinel depend on it");
    }

    // ---- MaskSet resolution ----

    @Test
    void unknownIdsAreSkippedAndAnAllUnknownMaskIsInert() {
        var m = mask(2048, "not_a_block", "definitely:missing", "diamond_ore");
        assertFalse(m.isEmpty());
        assertTrue(m.contains(Blocks.DIAMOND_ORE.defaultBlockState()));

        var allUnknown = mask(2048, "not_a_block");
        assertTrue(allUnknown.isEmpty());
        var section = newSection();
        fillAll(section, Blocks.DIAMOND_ORE.defaultBlockState());
        assertSame(section, XrayMaskFilter.mask(section, 0, allUnknown, FallbackKind.OVERWORLD, FACTORY),
                "a mask that resolved nothing must no-op, not serve a false sense of cover");
    }

    @Test
    void nullAndBlankListEntriesAreSkippedWithoutThrowing() {
        // GSON deserializes ["iron_ore", null] verbatim; a throw here would escape into
        // serve choke points (generation's catch turns it session-permanent NOT_GENERATED).
        var entries = new java.util.ArrayList<String>();
        entries.add(null);
        entries.add("  ");
        entries.add("iron_ore");
        var m = XrayMaskFilter.MaskSet.resolve(entries, 2048);
        assertFalse(m.isEmpty());
        assertTrue(m.contains(Blocks.IRON_ORE.defaultBlockState()));
    }

    @Test
    void fromStatesDropsAirAndNulls() {
        // The engine-adoption twin of the id path's air guard — never-air is load-bearing
        // (count headers + the all-air sentinel).
        var states = new java.util.ArrayList<net.minecraft.world.level.block.state.BlockState>();
        states.add(Blocks.AIR.defaultBlockState());
        states.add(null);
        states.add(Blocks.DIAMOND_ORE.defaultBlockState());
        var m = XrayMaskFilter.MaskSet.fromStates(states, 2048);
        assertFalse(m.isEmpty());
        assertTrue(m.contains(Blocks.DIAMOND_ORE.defaultBlockState()));
        assertFalse(m.contains(Blocks.AIR.defaultBlockState()));

        assertTrue(XrayMaskFilter.MaskSet.fromStates(
                        List.of(Blocks.AIR.defaultBlockState()), 2048).isEmpty(),
                "an all-air adoption must be inert, not a false sense of cover");
    }

    @Test
    void bareAndNamespacedIdsBothResolve() {
        assertTrue(mask(2048, "diamond_ore").contains(Blocks.DIAMOND_ORE.defaultBlockState()));
        assertTrue(mask(2048, "minecraft:diamond_ore").contains(Blocks.DIAMOND_ORE.defaultBlockState()));
    }

    @Test
    void defaultListCoversTheExpectedPaperSet() {
        var m = defaultMask();
        for (var block : List.of(Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE, Blocks.IRON_ORE,
                Blocks.RAW_IRON_BLOCK, Blocks.CHEST, Blocks.ENDER_CHEST, Blocks.OBSIDIAN, Blocks.CLAY)) {
            assertTrue(m.contains(block.defaultBlockState()), block + " must be in the default mask");
        }
        assertFalse(m.contains(Blocks.STONE.defaultBlockState()));
        assertFalse(m.contains(Blocks.ANCIENT_DEBRIS.defaultBlockState()),
                "Paper's engine-mode-1 default does NOT hide nether ores — the list is a verbatim copy");
    }

    // ---- golden fixture (cross-module parity via the corpus diff test) ----

    /**
     * Serializes three deterministic masked sections into the {@code xray-masked} corpus
     * fixture. The Paper twin test builds the IDENTICAL sections through
     * {@code PaperXrayMaskFilter}; the corpus parity test then byte-diffs the two committed
     * fixtures, pinning twin behavior at the byte level (same wire grammar as the
     * serializers: varint count, then per section byte Y + section bytes + two light flags).
     */
    @Test
    void goldenMaskedFixture() throws IOException {
        var m = XrayMaskFilter.MaskSet.resolve(ServerConfigBase.defaultXrayHiddenBlocks(), 64);

        // Deep section (world -64..-49): deepslate with deepslate ores.
        var deep = newSection();
        fillAll(deep, Blocks.DEEPSLATE.defaultBlockState());
        sprinkle(deep, Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(), 41, 0);
        sprinkle(deep, Blocks.DEEPSLATE_IRON_ORE.defaultBlockState(), 29, 3);
        deep = XrayMaskFilter.mask(deep, -4, m, FallbackKind.OVERWORLD, FACTORY);
        assertEquals(0, countCells(deep, s -> s.is(Blocks.DEEPSLATE_DIAMOND_ORE)));

        // Surface-band section (world 0..15): stone, ores incl. a lit redstone state, air roof.
        var mid = newSection();
        fillAll(mid, Blocks.STONE.defaultBlockState());
        sprinkle(mid, Blocks.IRON_ORE.defaultBlockState(), 23, 1);
        mid.setBlockState(5, 5, 5, Blocks.REDSTONE_ORE.defaultBlockState().setValue(BlockStateProperties.LIT, true));
        for (int x = 0; x < 16; x++)
            for (int z = 0; z < 16; z++)
                mid.setBlockState(x, 15, z, Blocks.AIR.defaultBlockState());
        mid = XrayMaskFilter.mask(mid, 0, m, FallbackKind.OVERWORLD, FACTORY);
        assertEquals(0, countCells(mid, s -> s.is(Blocks.IRON_ORE) || s.is(Blocks.REDSTONE_ORE)));

        // Above the cutoff (world 64..79): gold ore stays real — the height-gate pin.
        var high = newSection();
        fillAll(high, Blocks.STONE.defaultBlockState());
        int highOres = sprinkle(high, Blocks.GOLD_ORE.defaultBlockState(), 61, 2);
        high = XrayMaskFilter.mask(high, 4, m, FallbackKind.OVERWORLD, FACTORY);
        assertEquals(highOres, countCells(high, s -> s.is(Blocks.GOLD_ORE)));

        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeVarInt(3);
            for (var entry : List.of(new int[]{-4}, new int[]{0}, new int[]{4})) {
                var section = switch (entry[0]) {
                    case -4 -> deep;
                    case 0 -> mid;
                    default -> high;
                };
                buf.writeByte(entry[0]);
                section.write(buf);
                buf.writeBoolean(false);
                buf.writeBoolean(false);
            }
            byte[] wire = new byte[buf.readableBytes()];
            buf.readBytes(wire);
            // The v20 sibling FIRST (review C1-12): the SAME masked bytes through the
            // produce-path hook, pinned in v20-corpus — masked serves ship v20 like
            // everything else. Runs before the native golden because that one's regen
            // branch fail()s (this one writes without failing under regen).
            assertMatchesV20Golden("xray-masked",
                    NbtSectionSerializer.toV20(wire, REGISTRY_ACCESS));
            assertMatchesGolden("xray-masked", wire);
        } finally {
            buf.release();
        }
    }

    // ---- golden helpers (same mechanics as NbtSectionSerializerTest) ----

    // ---- the fast mask against the cell-by-cell one ----

    /** Masking as it was written first: every cell read, looked up and written into the
     *  fresh container, one at a time. The reference the production code is held to. */
    private static LevelChunkSection referenceMask(LevelChunkSection section, int sectionY,
                                                   XrayMaskFilter.MaskSet mask, FallbackKind kind, int[] replacedOut) {
        PalettedContainer<BlockState> states = section.getStates();
        var best = new Object() {
            BlockState state;
            int count;
            int id;
        };
        states.count((state, n) -> {
            if (state.isAir() || mask.contains(state)) return;
            int id = Block.BLOCK_STATE_REGISTRY.getId(state);
            if (best.state == null || n > best.count || (n == best.count && id < best.id)) {
                best.state = state;
                best.count = n;
                best.id = id;
            }
        });
        BlockState replacement = best.state != null ? best.state : switch (kind) {
            case NETHER -> Blocks.NETHERRACK.defaultBlockState();
            case END -> Blocks.END_STONE.defaultBlockState();
            case OVERWORLD -> sectionY < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
        };
        PalettedContainer<BlockState> fresh = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, replacement,
                PalettedContainer.Strategy.SECTION_STATES);
        int yLimit = Math.min(16, mask.maxBlockHeight() - (sectionY << 4));
        int replaced = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = states.get(x, y, z);
                    boolean hide = y < yLimit && mask.contains(state);
                    if (hide) replaced++;
                    fresh.set(x, y, z, hide ? replacement : state);
                }
            }
        }
        replacedOut[0] = replaced;
        return dev.vox.lss.platform.SectionConstruction.withStates(fresh, dev.vox.lss.platform.SectionConstruction.biomes(section));
    }

    /** States to build sections from: terrain, air and fluid, hidden ores, and blocks with
     *  enough states to push a palette past 16 entries and past 256. */
    private static List<BlockState> statePool(int extraStates) {
        var pool = new java.util.ArrayList<BlockState>(List.of(
                Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState(),
                Blocks.TUFF.defaultBlockState(), Blocks.GRANITE.defaultBlockState(),
                Blocks.DIRT.defaultBlockState(), Blocks.GRAVEL.defaultBlockState(),
                Blocks.AIR.defaultBlockState(), Blocks.CAVE_AIR.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.LAVA.defaultBlockState(),
                Blocks.DIAMOND_ORE.defaultBlockState(), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(),
                Blocks.IRON_ORE.defaultBlockState(), Blocks.GOLD_ORE.defaultBlockState(),
                Blocks.REDSTONE_ORE.defaultBlockState(),
                Blocks.REDSTONE_ORE.defaultBlockState().setValue(BlockStateProperties.LIT, true)));
        var many = Blocks.NOTE_BLOCK.getStateDefinition().getPossibleStates();
        for (int i = 0; i < extraStates && i < many.size(); i++) pool.add(many.get(i));
        return pool;
    }

    /**
     * The mask is not written the way it reads (see {@code maskedStates}): it skips the
     * cells that end up holding the replacement and asks "hidden?" once per run. Its
     * output must still be, byte for byte, what writing every cell gives, because stored
     * columns, the golden fixture and the other loader's twin all hold masked bytes.
     * Random sections here cover what the fixtures do not: every palette form (one
     * state, up to 16, up to 256, more), sections that are mostly air or wholly hidden,
     * palettes with entries nothing refers to any more, ties for the dominant state, and
     * cutoffs through the middle of a section.
     */
    @Test
    void maskMatchesTheCellByCellReference() {
        var mask64 = mask(64, "diamond_ore", "deepslate_diamond_ore", "iron_ore", "gold_ore", "redstone_ore");
        int compared = 0;
        int masked = 0;
        for (int round = 0; round < 420; round++) {
            var random = new java.util.Random(0x455L * 31 + round);
            // Palette forms: 1-4, around the 16 boundary, some dozens, and past 256.
            int[] extras = {0, 0, 0, 2, 3, 20, 60, 300};
            var pool = statePool(extras[round % extras.length]);
            int distinct = 1 + random.nextInt(Math.min(pool.size(), round % 5 == 0 ? pool.size() : 20));
            var chosen = new java.util.ArrayList<BlockState>();
            for (int i = 0; i < distinct; i++) chosen.add(pool.get(random.nextInt(pool.size())));
            if (round % 7 == 0) chosen.removeIf(s -> !s.isAir() && !mask64.contains(s) && random.nextBoolean());
            if (chosen.isEmpty()) chosen.add(Blocks.DIAMOND_ORE.defaultBlockState());
            // One state dominates in most rounds, as stone does underground.
            BlockState dominant = chosen.get(0);
            int dominantShare = round % 3 == 0 ? 0 : 50 + random.nextInt(48);
            var section = newSection();
            if (round % 11 == 0) {
                // A palette entry nothing refers to any more: written, then overwritten below.
                fillAll(section, Blocks.EMERALD_ORE.defaultBlockState());
                fillAll(section, Blocks.GOLD_ORE.defaultBlockState());
            }
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = random.nextInt(100) < dominantShare
                                ? dominant : chosen.get(random.nextInt(chosen.size()));
                        section.setBlockState(x, y, z, state);
                    }
                }
            }
            int sectionY = round % 4 == 0 ? -3 : random.nextInt(4);
            // Cutoffs: far above, exactly on a section boundary, and through the section.
            int cutoff = switch (round % 6) {
                case 0 -> 64;
                case 1 -> (sectionY << 4) + 16;
                case 2 -> (sectionY << 4) + 1 + random.nextInt(15);
                case 3 -> (sectionY << 4);
                default -> 2048;
            };
            var mask = cutoff == 64 ? mask64
                    : mask(cutoff, "diamond_ore", "deepslate_diamond_ore", "iron_ore", "gold_ore", "redstone_ore", "emerald_ore");
            var kind = FallbackKind.values()[round % FallbackKind.values().length];

            int[] replaced = new int[1];
            var actual = XrayMaskFilter.mask(section, sectionY, mask, kind, FACTORY, replaced);
            boolean expectMasked = (sectionY << 4) < mask.maxBlockHeight() && !section.hasOnlyAir()
                    && section.getStates().maybeHas(mask::contains);
            assertEquals(expectMasked, actual != section, "round " + round + ": whether the section is rebuilt");
            compared++;
            if (!expectMasked) continue;
            masked++;
            int[] referenceReplaced = new int[1];
            var reference = referenceMask(section, sectionY, mask, kind, referenceReplaced);
            assertArrayEquals(sectionBytes(reference), sectionBytes(actual),
                    "round " + round + ": masked bytes (sectionY " + sectionY + ", cutoff " + cutoff
                            + ", " + distinct + " states, dominant share " + dominantShare + ")");
            assertEquals(referenceReplaced[0], replaced[0], "round " + round + ": replaced cells");
        }
        assertTrue(masked > 200, "the rounds must mostly exercise the mask, masked " + masked + " of " + compared);
    }

    // ---- the bulk mask against the cell-by-cell one ----

    /** States for a palette of every form: {@link #statePool}'s terrain, air, fluid and
     *  hidden ores, a third kind of air, a hidden block with 24 states, and blocks with
     *  states by the hundred. */
    private static List<BlockState> widePool() {
        var pool = new java.util.ArrayList<BlockState>(statePool(0));
        pool.add(Blocks.VOID_AIR.defaultBlockState());
        pool.addAll(Blocks.CHEST.getStateDefinition().getPossibleStates());
        pool.addAll(Blocks.OAK_STAIRS.getStateDefinition().getPossibleStates());
        var many = Blocks.NOTE_BLOCK.getStateDefinition().getPossibleStates();
        pool.addAll(many.subList(0, Math.min(many.size(), 520)));
        return pool;
    }

    /** A container as the game holds one that it changed block by block: palette
     *  entries in the order of the writes, never dropped. {@code stale} are written
     *  first and overwritten, so the palette lists them and no cell holds them. */
    private static PalettedContainer<BlockState> written(BlockState[] cells, List<BlockState> stale) {
        var section = newSection();
        for (int i = 0; i < stale.size(); i++) {
            section.setBlockState(i & 15, i >> 8, (i >> 4) & 15, stale.get(i));
        }
        for (int i = 0; i < 4096; i++) section.setBlockState(i & 15, i >> 8, (i >> 4) & 15, cells[i]);
        return section.getStates();
    }

    /** The same cells as a container read from disk: the palette is what the cells use,
     *  in the order they first use it, and the storage as narrow as that allows. */
    private static PalettedContainer<BlockState> reread(PalettedContainer<BlockState> states) {
        // 1.21.1 line: unpack is private here, so the container goes the way a chunk file
        // takes it, through the codec, which packs and unpacks (as NbtSectionSerializerTest does).
        var codec = dev.vox.lss.testutil.TestPalettedContainers.blockStatesContainerCodec();
        return codec.parse(net.minecraft.nbt.NbtOps.INSTANCE,
                codec.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, states).getOrThrow()).getOrThrow();
    }

    /** The same cells under a palette that lists some states twice, each cell on one of
     *  its state's two ids: data vanilla does not write, and reads without complaint. */
    private static PalettedContainer<BlockState> withDoubledEntries(BlockState[] cells, java.util.Random random) {
        var entries = new java.util.ArrayList<BlockState>();
        var idOf = new java.util.IdentityHashMap<BlockState, Integer>();
        var secondIdOf = new java.util.IdentityHashMap<BlockState, Integer>();
        int[] ids = new int[4096];
        for (int i = 0; i < 4096; i++) {
            BlockState state = cells[i];
            Integer id = idOf.get(state);
            if (id == null) {
                id = entries.size();
                entries.add(state);
                idOf.put(state, id);
                if (idOf.size() == 1 || random.nextInt(3) == 0) {
                    secondIdOf.put(state, entries.size());
                    entries.add(state);
                }
            }
            Integer second = secondIdOf.get(state);
            ids[i] = second != null && random.nextBoolean() ? second : id;
        }
        int bits = Math.max(4, net.minecraft.util.Mth.ceillog2(entries.size()));
        long[] data = new net.minecraft.util.SimpleBitStorage(bits, 4096, ids).getRaw();
        // 1.21.1 line: unpack is private and the packed form has no width of its own (the
        // reader takes it from the count of entries, which gives these same bits), so this
        // is the section tag a chunk file would hold, read by the codec.
        var palette = new net.minecraft.nbt.ListTag();
        for (BlockState entry : entries) {
            palette.add(BlockState.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, entry).getOrThrow());
        }
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.put("palette", palette);
        tag.putLongArray("data", data);
        return dev.vox.lss.testutil.TestPalettedContainers.blockStatesContainerCodec()
                .parse(net.minecraft.nbt.NbtOps.INSTANCE, tag).getOrThrow();
    }

    /** A rebuilt section as the serve paths write it: no section is built, the counts
     *  that lead it are the mask's own. */
    private static byte[] maskedBytes(XrayMaskFilter.Masked masked, LevelChunkSection source) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            masked.write(buf, source.getBiomes());
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    /** The container's first bytes on the wire: how many bits a cell takes, and (up to 8
     *  bits) how many entries its palette lists. 1.21.1 line: this game has neither
     *  {@code bitsPerEntry()} nor {@code forEachInPalette}, and what a container writes
     *  says both. */
    private static int[] widthAndEntries(PalettedContainer<BlockState> states) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            states.write(buf);
            int bits = buf.readByte();
            // No bits: one state. Up to 8: the palette, led by its length. More: the
            // global palette, which lists nothing.
            return new int[] {bits, bits == 0 ? 1 : bits <= 8 ? buf.readVarInt() : 0};
        } finally {
            buf.release();
        }
    }

    private static int bitsOf(PalettedContainer<BlockState> states) {
        return widthAndEntries(states)[0];
    }

    private static int entriesOf(PalettedContainer<BlockState> states) {
        return widthAndEntries(states)[1];
    }

    /**
     * The mask reads a section's storage in bulk and writes most of the result straight
     * into the fresh container's (see {@code maskedStates}): long by long for a storage of
     * 4 bits a cell, id by id up to 8 bits, and through {@code get} and {@code set} only
     * for a global palette. All three must give, byte for byte, what the cell-by-cell
     * way gives, and that must be what writing every cell gives ({@code referenceMask}).
     *
     * <p>What decides the bytes, and so what the sections here vary: how many states the
     * result has (the palette changes form after 1, 16, 32, 64, 128 and 256, and from 17
     * on vanilla renumbers it from the cells each time, so the place of the replacement
     * among the entries depends on where its first cell is); the form of the source's
     * palette, which stale entries widen (written block by block, as read from disk, with
     * a state listed twice, global); where each state first occurs (noise, runs, layers,
     * a dominant state that starts late); and the cutoff.
     */
    @Test
    void bulkMaskMatchesTheCellByCellMask() {
        var pool = widePool();
        String[] hiddenIds = {"diamond_ore", "deepslate_diamond_ore", "iron_ore", "gold_ore", "redstone_ore",
                "emerald_ore", "chest"};
        var hiddenAnywhere = mask(2048, hiddenIds);
        var hiddenStates = pool.stream().filter(hiddenAnywhere::contains).toList();
        int[] wanted = {1, 2, 3, 5, 9, 15, 16, 17, 18, 24, 31, 32, 33, 34, 50, 63, 64, 65, 66, 100, 127, 128, 129,
                130, 200, 255, 256, 257, 258, 300, 420};
        int[] rebuiltBySourceBits = new int[33];
        int[] rebuiltByResultBits = new int[33];
        int rebuilt = 0, doubled = 0;
        for (int round = 0; round < 3720; round++) {
            var random = new java.util.Random(0xB01DL * 131 + round);
            // The states: so many different ones, most rounds with hidden ones among them.
            int want = wanted[round % wanted.length];
            var chosen = new java.util.ArrayList<BlockState>();
            var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<BlockState, Boolean>());
            if (random.nextInt(8) != 0) {
                for (int i = 1 + random.nextInt(3); i > 0 && chosen.size() < want; i--) {
                    BlockState state = hiddenStates.get(random.nextInt(hiddenStates.size()));
                    if (seen.add(state)) chosen.add(state);
                }
            }
            // Small palettes from the first 17 (terrain, air, fluid, ores), so that they
            // look like sections and are not all note blocks.
            var candidates = new java.util.ArrayList<BlockState>(want <= 12 ? pool.subList(0, 17) : pool);
            java.util.Collections.shuffle(candidates, random);
            for (int i = 0; chosen.size() < want && i < candidates.size(); i++) {
                if (seen.add(candidates.get(i))) chosen.add(candidates.get(i));
            }
            java.util.Collections.shuffle(chosen, random);

            // The cells.
            BlockState[] cells = new BlockState[4096];
            BlockState dominant = chosen.get(0);
            int layout = random.nextInt(5);
            int dominantShare = random.nextInt(3) == 0 ? 0 : 40 + random.nextInt(59);
            int lateStart = layout == 3 ? random.nextInt(4096) : 0;
            BlockState run = dominant;
            int runLeft = 0;
            for (int i = 0; i < 4096; i++) {
                BlockState any = chosen.get(random.nextInt(chosen.size()));
                cells[i] = switch (layout) {
                    // Noise.
                    case 0 -> random.nextInt(100) < dominantShare ? dominant : any;
                    // Runs, some of them longs of one state.
                    case 1 -> {
                        if (runLeft-- <= 0) {
                            run = random.nextInt(100) < dominantShare ? dominant : any;
                            runLeft = random.nextInt(random.nextBoolean() ? 6 : 70);
                        }
                        yield run;
                    }
                    // Rows of 16 or layers of 256, the states in turn: late first cells.
                    case 2 -> chosen.get((i >> (want > 16 ? 4 : 8)) % chosen.size());
                    // A dominant state that starts late.
                    case 3 -> i >= lateStart && random.nextInt(100) < 90 ? dominant
                            : chosen.size() > 1 ? chosen.get(1 + random.nextInt(chosen.size() - 1)) : dominant;
                    // One state nearly everywhere.
                    default -> dominant;
                };
            }
            // Every state somewhere, so that the count is the one asked for.
            if (layout != 2) {
                for (BlockState state : chosen) cells[random.nextInt(4096)] = state;
            }

            // The source container.
            var stale = new java.util.ArrayList<BlockState>();
            if (random.nextInt(4) == 0) {
                stale.add(Blocks.EMERALD_ORE.defaultBlockState());
                for (int i = random.nextInt(random.nextBoolean() ? 4 : 300); i > 0; i--) {
                    stale.add(pool.get(random.nextInt(pool.size())));
                }
            }
            int form = round % 4;
            PalettedContainer<BlockState> states = written(cells, stale);
            if (form == 2) states = reread(states);
            if (form == 3) states = withDoubledEntries(cells, random);
            var section = new LevelChunkSection(states, dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(FACTORY));

            int sectionY = random.nextInt(8) - 4;
            int cutoff = switch (random.nextInt(6)) {
                case 0, 1 -> 2048;
                case 2 -> (sectionY << 4) + 16;
                case 3 -> sectionY << 4;
                default -> (sectionY << 4) + 1 + random.nextInt(15);
            };
            var mask = cutoff == 2048 ? hiddenAnywhere : mask(cutoff, hiddenIds);
            var kind = FallbackKind.values()[random.nextInt(FallbackKind.values().length)];
            String what = "round " + round + " (" + chosen.size() + " states, layout " + layout + ", form " + form
                    + ", source " + bitsOf(states) + " bits and " + entriesOf(states) + " entries, sectionY "
                    + sectionY + ", cutoff " + cutoff + ", " + kind + ")";

            int[] replaced = new int[1];
            int[] expectedReplaced = new int[1];
            var actual = XrayMaskFilter.mask(section, sectionY, mask, kind, FACTORY, replaced);
            var expected = XrayMaskFilter.maskCellByCell(section, sectionY, mask, kind, FACTORY, expectedReplaced);
            assertEquals(expected != section, actual != section, what + ": whether the section is rebuilt");
            // What serves: the masked states under the counts the mask made of them.
            var served = XrayMaskFilter.maskStates(section.getStates(), section.hasOnlyAir(), sectionY, mask, kind,
                    FACTORY);
            assertEquals(actual != section, served != null, what + ": whether the states are rebuilt");
            if (actual == section) continue;
            rebuilt++;
            byte[] actualBytes = sectionBytes(actual);
            assertArrayEquals(actualBytes, maskedBytes(served, section), what + ": the mask's own counts are"
                    + " not the section constructor's");
            assertEquals(actualBytes.length, served.serializedSize(section.getBiomes()), what + ": size");
            assertEquals(replaced[0], served.replacedCells(), what + ": replaced cells, as served");
            rebuiltBySourceBits[bitsOf(states)]++;
            rebuiltByResultBits[bitsOf(actual.getStates())]++;
            assertArrayEquals(sectionBytes(expected), sectionBytes(actual), what + ": masked bytes");
            assertEquals(expectedReplaced[0], replaced[0], what + ": replaced cells");
            if (form == 3) {
                // The reference counts per palette entry, so a state listed twice is two
                // smaller ones to it and its replacement may be another: no judge here.
                doubled++;
                continue;
            }
            int[] referenceReplaced = new int[1];
            var reference = referenceMask(section, sectionY, mask, kind, referenceReplaced);
            assertArrayEquals(sectionBytes(reference), sectionBytes(actual), what + ": against writing every cell");
            assertEquals(referenceReplaced[0], replaced[0], what + ": replaced cells, against writing every cell");
        }
        // Every way in, and every form out, many times over.
        assertTrue(rebuilt > 2500, "the rounds must mostly exercise the mask, rebuilt " + rebuilt);
        assertTrue(doubled > 400, "sections with a state listed twice, rebuilt " + doubled);
        for (int bits : new int[] {4, 5, 6, 7, 8}) {
            assertTrue(rebuiltBySourceBits[bits] > 100, "sources of " + bits + " bits, rebuilt "
                    + rebuiltBySourceBits[bits]);
            assertTrue(rebuiltByResultBits[bits] > 100, "results of " + bits + " bits: "
                    + rebuiltByResultBits[bits]);
        }
        assertTrue(rebuiltBySourceBits[0] > 10, "sources of one state, rebuilt " + rebuiltBySourceBits[0]);
        assertTrue(rebuiltByResultBits[0] > 10, "results of one state: " + rebuiltByResultBits[0]);
        int global = net.minecraft.util.Mth.ceillog2(Block.BLOCK_STATE_REGISTRY.size());
        assertTrue(rebuiltBySourceBits[global] > 100, "sources with the global palette, rebuilt "
                + rebuiltBySourceBits[global]);
        assertTrue(rebuiltByResultBits[global] > 100, "results with the global palette: "
                + rebuiltByResultBits[global]);
    }

    /**
     * The one case where a source of 4 bits a cell gives a result of 5: all 16 entries
     * in use and kept, and a replacement that is none of them (nothing in the section is
     * a candidate, so it is the dimension's filler). The long-by-long way cannot write
     * that and must hand over, and the 17th state makes vanilla renumber the palette.
     */
    @Test
    void sixteenKeptStatesAndAFillerReplacement() {
        var chest = Blocks.CHEST.getStateDefinition().getPossibleStates();
        var cells = new BlockState[4096];
        BlockState[] airs = {Blocks.AIR.defaultBlockState(), Blocks.CAVE_AIR.defaultBlockState(),
                Blocks.VOID_AIR.defaultBlockState()};
        for (int i = 0; i < 4096; i++) {
            // Air below, 13 chest states above the cutoff: hidden, and kept.
            cells[i] = i < 8 << 8 ? airs[(i >> 4) % 3] : chest.get((i >> 3) % 13);
        }
        for (boolean fromDisk : new boolean[] {false, true}) {
            var states = written(cells, List.of());
            if (fromDisk) states = reread(states);
            assertEquals(4, bitsOf(states));
            assertEquals(16, entriesOf(states));
            var section = new LevelChunkSection(states, dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(FACTORY));
            // sectionY 0, cutoff 4: the chests (y 8 and up) stay, and there is one ore
            // under the cutoff in the second round.
            for (boolean oreBelow : new boolean[] {false, true}) {
                if (oreBelow) section.setBlockState(5, 1, 5, chest.get(0));
                var mask = mask(4, "chest");
                int[] replaced = new int[1];
                int[] referenceReplaced = new int[1];
                var actual = XrayMaskFilter.mask(section, 0, mask, FallbackKind.OVERWORLD, FACTORY, replaced);
                var reference = referenceMask(section, 0, mask, FallbackKind.OVERWORLD, referenceReplaced);
                assertNotSame(section, actual);
                assertEquals(5, bitsOf(actual.getStates()), "16 kept states and the filler: 17");
                assertEquals(17, entriesOf(actual.getStates()));
                assertArrayEquals(sectionBytes(reference), sectionBytes(actual),
                        "masked bytes (from disk " + fromDisk + ", ore below " + oreBelow + ")");
                assertEquals(oreBelow ? 1 : 0, replaced[0]);
                assertEquals(referenceReplaced[0], replaced[0]);
            }
        }
    }

    /**
     * The widest handover: a source of 8 bits a cell with all 256 entries in use and kept,
     * and a replacement that is none of them. The 257th state takes vanilla to the global
     * palette, where a cell holds a registry id: the cells already stored must be written
     * again at that width, and the replacement learned again as its registry id. The random
     * test cannot reach this (its state pool never fills 256 entries with air as the only
     * thing that is not hidden; its global results all come from global sources, which the
     * cell-by-cell way serves), so it stands here (review, 2026-12-18).
     */
    @Test
    void twoHundredFiftySixKeptStatesAndAFillerReplacement() {
        var notes = Blocks.NOTE_BLOCK.getStateDefinition().getPossibleStates();
        assertTrue(notes.size() >= 253, "premise: enough states of one hidden block");
        var cells = new BlockState[4096];
        BlockState[] airs = {Blocks.AIR.defaultBlockState(), Blocks.CAVE_AIR.defaultBlockState(),
                Blocks.VOID_AIR.defaultBlockState()};
        for (int i = 0; i < 4096; i++) {
            // Air below, 253 note-block states above the cutoff: hidden, and kept.
            cells[i] = i < 4 << 8 ? airs[(i >> 4) % 3] : notes.get((i >> 3) % 253);
        }
        for (boolean fromDisk : new boolean[] {false, true}) {
            var states = written(cells, List.of());
            if (fromDisk) states = reread(states);
            assertEquals(8, bitsOf(states));
            assertEquals(256, entriesOf(states));
            var section = new LevelChunkSection(states, dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(FACTORY));
            // sectionY 0, cutoff 4: the note blocks (y 4 and up) stay, and there is one of
            // them under the cutoff in the second round.
            for (boolean hiddenBelow : new boolean[] {false, true}) {
                if (hiddenBelow) section.setBlockState(5, 1, 5, notes.get(0));
                var mask = mask(4, "note_block");
                int[] replaced = new int[1];
                int[] referenceReplaced = new int[1];
                var actual = XrayMaskFilter.mask(section, 0, mask, FallbackKind.OVERWORLD, FACTORY, replaced);
                var reference = referenceMask(section, 0, mask, FallbackKind.OVERWORLD, referenceReplaced);
                assertNotSame(section, actual);
                assertTrue(bitsOf(actual.getStates()) > 8,
                        "256 kept states and the filler: 257, past the widest palette (" + bitsOf(actual.getStates()) + " bits)");
                assertEquals(bitsOf(reference.getStates()), bitsOf(actual.getStates()));
                assertArrayEquals(sectionBytes(reference), sectionBytes(actual),
                        "masked bytes (from disk " + fromDisk + ", hidden below " + hiddenBelow + ")");
                assertEquals(hiddenBelow ? 1 : 0, replaced[0]);
                assertEquals(referenceReplaced[0], replaced[0]);
                // And through the way the serve paths take: the states and the two counts.
                var served = XrayMaskFilter.maskStates(section.getStates(), section.hasOnlyAir(), 0, mask, FallbackKind.OVERWORLD, FACTORY);
                assertNotNull(served);
                var rebuilt = new LevelChunkSection(served.states(), dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(FACTORY));
                assertArrayEquals(sectionBytes(reference), sectionBytes(rebuilt));
            }
        }
    }

    /**
     * The serve paths build no section out of the masked states, so nothing counts the
     * blocks and the fluids for the header that leads a section on the wire: the mask
     * hands the two counts over ({@code Masked}). They must be the counts of the MASKED
     * states, as {@code LevelChunkSection}'s constructor makes them, and here as counted
     * cell by cell. The shapes are those where a count goes wrong if it is the source's,
     * adjusted: a hidden block that holds water (its fluid goes with it), a replacement
     * that is a fluid (one comes with every replaced cell), both under a cutoff through
     * the section, and a global palette, whose counts come another way.
     */
    @Test
    void maskedCountsAreTheSectionConstructors() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState wetChest = Blocks.CHEST.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
        BlockState dryChest = Blocks.CHEST.defaultBlockState();
        BlockState ore = Blocks.DIAMOND_ORE.defaultBlockState();
        var many = Blocks.NOTE_BLOCK.getStateDefinition().getPossibleStates();
        record Case(String name, BlockState[] cells, int sectionY, int cutoff, int nonEmpty, int fluid, int replaced) {}
        var cases = new java.util.ArrayList<Case>();
        {
            // Stone, 64 waterlogged chests, 64 dry ones, a layer of air, a layer of water.
            var cells = new BlockState[4096];
            for (int i = 0; i < 4096; i++) {
                cells[i] = i < 64 ? wetChest : i < 128 ? dryChest : i >= 15 << 8 ? Blocks.AIR.defaultBlockState()
                        : i >= 14 << 8 ? water : stone;
            }
            cases.add(new Case("a waterlogged hidden block", cells, 0, 2048, 4096 - 256, 256, 128));
            // The same under a cutoff at y 0 of a section at 0: one layer is under it, and
            // both kinds of chest are wholly in that layer.
            cases.add(new Case("the same, cutoff after one layer", cells, 0, 1, 4096 - 256, 256, 128));
        }
        {
            // Water with ores in it: the replacement is water.
            var cells = new BlockState[4096];
            for (int i = 0; i < 4096; i++) cells[i] = i % 9 == 0 ? ore : i % 50 == 1 ? stone : water;
            int ores = 0, stones = 0;
            for (BlockState cell : cells) {
                if (cell == ore) ores++;
                if (cell == stone) stones++;
            }
            cases.add(new Case("a replacement that is a fluid", cells, 1, 2048, 4096, 4096 - stones, ores));
            // Cutoff 24 in the section from 16: 8 layers masked, the ores above it stay.
            int oresBelow = 0;
            for (int i = 0; i < 8 << 8; i++) {
                if (cells[i] == ore) oresBelow++;
            }
            cases.add(new Case("the same, cutoff through the section", cells, 1, 24, 4096,
                    4096 - stones - (ores - oresBelow), oresBelow));
        }
        {
            // More than 256 states (a global palette), with waterlogged chests and water.
            var cells = new BlockState[4096];
            for (int i = 0; i < 4096; i++) {
                cells[i] = i < 300 ? many.get(i) : i < 400 ? wetChest : i < 500 ? water : stone;
            }
            cases.add(new Case("a global palette", cells, 0, 2048, 4096, 100, 100));
        }
        var mask2048 = mask(2048, "chest", "diamond_ore");
        for (Case c : cases) {
            for (boolean fromDisk : new boolean[] {false, true}) {
                String what = c.name() + (fromDisk ? ", as read from disk" : ", as written");
                var states = written(c.cells(), List.of());
                if (fromDisk) states = reread(states);
                var section = new LevelChunkSection(states, dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(FACTORY));
                var mask = c.cutoff() == 2048 ? mask2048 : mask(c.cutoff(), "chest", "diamond_ore");
                var served = XrayMaskFilter.maskStates(states, section.hasOnlyAir(), c.sectionY(), mask,
                        FallbackKind.OVERWORLD, FACTORY);
                assertNotNull(served, what);
                // Counted here, cell by cell, by the rule of the section's own count.
                int nonEmpty = 0, fluid = 0;
                for (int i = 0; i < 4096; i++) {
                    BlockState state = served.states().get(i & 15, i >> 8, (i >> 4) & 15);
                    if (state.isAir()) continue;
                    nonEmpty++;
                    if (!state.getFluidState().isEmpty()) fluid++;
                }
                assertEquals(nonEmpty, served.nonEmptyCount(), what + ": blocks");
                assertEquals(fluid, served.fluidCount(), what + ": fluids");
                assertEquals(c.nonEmpty(), served.nonEmptyCount(), what + ": blocks, as the case says");
                assertEquals(c.fluid(), served.fluidCount(), what + ": fluids, as the case says");
                assertEquals(c.replaced(), served.replacedCells(), what + ": replaced cells");
                var built = XrayMaskFilter.mask(section, c.sectionY(), mask, FallbackKind.OVERWORLD, FACTORY);
                assertArrayEquals(sectionBytes(built), maskedBytes(served, section), what + ": against a section"
                        + " built of the masked states");
            }
        }
    }

    private static final String GOLDEN_DIR = "src/test/resources/nbt-corpus";

    private static boolean regenGoldens() {
        return Boolean.getBoolean("lss.regenGoldens")
                || "true".equalsIgnoreCase(System.getenv("LSS_REGEN_GOLDENS"));
    }

    private static Path goldenPath(String name) {
        Path dir = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 5 && dir != null; depth++, dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("src/test/java/dev/vox/lss"))) {
                return dir.resolve(GOLDEN_DIR).resolve(name + ".bin");
            }
            Path nested = dir.resolve("fabric");
            if (Files.isDirectory(nested.resolve("src/test/java/dev/vox/lss"))) {
                return nested.resolve(GOLDEN_DIR).resolve(name + ".bin");
            }
        }
        throw new IllegalStateException("cannot locate the fabric module source tree from "
                + Path.of("").toAbsolutePath() + " — the golden corpus reads/writes src/test/resources");
    }

    private static void assertMatchesV20Golden(String name, byte[] wire) throws IOException {
        Path golden = goldenPath(name).getParent().getParent()
                .resolve("v20-corpus").resolve(name + ".bin");
        if (regenGoldens()) {
            Files.createDirectories(golden.getParent());
            Files.write(golden, wire);
            return;  // the NATIVE golden's regen fail() below carries the re-run notice
        }
        if (!Files.exists(golden)) {
            fail("missing v20 golden " + golden + " — regenerate with the goldens flag");
        }
        byte[] expected = Files.readAllBytes(golden);
        if (java.util.Arrays.mismatch(expected, wire) != -1) {
            fail("v20 masked golden drifted at byte "
                    + java.util.Arrays.mismatch(expected, wire));
        }
    }

    private static void assertMatchesGolden(String name, byte[] wire) throws IOException {
        Path golden = goldenPath(name);
        if (regenGoldens()) {
            Files.createDirectories(golden.getParent());
            Files.write(golden, wire);
            fail("goldens regenerated (" + golden + "), re-run without -Dlss.regenGoldens=true and commit the fixture");
        }
        if (!Files.exists(golden)) {
            fail("missing golden fixture " + golden + " — goldens are never authored by hand: run this test"
                    + " with -Dlss.regenGoldens=true on the test JVM (or env LSS_REGEN_GOLDENS=true with"
                    + " --no-daemon), then re-run without the flag and commit the written file");
        }
        byte[] expected = Files.readAllBytes(golden);
        int mismatch = Arrays.mismatch(expected, wire);
        if (mismatch != -1) {
            fail(name + ": wire bytes diverge from the committed golden at index " + mismatch
                    + " (golden " + expected.length + " B, actual " + wire.length + " B). If intentional,"
                    + " regenerate with -Dlss.regenGoldens=true on BOTH the fabric and paper modules and"
                    + " verify the two fixture copies still byte-match.");
        }
    }
}
