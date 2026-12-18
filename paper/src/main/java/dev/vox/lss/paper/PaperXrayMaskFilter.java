package dev.vox.lss.paper;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.XrayMaskPolicy.FallbackKind;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.Collection;

/**
 * LOD x-ray masking (docs/planning/antixray-compat-design.md §3): blanket replacement of
 * hidden block states in a section BEFORE it is serialized — no exposure analysis, no
 * reveal-on-approach (LODs render beyond view distance; near terrain is the real anti-xray
 * system's job). Twin of the Fabric {@code XrayMaskFilter} — keep the two byte-for-byte
 * behavior-identical; the shared golden fixture ({@code nbt-corpus/xray-masked.bin}, diffed
 * cross-module by the corpus parity test) pins it.
 *
 * <p>Determinism contract: the same section CONTENT must mask to the same bytes on every
 * path (live copy vs NBT-parsed — DirtyContentFilter hashes and live-vs-disk byte parity
 * both depend on it), so replacement selection never depends on palette iteration order.
 */
final class PaperXrayMaskFilter {
    private PaperXrayMaskFilter() {}

    /**
     * The resolved mask: one boolean per global block-state id (AntiXray's own
     * representation — O(1), no equality subtleties) plus the effective max-block-height.
     * Immutable after construction; resolved once per config load / detection pass and
     * shared across serializing threads.
     */
    static final class MaskSet {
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
        static MaskSet resolve(Collection<String> blockIds, int maxBlockHeight) {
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
        static MaskSet fromStates(Collection<BlockState> states, int maxBlockHeight) {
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

        boolean contains(BlockState state) {
            int sid = Block.BLOCK_STATE_REGISTRY.getId(state);
            return sid >= 0 && sid < this.hiddenByStateId.length && this.hiddenByStateId[sid];
        }

        /** Id-level twin of {@link #contains} for the transcoder's palette pre-gate —
         *  the descriptor pass holds global state ids, not {@code BlockState} objects.
         *  Same array, same answer: the two can never disagree. */
        boolean containsId(int stateId) {
            return stateId >= 0 && stateId < this.hiddenByStateId.length && this.hiddenByStateId[stateId];
        }

        /** True when no block id resolved — masking no-ops rather than serving a false sense of cover. */
        boolean isEmpty() {
            return this.resolvedBlocks == 0;
        }

        int maxBlockHeight() {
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
        long fingerprint() {
            return this.fingerprint;
        }
    }

    /**
     * A rebuilt section as the wire wants it: the masked states, and the two counts that
     * lead a section there ({@code LevelChunkSection}'s {@code nonEmptyBlockCount} and
     * {@code fluidCount}). {@code replacedCells} is how many cells the mask changed:
     * zero for a rebuild that only dropped a stale palette entry.
     */
    record Masked(PalettedContainer<BlockState> states, int nonEmptyCount, int fluidCount,
                         int replacedCells) {
        /** What {@code LevelChunkSection.write} writes for a section of these states and
         *  {@code biomes}. */
        void write(net.minecraft.network.FriendlyByteBuf buf,
                          net.minecraft.world.level.chunk.PalettedContainerRO<
                                  net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomes) {
            PaperNbtSectionSerializer.writeNativeCountHeader(buf, this.nonEmptyCount, this.fluidCount);
            this.states.write(buf);
            biomes.write(buf);
        }

        /** How many bytes {@link #write} writes. */
        int serializedSize(net.minecraft.world.level.chunk.PalettedContainerRO<
                net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomes) {
            return dev.vox.lss.common.wire.NativeSectionShape.NATIVE_COUNT_SHORTS * 2
                    + this.states.getSerializedSize() + biomes.getSerializedSize();
        }
    }

    /**
     * Both serve paths (live copy and NBT-parsed): null when the section is to be served
     * as it is, or its REBUILT masked states with the counts that go with them. The
     * source container is NEVER mutated (live chunks keep real terrain; parsed sections
     * are simply abandoned). Call on whatever thread legally serializes the section.
     * {@code hasOnlyAir} is the section's own count of blocks being zero.
     *
     * <p>The rebuild is the point (review 2026-07-27): {@code PalettedContainer.set} never
     * prunes the palette and {@code write()} ships the palette verbatim, so an in-place
     * mask still LISTED every hidden ore the section no longer contains — a
     * section-resolution ore-presence oracle across the whole LOD radius. Masking into a
     * container seeded with the REPLACEMENT builds a palette of only referenced states
     * plus that never-secret seed — {@code recreate()} was not enough: it seeds the fresh
     * container with the SOURCE's palette entry 0 (the block at local (0,0,0) for any
     * disk-order palette), which survives unreferenced, so a hidden corner block still
     * shipped its id (final review 2026-07-27).
     *
     * <p>The palette-only pre-gate ({@code maybeHas}) fires on STALE entries too — live
     * containers never prune, so a mined-out section keeps listing its ore forever — and the
     * rebuild must still run for those (shipping the stale palette is the section-resolution
     * ore-presence oracle the rebuild exists to prune), but the {@code masked_sections}
     * diagnostic must not count them: zero cells changed ({@link Masked#replacedCells}).
     * Accepted residual: the rebuilt live bytes still differ from the disk twin's
     * vanilla-pruned palette ordering for such sections (one spurious re-serve per save;
     * DirtyContentFilter is fail-open).
     *
     * <p>The counts are those of the MASKED states, counted anew from what the mask knows
     * of them, never the source's adjusted: a waterlogged hidden block takes its fluid
     * with it, and a replacement that is a fluid brings one (the fluid gotcha cuts both
     * ways). They are what {@code LevelChunkSection}'s constructor counts out of the same
     * states ({@code maskedCountsAreTheSectionConstructors}), without its pass over 4096
     * cells, which was half of what a masked section cost once the mask itself was fast.
     * Live and disk serves both come through here, so their bytes stay the same.
     */
    static Masked maskStates(PalettedContainer<BlockState> states, boolean hasOnlyAir, int sectionY,
                                    MaskSet mask, FallbackKind kind, Registry<Biome> factory) {
        if (!needsMasking(states, hasOnlyAir, sectionY, mask)) return null;
        return maskedStates(states, sectionY, mask, kind, factory, false);
    }

    /**
     * {@link #maskStates} for a caller that wants a section: the section itself when
     * untouched, or a new one with the masked states and the source's biomes (by
     * reference). The section constructor counts the blocks again, so nothing that
     * serves goes this way; the tests do, which is why it is not public: a serve path
     * that built sections again would pay for the count twice.
     */
    static LevelChunkSection mask(LevelChunkSection section, int sectionY, MaskSet mask, FallbackKind kind,
                                          Registry<Biome> factory) {
        return mask(section, sectionY, mask, kind, factory, new int[1]);
    }

    /** As above, reporting how many cells were actually REPLACED in {@code replacedCellsOut[0]}
     *  ({@link Masked#replacedCells}). */
    static LevelChunkSection mask(LevelChunkSection section, int sectionY, MaskSet mask, FallbackKind kind,
                                          Registry<Biome> factory, int[] replacedCellsOut) {
        return mask(section, sectionY, mask, kind, factory, replacedCellsOut, false);
    }

    /**
     * {@link #mask} by the cell-by-cell way whatever the section: every cell through
     * {@code get}, and {@code set} for each that is not the replacement. It is what the
     * two faster ways are tested against ({@code bulkMaskMatchesTheCellByCellMask}) and
     * timed against ({@code XrayMaskTimingTool}); only a section with a global palette
     * is served this way.
     */
    static LevelChunkSection maskCellByCell(LevelChunkSection section, int sectionY, MaskSet mask, FallbackKind kind,
                                            Registry<Biome> factory, int[] replacedCellsOut) {
        return mask(section, sectionY, mask, kind, factory, replacedCellsOut, true);
    }

    private static LevelChunkSection mask(LevelChunkSection section, int sectionY, MaskSet mask, FallbackKind kind,
                                          Registry<Biome> factory, int[] replacedCellsOut,
                                          boolean cellByCell) {
        if (!needsMasking(section.getStates(), section.hasOnlyAir(), sectionY, mask)) return section;
        Masked masked = maskedStates(section.getStates(), sectionY, mask, kind, factory, cellByCell);
        replacedCellsOut[0] = masked.replacedCells();
        // The biome container is reused by REFERENCE (read-only here); only states
        // differ. Construction + the mutable-narrow live in the S2 seam.
        return PaperSectionConstruction.withStates(
                masked.states(), PaperSectionConstruction.biomes(section));
    }

    /**
     * What {@link #maskedStates} keeps per thread, so that a section costs no arrays. The
     * threads are whichever serialize sections (the server thread, Folia region threads,
     * the disk readers). {@code busy} guards re-entry on one thread, which nothing does
     * today: an inner call would get its own.
     */
    private static final class Scratch {
        /** Per palette id of the source: how many cells hold it, and how many of those
         *  lie under the cutoff; its state, and whether the mask hides that state. */
        final int[] cellsOf = new int[BULK_PALETTE_LIMIT];
        final int[] cellsUnderCutoffOf = new int[BULK_PALETTE_LIMIT];
        final BlockState[] stateOf = new BlockState[BULK_PALETTE_LIMIT];
        final boolean[] hidden = new boolean[BULK_PALETTE_LIMIT];
        /** Per palette id of the source, what a cell holding it gets in the fresh
         *  container: the id of its state in the fresh palette, or -1 while that is not
         *  known. Under the cutoff, a hidden state's cells get the replacement's id. */
        final int[] freshIdOf = new int[BULK_PALETTE_LIMIT];
        final int[] freshIdUnderCutoffOf = new int[BULK_PALETTE_LIMIT];
        /** How often each state occurs, for the choice of the replacement. */
        final it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<BlockState> counts =
                new it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<>();
        /** For a source of 4 bits a cell: its storage as it was when the mask began, and
         *  the fresh container's in the making. */
        final long[] longs = new long[LONGS_OF_FOUR_BITS];
        final long[] freshLongs = new long[LONGS_OF_FOUR_BITS];
        /** For a source of another width, cell by cell in storage order: its palette ids,
         *  and the ids the fresh container gets. */
        int[] ids;
        int[] freshIds;
        /** The cell-by-cell path's states; most threads never take that path. */
        BlockState[] cells;
        boolean busy;

        int[] ids() {
            if (this.ids == null) {
                this.ids = new int[4096];
                this.freshIds = new int[4096];
            }
            return this.ids;
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** The widest storage the bulk paths read: 8 bits, the widest a section has before
     *  its palette becomes the global one (whose ids are registry ids, far too many to
     *  keep a table of per section). */
    private static final int BULK_BITS_LIMIT = 8;
    private static final int BULK_PALETTE_LIMIT = 1 << BULK_BITS_LIMIT;
    /** A storage of 4 bits a cell: 16 cells in each of 256 longs. */
    private static final int LONGS_OF_FOUR_BITS = 256;
    /** The lowest bit of each of a long's 16 cells: times an id, that id in all 16. */
    private static final long SIXTEEN_CELLS = 0x1111111111111111L;

    // 1.21.1 line, Paper only: the container's field {@code data} is public here, but its
    // record class is not (it became public with Moonrise's later builds), and a plugin has no
    // access widener. The field and the record's two accessors are reached through method
    // handles, bound once; constant handles cost what the call costs. Should the binding
    // ever fail (a fork that changed the record, or hid or renamed the field), every section
    // goes the cell-by-cell way, as through 0.24.1: slower, and the same bytes. Nothing in
    // this class names the field or the record directly, so a server where they differ can
    // still load it and mask.
    private static final java.lang.invoke.MethodHandle CONTAINER_DATA;
    private static final java.lang.invoke.MethodHandle DATA_STORAGE;
    private static final java.lang.invoke.MethodHandle DATA_PALETTE;
    /** False when the container's packed storage could not be reached: everything is masked cell by cell. */
    static final boolean BULK;
    static {
        java.lang.invoke.MethodHandle field = null, storage = null, palette = null;
        try {
            Class<?> data = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data", false,
                    PalettedContainer.class.getClassLoader());
            field = java.lang.invoke.MethodHandles.privateLookupIn(PalettedContainer.class, java.lang.invoke.MethodHandles.lookup())
                    .findGetter(PalettedContainer.class, "data", data)
                    .asType(java.lang.invoke.MethodType.methodType(Object.class, PalettedContainer.class));
            var lookup = java.lang.invoke.MethodHandles.privateLookupIn(data, java.lang.invoke.MethodHandles.lookup());
            storage = lookup.findVirtual(data, "storage", java.lang.invoke.MethodType.methodType(BitStorage.class))
                    .asType(java.lang.invoke.MethodType.methodType(BitStorage.class, Object.class));
            palette = lookup.findVirtual(data, "palette",
                            java.lang.invoke.MethodType.methodType(net.minecraft.world.level.chunk.Palette.class))
                    .asType(java.lang.invoke.MethodType.methodType(net.minecraft.world.level.chunk.Palette.class, Object.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            // A LinkageError too: left uncaught it would fail this class's initialization, and
            // every later call would throw instead of masking the slower way.
            field = null; storage = null; palette = null;
            dev.vox.lss.common.LSSLogger.warn("X-ray masking: the section storage could not be reached on this server, "
                    + "so sections are masked the slower way (the result is the same)", failure);
        }
        CONTAINER_DATA = field; DATA_STORAGE = storage; DATA_PALETTE = palette;
        BULK = field != null && storage != null && palette != null;
    }

    /** The container's {@code data} (its palette and storage as one pair); only called when {@link #BULK}. */
    private static Object dataOf(PalettedContainer<BlockState> container) {
        try {
            return (Object) CONTAINER_DATA.invokeExact((PalettedContainer) container);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static BitStorage storageOf(Object data) {
        try {
            return (BitStorage) DATA_STORAGE.invokeExact(data);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    @SuppressWarnings("unchecked")
    private static net.minecraft.world.level.chunk.Palette<BlockState> paletteOf(Object data) {
        try {
            return (net.minecraft.world.level.chunk.Palette<BlockState>) (net.minecraft.world.level.chunk.Palette<?>) DATA_PALETTE.invokeExact(data);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * Reads the source container and returns a fresh replacement-seeded container with
     * same-or-replacement in every cell, whose palette ends minimal — never the source's
     * entry-0 seed that {@code recreate()} would smuggle in — and the counts of its cells
     * ({@link Masked}).
     *
     * <p>The container is, bit for bit, what writing all 4096 cells into the fresh
     * container one by one with {@code set} gives (the golden fixture, {@code
     * maskMatchesTheCellByCellReference} and {@code bulkMaskMatchesTheCellByCellMask}
     * hold it to that); the work is not. Masking is most of what a column costs on a
     * server that masks (#455), and nearly all of that was 4096 calls of {@code get}
     * and, for every cell that is not the replacement, one of {@code set} with its lock.
     * So the source is read as what it is, palette ids in a packed storage, and:
     *
     * <ul>
     * <li>Everything asked of a state (which state, is it hidden, how many cells) is
     * asked once per palette entry that a cell uses. An entry no cell uses is never
     * looked at, so a stale one cannot reach the result.</li>
     * <li>{@code set} is called only for a cell whose state the fresh palette does not
     * hold yet: those calls, in cell order, are what gives that palette its entries and
     * their order, and the storage its width. Every other cell is an id written straight
     * into the storage, the id {@code set} would have looked up and written.</li>
     * <li>The counts need no pass of their own: how many cells hold each palette id is
     * known, and which of them the mask replaced (a hidden state's, under the cutoff).</li>
     * </ul>
     *
     * <p>Three ways, by the source's storage: 4 bits a cell (up to 16 palette entries,
     * which is most sections underground) long by long; up to 8 bits id by id, in arrays;
     * and the global palette through {@code get} and {@code set}, as before.
     *
     * <p>One difference in the choice of replacement from the first version, on data
     * vanilla does not produce: a palette that lists the same state twice. That version
     * took the counts per palette entry and so saw that state as two smaller ones; the
     * counts here are per state, as they have been since 0.24.1.
     */
    private static Masked maskedStates(PalettedContainer<BlockState> states, int sectionY, MaskSet mask,
                                       FallbackKind kind, Registry<Biome> factory, boolean cellByCell) {
        Scratch scratch = SCRATCH.get();
        if (scratch.busy) scratch = new Scratch();
        scratch.busy = true;
        try {
            // One read of the pair: a palette and the storage that indexes it.
            if (!BULK) cellByCell = true;
            // Read only on the bulk ways: the cell-by-cell way must not need it.
            Object data = cellByCell ? null : dataOf(states);
            BitStorage storage = cellByCell ? null : storageOf(data);
            int bits = cellByCell ? 0 : storage.getBits();
            if (cellByCell || bits > BULK_BITS_LIMIT || storage.getSize() != 4096) {
                int[] replaced = new int[1];
                PalettedContainer<BlockState> fresh =
                        maskedCellByCell(states, sectionY, mask, kind, factory, replaced, scratch);
                int counts = PaperNbtSectionSerializer.countNonEmptyAndFluid(fresh);
                return new Masked(fresh, counts >>> 16, counts & 0xFFFF, replaced[0]);
            }
            // The source's cells are read once, here, into this thread's own arrays: all
            // that follows agrees with itself whatever a writer on another thread does
            // (none should: the caller owns the section).
            long[] longs = null;
            if (bits == 4 && storage.getClass() == SimpleBitStorage.class
                    && storage.getRaw().length == LONGS_OF_FOUR_BITS) {
                longs = scratch.longs;
                System.arraycopy(storage.getRaw(), 0, longs, 0, LONGS_OF_FOUR_BITS);
            } else {
                storage.unpack(scratch.ids());
            }

            int bottomY = sectionY << 4;
            // A section STRADDLING the cutoff keeps cells at/above it real — vanilla packets
            // already reveal them, masking would only mismatch near terrain.
            int yLimit = Math.max(0, Math.min(16, mask.maxBlockHeight - bottomY));
            // Cells are indexed y-major (storage order), so the cells under the cutoff are
            // the first yLimit layers.
            int cellsUnderCutoff = yLimit << 8;

            // How many cells hold each palette id: first those under the cutoff, then all.
            int entries = 1 << bits;
            int[] cellsOf = scratch.cellsOf;
            int[] cellsUnderCutoffOf = scratch.cellsUnderCutoffOf;
            java.util.Arrays.fill(cellsOf, 0, entries, 0);
            if (longs != null) {
                count(longs, 0, cellsUnderCutoff >> 4, cellsOf);
                System.arraycopy(cellsOf, 0, cellsUnderCutoffOf, 0, entries);
                count(longs, cellsUnderCutoff >> 4, LONGS_OF_FOUR_BITS, cellsOf);
            } else {
                int[] ids = scratch.ids;
                for (int i = 0; i < cellsUnderCutoff; i++) cellsOf[ids[i]]++;
                System.arraycopy(cellsOf, 0, cellsUnderCutoffOf, 0, entries);
                for (int i = cellsUnderCutoff; i < 4096; i++) cellsOf[ids[i]]++;
            }

            // What each palette entry in use is, and how often each state occurs.
            var palette = paletteOf(data);
            BlockState[] stateOf = scratch.stateOf;
            boolean[] hidden = scratch.hidden;
            var counts = scratch.counts;
            counts.clear();
            for (int id = 0; id < entries; id++) {
                if (cellsOf[id] == 0) continue;
                BlockState state = palette.valueFor(id);
                stateOf[id] = state;
                hidden[id] = mask.contains(state);
                counts.addTo(state, cellsOf[id]);
            }
            BlockState replacement = chooseReplacement(counts, sectionY, mask, kind);

            PalettedContainer<BlockState> fresh = null;
            if (longs != null) {
                fresh = maskedLongByLong(longs, entries, replacement, cellsUnderCutoff, factory, scratch);
                if (fresh == null) {
                    // The same cells, one id each, for the other way.
                    int[] ids = scratch.ids();
                    for (int i = 0; i < 4096; i++) ids[i] = (int) (longs[i >> 4] >>> ((i & 15) << 2)) & 15;
                }
            }
            if (fresh == null) fresh = maskedIdById(entries, replacement, cellsUnderCutoff, factory, scratch);

            // The counts of the result, by the rule of LevelChunkSection's own count: a
            // cell that is not air is a block, and one of those with a fluid in it is a
            // fluid. The cells the mask left alone, and those it gave the replacement
            // (a hidden state's cells under the cutoff).
            int nonEmpty = 0, fluid = 0, replaced = 0;
            for (int id = 0; id < entries; id++) {
                if (cellsOf[id] == 0) continue;
                int gone = hidden[id] ? cellsUnderCutoffOf[id] : 0;
                replaced += gone;
                int kept = cellsOf[id] - gone;
                BlockState state = stateOf[id];
                if (kept != 0 && !state.isAir()) {
                    nonEmpty += kept;
                    if (!state.getFluidState().isEmpty()) fluid += kept;
                }
            }
            if (replaced != 0 && !replacement.isAir()) {
                nonEmpty += replaced;
                if (!replacement.getFluidState().isEmpty()) fluid += replaced;
            }
            return new Masked(fresh, nonEmpty, fluid, replaced);
        } finally {
            scratch.busy = false;
        }
    }

    /** Adds to {@code cellsOf}, per palette id, the cells of {@code longs[from..to)}:
     *  a storage of 4 bits a cell. A long whose 16 cells hold one id is one comparison. */
    private static void count(long[] longs, int from, int to, int[] cellsOf) {
        for (int at = from; at < to; at++) {
            long cells = longs[at];
            int first = (int) cells & 15;
            if (cells == first * SIXTEEN_CELLS) {
                cellsOf[first] += 16;
            } else {
                for (int shift = 0; shift < 64; shift += 4) cellsOf[(int) (cells >>> shift) & 15]++;
            }
        }
    }

    /**
     * A source of 4 bits a cell, whose result has 4 bits a cell too (or one state): 16
     * cells at a time. A long whose 16 cells hold one id, which is most longs where one
     * state fills most of the section, is one comparison and one long of the result.
     *
     * <p>The fresh container's storage is written once, at the end. Nothing reads it
     * before: a palette of up to 16 entries takes a new state without looking at the
     * cells, and the replacement keeps id 0. A 17th state would make vanilla rebuild the
     * palette FROM the cells, so then (it takes all 16 entries in use and a replacement
     * that is none of them) this returns null and the caller takes the other way.
     */
    private static PalettedContainer<BlockState> maskedLongByLong(long[] longs, int entries, BlockState replacement,
                                                                  int cellsUnderCutoff,
                                                                  Registry<Biome> factory, Scratch scratch) {
        long[] freshLongs = scratch.freshLongs;
        PalettedContainer<BlockState> fresh =
                new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, replacement,
                        PalettedContainer.Strategy.SECTION_STATES) /* 1.21.1 line: no PalettedContainerFactory; this is the same container */;
        // The fresh container holds the replacement in every cell, as id 0.
        learnAgain(scratch, entries, replacement, 0);
        int longsUnderCutoff = cellsUnderCutoff >> 4;
        boolean learned = false;
        for (int at = 0; at < LONGS_OF_FOUR_BITS; at++) {
            long cells = longs[at];
            int[] freshIdOf = at < longsUnderCutoff ? scratch.freshIdUnderCutoffOf : scratch.freshIdOf;
            int first = (int) cells & 15;
            if (cells == first * SIXTEEN_CELLS) {
                int freshId = freshIdOf[first];
                if (freshId < 0) {
                    freshId = learn(fresh, at << 4, first, scratch);
                    if (freshId < 0) return null;
                    learned = true;
                }
                freshLongs[at] = freshId * SIXTEEN_CELLS;
                continue;
            }
            long freshCells = 0;
            for (int shift = 0; shift < 64; shift += 4) {
                int id = (int) (cells >>> shift) & 15;
                int freshId = freshIdOf[id];
                if (freshId < 0) {
                    freshId = learn(fresh, (at << 4) + (shift >> 2), id, scratch);
                    if (freshId < 0) return null;
                    learned = true;
                }
                freshCells |= (long) freshId << shift;
            }
            freshLongs[at] = freshCells;
        }
        // Nothing learned: every cell is the replacement, which the fresh container is
        // full of. Else learn() has made sure of the storage's width and layout.
        if (learned) System.arraycopy(freshLongs, 0, storageOf(dataOf(fresh)).getRaw(), 0, LONGS_OF_FOUR_BITS);
        return fresh;
    }

    /**
     * Gives the fresh container the state of palette id {@code id}, at the cell where
     * it first occurs, and returns its id there; -1 when the container is no longer
     * what {@link #maskedLongByLong} writes into (4 bits a cell, vanilla's layout).
     */
    private static int learn(PalettedContainer<BlockState> fresh, int cell, int id, Scratch scratch) {
        fresh.set(cell & 15, cell >> 8, (cell >> 4) & 15, scratch.stateOf[id]);
        BitStorage storage = storageOf(dataOf(fresh));
        if (storage.getBits() != 4 || storage.getClass() != SimpleBitStorage.class
                || storage.getRaw().length != LONGS_OF_FOUR_BITS) {
            return -1;
        }
        int freshId = storage.get(cell);
        learned(scratch, id, freshId);
        return freshId;
    }

    /**
     * A source of up to 8 bits a cell, as arrays of ids ({@code scratch.ids} holds the
     * source's): any width of the result.
     *
     * <p>The fresh container's storage is brought up to date before each {@code set}.
     * When a palette outgrows its form, vanilla builds the next one by reading the
     * storage from cell 0 and numbering the states as they come, so the storage must
     * hold, at that moment, what the cell-by-cell writes would have put there: the cells
     * done so far, and the replacement in all the rest (which a fresh container is full
     * of, and stays full of through every change of form). After a change of form every
     * id is forgotten and learned again from the container, by the same {@code set};
     * the replacement's is read from a cell not written yet.
     */
    private static PalettedContainer<BlockState> maskedIdById(int entries, BlockState replacement,
                                                              int cellsUnderCutoff, Registry<Biome> factory,
                                                              Scratch scratch) {
        int[] ids = scratch.ids;
        int[] freshIds = scratch.freshIds;
        int[] freshIdOf = scratch.freshIdOf;
        int[] freshIdUnderCutoffOf = scratch.freshIdUnderCutoffOf;
        PalettedContainer<BlockState> fresh =
                new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, replacement,
                        PalettedContainer.Strategy.SECTION_STATES) /* 1.21.1 line: no PalettedContainerFactory; this is the same container */;
        Object freshData = dataOf(fresh);
        // The fresh container holds the replacement in every cell, as id 0 until its
        // palette changes form.
        learnAgain(scratch, entries, replacement, 0);
        int stored = 0; // the cells below this one are in the fresh storage
        for (int i = 0; i < 4096; i++) {
            int id = ids[i];
            int freshId = (i < cellsUnderCutoff ? freshIdUnderCutoffOf : freshIdOf)[id];
            if (freshId >= 0) {
                freshIds[i] = freshId;
                continue;
            }
            // A state whose id in the fresh palette is not known: it is not there yet,
            // or the palette changed form since, or the source lists it twice.
            store(storageOf(freshData), freshIds, stored, i);
            fresh.set(i & 15, i >> 8, (i >> 4) & 15, scratch.stateOf[id]);
            stored = i + 1;
            Object dataNow = dataOf(fresh);
            if (dataNow != freshData) {
                freshData = dataNow;
                learnAgain(scratch, entries, replacement, stored < 4096 ? storageOf(freshData).get(stored) : 0);
            }
            learned(scratch, id, storageOf(freshData).get(i));
        }
        store(storageOf(freshData), freshIds, stored, 4096);
        return fresh;
    }

    /** Forgets every id of the fresh palette but the replacement's, which is what a
     *  hidden state's cells get under the cutoff. */
    private static void learnAgain(Scratch scratch, int entries, BlockState replacement, int replacementId) {
        for (int id = 0; id < entries; id++) {
            boolean inUse = scratch.cellsOf[id] != 0;
            int freshId = inUse && scratch.stateOf[id] == replacement ? replacementId : -1;
            scratch.freshIdOf[id] = freshId;
            scratch.freshIdUnderCutoffOf[id] = inUse && scratch.hidden[id] ? replacementId : freshId;
        }
    }

    /** The state of palette id {@code id} has this id in the fresh palette. */
    private static void learned(Scratch scratch, int id, int freshId) {
        scratch.freshIdOf[id] = freshId;
        if (!scratch.hidden[id]) scratch.freshIdUnderCutoffOf[id] = freshId;
    }

    /**
     * Writes {@code ids[from..to)} into the same cells of {@code storage}: what
     * {@code storage.set} does for each, without the division and the range checks per
     * cell. The layout is {@code SimpleBitStorage}'s, which is also the wire's: each long
     * holds {@code 64 / bits} cells, the first in its lowest bits. A storage of another
     * class is written through its own {@code set}.
     */
    private static void store(BitStorage storage, int[] ids, int from, int to) {
        if (from >= to) return;
        int bits = storage.getBits();
        // No bits: one state in every cell, the replacement, and nothing else was asked for.
        if (bits == 0) return;
        if (storage.getClass() != SimpleBitStorage.class) {
            for (int i = from; i < to; i++) storage.set(i, ids[i]);
            return;
        }
        long[] longs = storage.getRaw();
        int cellsPerLong = 64 / bits;
        int fullShift = cellsPerLong * bits;
        long cellMask = (1L << bits) - 1;
        int at = from / cellsPerLong;
        int shift = (from - at * cellsPerLong) * bits;
        long value = longs[at];
        for (int i = from; i < to; i++) {
            value = value & ~(cellMask << shift) | (long) ids[i] << shift;
            shift += bits;
            if (shift == fullShift) {
                longs[at++] = value;
                shift = 0;
                if (i + 1 < to) value = longs[at];
            }
        }
        if (shift != 0) longs[at] = value;
    }

    /**
     * The mask without the bulk read (0.24.1), for a source the other two ways do not
     * take: a section that has had more than 256 states since it was loaded (its palette
     * is the global one), which hardly occurs. Each cell is read once, "is it hidden" is
     * asked once per run of equal states, and a cell that ends up holding the replacement
     * is not written: the fresh container starts out full of it, and writing a value into
     * a cell that already holds it changes neither palette nor storage. Its result is the
     * reference the other two are tested against ({@link #maskCellByCell}).
     */
    private static PalettedContainer<BlockState> maskedCellByCell(PalettedContainer<BlockState> states,
                                                                  int sectionY, MaskSet mask, FallbackKind kind,
                                                                  Registry<Biome> factory,
                                                                  int[] replacedCellsOut, Scratch scratch) {
        if (scratch.cells == null) scratch.cells = new BlockState[4096];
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
        PalettedContainer<BlockState> fresh =
                new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, replacement,
                        PalettedContainer.Strategy.SECTION_STATES) /* 1.21.1 line: no PalettedContainerFactory; this is the same container */;
        int bottomY = sectionY << 4;
        int yLimit = Math.min(16, mask.maxBlockHeight - bottomY);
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

    private static boolean needsMasking(PalettedContainer<BlockState> states, boolean hasOnlyAir, int sectionY,
                                        MaskSet mask) {
        if (mask == null || mask.isEmpty()) return false;
        // Step 0, the height gate: a section entirely at/above the cutoff skips even the
        // palette scan (with the default 64 that is every section from sectionY 4 up).
        if ((sectionY << 4) >= mask.maxBlockHeight) return false;
        if (hasOnlyAir) return false;
        // Step 1: palette-only scan — ore-free sections pay nothing further.
        return states.maybeHas(mask::contains);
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
