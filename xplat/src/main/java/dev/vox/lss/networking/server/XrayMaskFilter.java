package dev.vox.lss.networking.server;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.XrayMaskPolicy.FallbackKind;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.Collection;

/**
 * LOD x-ray masking (docs/planning/antixray-compat-design.md §3): blanket replacement of
 * hidden block states in a section BEFORE it is serialized — no exposure analysis, no
 * reveal-on-approach (LODs render beyond view distance; near terrain is the real anti-xray
 * system's job). Twin of {@code PaperXrayMaskFilter} — keep the two byte-for-byte
 * behavior-identical; the shared golden fixture ({@code nbt-corpus/xray-masked.bin}, diffed
 * cross-module by the corpus parity test) pins it.
 *
 * <p>Determinism contract: the same section CONTENT must mask to the same bytes on every
 * path (live copy vs NBT-parsed — DirtyContentFilter hashes and live-vs-disk byte parity
 * both depend on it), so replacement selection never depends on palette iteration order.
 */
public final class XrayMaskFilter {
    private XrayMaskFilter() {}

    /**
     * The resolved mask: one boolean per global block-state id (AntiXray's own
     * representation — O(1), no equality subtleties) plus the effective max-block-height.
     * Immutable after construction; resolved once per config load / detection pass and
     * shared across serializing threads.
     */
    public static final class MaskSet {
        private final boolean[] hiddenByStateId;
        private final int maxBlockHeight;
        private final int resolvedBlocks;
        private final long fingerprint;

        private MaskSet(boolean[] hiddenByStateId, int maxBlockHeight, int resolvedBlocks,
                        Collection<String> hiddenIdentities) {
            this.hiddenByStateId = hiddenByStateId;
            this.maxBlockHeight = maxBlockHeight;
            this.resolvedBlocks = resolvedBlocks;
            this.fingerprint = dev.vox.lss.common.XrayMaskPolicy
                    .maskContentFingerprint(hiddenIdentities, maxBlockHeight);
        }

        /** Resolves block ids (bare or namespaced) to ALL their states. Unknown ids warn + skip. */
        public static MaskSet resolve(Collection<String> blockIds, int maxBlockHeight) {
            boolean[] hidden = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
            var identities = new java.util.ArrayList<String>();
            int resolved = 0;
            for (String id : blockIds) {
                if (id == null || id.isBlank()) {
                    // GSON deserializes ["iron_ore", null] verbatim and ResourceLocation.tryParse
                    // NPEs on null — masking must be throw-free by construction: a throw
                    // here escapes into serve choke points whose ladders turn it into
                    // session-permanent NOT_GENERATED (generation) or tick aborts (probe).
                    LSSLogger.warn("xrayHiddenBlocks: null/blank entry — skipped");
                    continue;
                }
                ResourceLocation rl = ResourceLocation.tryParse(id);
                if (rl == null || !BuiltInRegistries.BLOCK.containsKey(rl)) {
                    LSSLogger.warn("xrayHiddenBlocks: unknown block id '" + id + "' — skipped");
                    continue;
                }
                Block block = BuiltInRegistries.BLOCK.get(rl); // 1.21.1 line: get() is the defaulted lookup
                if (block.defaultBlockState().isAir()) {
                    // Hiding air would FILL caves with the replacement and desync the
                    // section count headers — the never-air invariant is load-bearing.
                    LSSLogger.warn("xrayHiddenBlocks: '" + id + "' is an air block and cannot be hidden — skipped");
                    continue;
                }
                for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                    int sid = Block.BLOCK_STATE_REGISTRY.getId(state);
                    if (sid >= 0 && sid < hidden.length && !hidden[sid]) {
                        hidden[sid] = true;
                        identities.add(String.valueOf(state));
                    }
                }
                resolved++;
            }
            return new MaskSet(hidden, maxBlockHeight, resolved, identities);
        }

        /** Engine-adoption factory: the detected anti-xray engine's own hidden STATES
         *  (already block/tag-expanded — no id parsing, no warnings). Air states are
         *  dropped for the same never-air invariant as the id path. */
        public static MaskSet fromStates(Collection<BlockState> states, int maxBlockHeight) {
            boolean[] hidden = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
            var identities = new java.util.ArrayList<String>();
            int resolved = 0;
            for (BlockState state : states) {
                if (state == null || state.isAir()) continue;
                int sid = Block.BLOCK_STATE_REGISTRY.getId(state);
                if (sid >= 0 && sid < hidden.length && !hidden[sid]) {
                    hidden[sid] = true;
                    identities.add(String.valueOf(state));
                    resolved++;
                }
            }
            return new MaskSet(hidden, maxBlockHeight, resolved, identities);
        }

        public boolean contains(BlockState state) {
            int sid = Block.BLOCK_STATE_REGISTRY.getId(state);
            return sid >= 0 && sid < this.hiddenByStateId.length && this.hiddenByStateId[sid];
        }

        /** Id-level twin of {@link #contains} for the transcoder's palette pre-gate —
         *  the descriptor pass holds global state ids, not {@code BlockState} objects.
         *  Same array, same answer: the two can never disagree. */
        public boolean containsId(int stateId) {
            return stateId >= 0 && stateId < this.hiddenByStateId.length && this.hiddenByStateId[stateId];
        }

        /** True when no block id resolved — masking no-ops rather than serving a false sense of cover. */
        public boolean isEmpty() {
            return this.resolvedBlocks == 0;
        }

        public int maxBlockHeight() {
            return this.maxBlockHeight;
        }

        /** Stable fingerprint of the mask SEMANTICS (hidden-state IDENTITIES + cutoff)
         *  — the LOD store's per-dimension staleness key (plan §1: deposited bytes are
         *  post-mask; a mask change must drop the dimension's rows). Computed at
         *  construction via {@code XrayMaskPolicy.maskContentFingerprint} over sorted
         *  identity strings: permutation-STABLE (v0.13.1 — the old id-indexed array
         *  hash flipped on every VisualWorkbench-class registry shuffle and re-dropped
         *  every masked dimension each boot), while any real semantic change still
         *  flips it. Accepted residual: {@code chooseReplacement} breaks exact ties
         *  on the global state id, so a KEPT masked row built under one boot's
         *  ordering can differ from a fresh serve's filler pick — cosmetic (both
         *  candidates are real non-hidden states), healed by the next re-serve. */
        public long fingerprint() {
            return this.fingerprint;
        }
    }

    /**
     * Both serve paths (live copy and NBT-parsed): returns the section itself when
     * untouched, or a REBUILT masked section. The source section is NEVER mutated (live
     * chunks keep real terrain; parsed sections are simply abandoned). Call on whatever
     * thread legally serializes the section.
     *
     * <p>The rebuild is the point (review 2026-07-27): {@code PalettedContainer.set} never
     * prunes the palette and {@code write()} ships the palette verbatim, so an in-place
     * mask still LISTED every hidden ore the section no longer contains — a
     * section-resolution ore-presence oracle across the whole LOD radius. Masking into a
     * container seeded with the REPLACEMENT builds a palette of only referenced states
     * plus that never-secret seed — {@code recreate()} was not enough: it seeds the fresh
     * container with the SOURCE's palette entry 0 (the block at local (0,0,0) for any
     * disk-order palette), which survives unreferenced, so a hidden corner block still
     * shipped its id (final review 2026-07-27). The factory supplies the section-states
     * strategy; the section ctor recalculates the count headers from the masked states,
     * which keeps live-vs-disk byte parity (both paths share this exact construction).
     */
    public static LevelChunkSection mask(LevelChunkSection section, int sectionY, MaskSet mask, FallbackKind kind,
                                          Registry<Biome> factory) {
        return mask(section, sectionY, mask, kind, factory, new int[1]);
    }

    /**
     * As above, reporting how many cells were actually REPLACED in {@code replacedCellsOut[0]}.
     * The palette-only pre-gate ({@code maybeHas}) fires on STALE entries too — live
     * containers never prune, so a mined-out section keeps listing its ore forever — and the
     * rebuild must still run for those (shipping the stale palette is the section-resolution
     * ore-presence oracle the rebuild exists to prune), but the {@code masked_sections}
     * diagnostic must not count them: zero cells changed. Accepted residual: the rebuilt
     * live bytes still differ from the disk twin's vanilla-pruned palette ordering for such
     * sections (one spurious re-serve per save; DirtyContentFilter is fail-open).
     */
    public static LevelChunkSection mask(LevelChunkSection section, int sectionY, MaskSet mask, FallbackKind kind,
                                          Registry<Biome> factory, int[] replacedCellsOut) {
        if (!needsMasking(section, sectionY, mask)) return section;
        PalettedContainer<BlockState> masked = maskedStates(section.getStates(), sectionY, mask, kind, factory,
                replacedCellsOut);
        // The biome container is reused by REFERENCE (read-only here); only states
        // differ. Construction + the mutable-narrow live in the S2 seam.
        return dev.vox.lss.platform.SectionConstruction.withStates(
                masked, dev.vox.lss.platform.SectionConstruction.biomes(section));
    }

    /**
     * What {@link #maskedStates} keeps per thread: the section's 4096 states, read out
     * once, and how often each occurs. The threads are whichever serialize sections (the
     * server thread, Folia region threads, the disk readers). {@code busy} guards
     * re-entry on one thread, which nothing does today: an inner call would get its own.
     */
    private static final class Scratch {
        final BlockState[] cells = new BlockState[4096];
        final it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<BlockState> counts =
                new it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<>();
        boolean busy;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Reads the source container and returns a fresh replacement-seeded container with
     *  same-or-replacement in every cell, whose palette ends minimal — never the source's
     *  entry-0 seed that {@code recreate()} would smuggle in. */
    private static PalettedContainer<BlockState> maskedStates(PalettedContainer<BlockState> states,
                                                              int sectionY, MaskSet mask, FallbackKind kind,
                                                              Registry<Biome> factory,
                                                              int[] replacedCellsOut) {
        Scratch scratch = SCRATCH.get();
        if (scratch.busy) scratch = new Scratch();
        scratch.busy = true;
        try {
            return maskedStates(states, sectionY, mask, kind, factory, replacedCellsOut, scratch);
        } finally {
            scratch.busy = false;
        }
    }

    /**
     * The result is, bit for bit, what writing all 4096 cells into the fresh container
     * one by one gives (the golden fixture and {@code maskMatchesTheCellByCellReference}
     * hold it to that); the work is not. Masking is most of what a column costs on a
     * server that masks (#455), so each cell is read once, "is it hidden" is asked once
     * per run of equal states and not once per cell (a registry lookup each), the tally
     * for the replacement comes from the same read, and a cell that ends up holding the
     * replacement is not written: the fresh container starts out full of it, and writing
     * a value into a cell that already holds it changes neither palette nor storage. In
     * a section of stone with ores that is nine cells in ten.
     *
     * <p>One difference in the choice of replacement, on data vanilla does not produce:
     * a palette that lists the same state twice. The first version took the counts per
     * palette entry and so saw that state as two smaller ones; this one counts per state.
     */
    private static PalettedContainer<BlockState> maskedStates(PalettedContainer<BlockState> states,
                                                              int sectionY, MaskSet mask, FallbackKind kind,
                                                              Registry<Biome> factory,
                                                              int[] replacedCellsOut, Scratch scratch) {
        BlockState[] cells = scratch.cells;
        var counts = scratch.counts;
        counts.clear();
        BlockState run = null;
        int runLength = 0;
        int i = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = states.get(x, y, z);
                    cells[i++] = state;
                    if (state == run) {
                        runLength++;
                    } else {
                        if (runLength > 0) counts.addTo(run, runLength);
                        run = state;
                        runLength = 1;
                    }
                }
            }
        }
        counts.addTo(run, runLength);

        BlockState replacement = chooseReplacement(counts, sectionY, mask, kind);
        // 1.21.1 line: no PalettedContainerFactory — the (IdMap, T, Strategy) ctor with the
        // block-state registry + SECTION_STATES is this MC's exact equivalent (the seam's
        // Registry<Biome> handle is unused here; the signature stays twin-aligned).
        PalettedContainer<BlockState> fresh =
                new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, replacement,
                        PalettedContainer.Strategy.SECTION_STATES);
        int bottomY = sectionY << 4;
        // A section STRADDLING the cutoff keeps cells at/above it real — vanilla packets
        // already reveal them, masking would only mismatch near terrain.
        int yLimit = Math.min(16, mask.maxBlockHeight - bottomY);
        // Cells are indexed y-major (the order of the loop above), so the cells under
        // the cutoff are the first yLimit layers.
        int cellsUnderCutoff = yLimit << 8;
        int replaced = 0;
        BlockState last = null;
        boolean lastHidden = false;
        for (i = 0; i < 4096; i++) {
            BlockState state = cells[i];
            if (state != last) {
                last = state;
                lastHidden = mask.contains(state);
            }
            if (lastHidden && i < cellsUnderCutoff) {
                replaced++;
                continue;
            }
            if (state == replacement) continue;
            fresh.set(i & 15, i >> 8, (i >> 4) & 15, state);
        }
        replacedCellsOut[0] = replaced;
        return fresh;
    }

    private static boolean needsMasking(LevelChunkSection section, int sectionY, MaskSet mask) {
        if (mask == null || mask.isEmpty()) return false;
        // Step 0, the height gate: a section entirely at/above the cutoff skips even the
        // palette scan (with the default 64 that is every section from sectionY 4 up).
        if ((sectionY << 4) >= mask.maxBlockHeight) return false;
        if (section.hasOnlyAir()) return false;
        // Step 1: palette-only scan — ore-free sections pay nothing further.
        return section.getStates().maybeHas(mask::contains);
    }

    /**
     * The replacement is the section's dominant non-hidden, non-air state (adapts to
     * deepslate/nether/modded terrain with zero config), falling back to a dimension-flavored
     * filler. NEVER air — nonEmptyBlockCount stays honest and the all-air sentinel path is
     * never entered by masking. Ties break on the lowest global state id, NOT palette order:
     * live and NBT-parsed palettes order entries differently for identical content.
     */
    private static BlockState chooseReplacement(
            it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<BlockState> counts, int sectionY,
            MaskSet mask, FallbackKind kind) {
        BlockState best = null;
        int bestCount = 0;
        int bestId = 0;
        for (var entry : counts.reference2IntEntrySet()) {
            BlockState state = entry.getKey();
            int n = entry.getIntValue();
            if (state.isAir() || mask.contains(state)) continue;
            int id = Block.BLOCK_STATE_REGISTRY.getId(state);
            if (best == null || n > bestCount || (n == bestCount && id < bestId)) {
                best = state;
                bestCount = n;
                bestId = id;
            }
        }
        if (best != null) return best;
        return switch (kind) {
            case NETHER -> Blocks.NETHERRACK.defaultBlockState();
            case END -> Blocks.END_STONE.defaultBlockState();
            case OVERWORLD -> sectionY < 0
                    ? Blocks.DEEPSLATE.defaultBlockState()
                    : Blocks.STONE.defaultBlockState();
        };
    }
}
