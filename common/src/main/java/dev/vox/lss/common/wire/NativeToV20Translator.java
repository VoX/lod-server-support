package dev.vox.lss.common.wire;

import dev.vox.lss.common.FaultCounters;

import java.util.ArrayList;
import java.util.function.IntFunction;

/**
 * Byte-domain native → v20 section-array translation (the encode direction of the
 * §4.2 translator family): rewrite palettes, never voxels. Consumers: the Phase-0
 * settling measurement (real-encoder frame diff) and the schema-4 store migration
 * walk (a migrated row must byte-equal a fresh v20 encode); the v20→native
 * direction (legacy egress) is the Phase-2 sibling.
 *
 * <p>Identity lookups are injected ({@code globalId -> canonical identity}) so this
 * stays MC-free; the platform registry tables supply them. Rules (§2.1):
 * <ul>
 * <li>Natively-INDEXED containers ship their packed longs verbatim (widths already
 *     vanilla-shaped = inside the v20 sets); only the palette values are rewritten
 *     to dictionary indices.</li>
 * <li>DIRECT containers are re-palettized: enumerate distinct ids from the longs in
 *     first-seen scan order, repack at the v20 width — blocks
 *     {@code n==1 -> 0, else clamp(ceillog2(n), 4, 12)}, biomes
 *     {@code ceillog2(n)} (0-6).</li>
 * <li>PER-BLOCK biomes (a line whose native section holds 4096 biome entries,
 *     {@link BiomeShape#PER_BLOCK}) are REDUCED to the 64 cells v20 carries on every
 *     line: a cell takes the biome of the block at section-local {@code 4q+2} on
 *     each axis ({@link SectionBiomes#sampleIndex}; {@link SectionBiomes} says what
 *     that choice can promise), and the 64 results are palettized like a
 *     DIRECT container (first-seen scan order, {@code ceillog2(n)} bits). Entries no
 *     cell uses are gone with that, which is also what brings a palette of up to 8
 *     bits under v20's 6. A uniform container (one entry, no data) needs no
 *     reduction. A line with 64 native entries never takes this rule. A sampled index
 *     the palette does not have reads as the default biome where the caller names one
 *     (every serving path does) and is counted as {@code biome.shape}: see {@link
 *     SectionBiomes#sampleCells(long[], int, int[], int, int, FaultCounters)}.</li>
 * <li>The two count shorts and the light layers pass through verbatim (pinned
 *     version-neutral wire fields — recomputation is the live v20 EMITTER's concern,
 *     not the translator's).</li>
 * <li>Dictionary indices are assigned first-seen across the section walk (sections
 *     in order; blocks then biomes within each; palette order within each container)
 *     — deterministic, golden-pinned. A clear column (0 sections) translates to the
 *     empty-dictionary clear frame.</li>
 * </ul>
 */
public final class NativeToV20Translator {
    private NativeToV20Translator() {}

    /**
     * Translates a NATIVE section-array body to the v20 layout.
     *
     * @param blockIdentity global block-state id → canonical identity (strict form;
     *                      validated at dictionary insertion)
     * @param biomeIdentity biome registry id → bare identity
     * @throws WireFormatException on malformed input
     * @throws IllegalArgumentException if a lookup yields a non-canonical identity
     */
    public static byte[] translate(byte[] nativeBody,
                                   IntFunction<String> blockIdentity,
                                   IntFunction<String> biomeIdentity) {
        return translate(nativeBody, blockIdentity, biomeIdentity, NativeSectionShape.NATIVE_BIOMES);
    }

    /**
     * {@link #translate(byte[], IntFunction, IntFunction)} for a native body whose
     * biome containers have the given shape instead of the line's own.
     */
    public static byte[] translate(byte[] nativeBody,
                                   IntFunction<String> blockIdentity,
                                   IntFunction<String> biomeIdentity,
                                   BiomeShape nativeBiomes) {
        return translate(nativeBody, blockIdentity, biomeIdentity, nativeBiomes,
                SectionBiomes.STRICT, null);
    }

    /**
     * {@link #translate(byte[], IntFunction, IntFunction)} as the serving paths call
     * it: {@code defaultBiome} (a biome registry id) is what a cell reads as when the
     * per-block container points beyond its palette at the block the cell is read at,
     * and the section is counted in the registry diagnostics read.
     */
    public static byte[] translate(byte[] nativeBody,
                                   IntFunction<String> blockIdentity,
                                   IntFunction<String> biomeIdentity,
                                   int defaultBiome) {
        return translate(nativeBody, blockIdentity, biomeIdentity,
                NativeSectionShape.NATIVE_BIOMES, defaultBiome, FaultCounters.global());
    }

    /**
     * {@link #translate(byte[], IntFunction, IntFunction, int)} with the native biome
     * shape and the counters given.
     */
    public static byte[] translate(byte[] nativeBody,
                                   IntFunction<String> blockIdentity,
                                   IntFunction<String> biomeIdentity,
                                   BiomeShape nativeBiomes,
                                   int defaultBiome, FaultCounters faults) {
        var column = WireSectionCursor.parse(nativeBody, WireSectionCursor.Layout.NATIVE, nativeBiomes);
        var dict = new IdentityDictionary();
        var sections = new ArrayList<WireSectionCursor.WireSection>(column.sections().size());
        for (var s : column.sections()) {
            var blocks = convert(s.blocks(), WireSectionCursor.BLOCK_ENTRIES, true, dict, blockIdentity);
            var biomes = nativeBiomes.perBlock() && s.biomes().bits() != 0
                    ? reduceBiomes(s.biomes().bits(), s.biomes().palette(), s.biomes().data(),
                            dict, biomeIdentity, s.sectionY(), defaultBiome, faults)
                    : convert(s.biomes(), WireSectionCursor.V20_BIOME_ENTRIES, false, dict, biomeIdentity);
            sections.add(new WireSectionCursor.WireSection(s.sectionY(), s.nonEmptyBlockCount(),
                    s.fluidCount(), blocks, biomes, s.blockLight(), s.skyLight()));
        }
        return WireSectionCursor.emit(
                new WireSectionCursor.WireColumn(dict.entries(), sections),
                WireSectionCursor.Layout.V20);
    }

    private static WireSectionCursor.WireContainer convert(WireSectionCursor.WireContainer c,
                                                           int entries, boolean isBlocks,
                                                           IdentityDictionary dict,
                                                           IntFunction<String> identity) {
        if (!c.isDirect()) {
            // Indexed (single-value included): palette ids -> dict indices, longs verbatim.
            int[] palette = new int[c.palette().length];
            for (int i = 0; i < palette.length; i++) {
                palette[i] = dict.indexOf(identityFor(identity, c.palette()[i], isBlocks));
            }
            return new WireSectionCursor.WireContainer(c.bits(), palette, c.data());
        }
        // DIRECT: synthesize a palette from the packed ids (the ViaVersion
        // PaletteType1_18.readValues maneuver), then repack at the v20 width.
        return palettize(WireSectionCursor.unpack(c.data(), c.bits(), entries), isBlocks,
                dict, identity);
    }

    /**
     * The 64 cells of a per-block biome container (indexed, or DIRECT with a null
     * palette), palettized for v20. One function for both routes: {@link #translate}
     * calls it with what the cursor parsed and {@link #convertIndexed} with the
     * transcoder's descriptor, so the two cannot differ by a byte.
     */
    private static WireSectionCursor.WireContainer reduceBiomes(int bits, int[] palette,
                                                                long[] data,
                                                                IdentityDictionary dict,
                                                                IntFunction<String> identity,
                                                                int sectionY, int defaultBiome,
                                                                FaultCounters faults) {
        return palettize(SectionBiomes.sampleCells(data, bits, palette, defaultBiome, sectionY, faults),
                false, dict, identity);
    }

    /**
     * The v20 biome container of a section whose 64 cells are known without a native
     * container: {@code cells} are slots into {@code paletteIds} ({@link
     * SectionBiomes.Cells}, the cells of a 64-entry tag read on a line whose native
     * section holds a biome per block). The same function that ends {@link
     * #reduceBiomes} palettizes them, and expanding 64 cells to 4096 blocks and
     * sampling them back gives the cells, so the bytes are those of {@link
     * #convertIndexedBiomes} on the expanded container, without the 4096-entry round
     * trip.
     */
    public static WireSectionCursor.WireContainer convertBiomeCells(int[] paletteIds, int[] cells,
                                                                    IdentityDictionary dict,
                                                                    IntFunction<String> identity) {
        int[] ids = new int[cells.length];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = paletteIds[cells[i]];
        }
        return palettize(ids, false, dict, identity);
    }

    /** A container out of one id per entry: distinct ids in first-seen scan order,
     *  repacked at the v20 width for their number. */
    private static WireSectionCursor.WireContainer palettize(int[] ids, boolean isBlocks,
                                                             IdentityDictionary dict,
                                                             IntFunction<String> identity) {
        int entries = ids.length;
        // Box-free first-seen remap (thousands of these run per store-migration row —
        // a Map<Integer,Integer> boxes one Integer per voxel lookup).
        var seen = new IntFirstSeen(entries);
        int[] remapped = new int[entries];
        for (int i = 0; i < entries; i++) {
            remapped[i] = seen.indexOf(ids[i]);
        }
        int n = seen.size();
        int[] palette = new int[n];
        for (int p = 0; p < n; p++) {
            palette[p] = dict.indexOf(identityFor(identity, seen.idAt(p), isBlocks));
        }
        int bits = v20Bits(n, isBlocks);
        long[] data = bits == 0 ? new long[0] : WireSectionCursor.pack(remapped, bits);
        return new WireSectionCursor.WireContainer(bits, palette, data);
    }

    /**
     * The DIRECT-EMIT rung (the C6-triggered follow-up to translate-at-producer):
     * converts an already-INDEXED native container descriptor — palette of global ids
     * in wire order plus the verbatim long words at a vanilla-shaped width — without
     * ever materializing or re-parsing native bytes. Byte-equal to {@link #translate}
     * on the same container by the indexed rule above (longs verbatim, palette values
     * rewritten to dictionary indices); callers own the guarantee that the descriptor
     * is indexed-shaped (the NBT transcoder's fallback ladder routes every other shape
     * through the object path, which keeps the translate route).
     */
    public static WireSectionCursor.WireContainer convertIndexed(int bits, int[] paletteIds,
                                                                 long[] data, boolean isBlocks,
                                                                 IdentityDictionary dict,
                                                                 IntFunction<String> identity) {
        return convertIndexed(bits, paletteIds, data, isBlocks, dict, identity,
                NativeSectionShape.NATIVE_BIOMES);
    }

    /**
     * {@link #convertIndexed(int, int[], long[], boolean, IdentityDictionary, IntFunction)}
     * with the NATIVE biome shape given instead of the line's own. A biome descriptor
     * of the per-block shape is reduced to v20's 64 cells exactly as {@link #translate}
     * reduces the same container; the shape plays no part for blocks.
     */
    public static WireSectionCursor.WireContainer convertIndexed(int bits, int[] paletteIds,
                                                                 long[] data, boolean isBlocks,
                                                                 IdentityDictionary dict,
                                                                 IntFunction<String> identity,
                                                                 BiomeShape nativeBiomes) {
        return convertIndexed(bits, paletteIds, data, isBlocks, dict, identity, nativeBiomes,
                0, SectionBiomes.STRICT, null);
    }

    /**
     * The biome half of the direct route as the serving paths call it: {@link
     * #convertIndexed(int, int[], long[], boolean, IdentityDictionary, IntFunction)}
     * for a section's biome descriptor, with the default biome of {@link
     * #translate(byte[], IntFunction, IntFunction, int)} so that the two routes answer
     * a sampled index beyond the palette with the same bytes and the same count.
     *
     * @param sectionY for the diagnostics line only
     */
    public static WireSectionCursor.WireContainer convertIndexedBiomes(int bits, int[] paletteIds,
                                                                       long[] data,
                                                                       IdentityDictionary dict,
                                                                       IntFunction<String> identity,
                                                                       int sectionY, int defaultBiome) {
        return convertIndexed(bits, paletteIds, data, false, dict, identity,
                NativeSectionShape.NATIVE_BIOMES, sectionY, defaultBiome, FaultCounters.global());
    }

    /**
     * {@link #convertIndexedBiomes(int, int[], long[], IdentityDictionary, IntFunction, int, int)}
     * with the native biome shape and the counters given.
     */
    public static WireSectionCursor.WireContainer convertIndexedBiomes(int bits, int[] paletteIds,
                                                                       long[] data,
                                                                       IdentityDictionary dict,
                                                                       IntFunction<String> identity,
                                                                       BiomeShape nativeBiomes,
                                                                       int sectionY, int defaultBiome,
                                                                       FaultCounters faults) {
        return convertIndexed(bits, paletteIds, data, false, dict, identity, nativeBiomes,
                sectionY, defaultBiome, faults);
    }

    private static WireSectionCursor.WireContainer convertIndexed(int bits, int[] paletteIds,
                                                                  long[] data, boolean isBlocks,
                                                                  IdentityDictionary dict,
                                                                  IntFunction<String> identity,
                                                                  BiomeShape nativeBiomes,
                                                                  int sectionY, int defaultBiome,
                                                                  FaultCounters faults) {
        // The byte-identity claim rests on the descriptor width sitting INSIDE the
        // native indexed thresholds — beyond them, parse would classify the same bytes
        // DIRECT and translate() would take the re-palettize branch (or throw the
        // C1-16 asymmetry guard), silently diverging from this path. Enforced, not
        // assumed: a transcoder that relaxes its fallback gate must red here.
        int maxBits = isBlocks ? WireSectionCursor.NATIVE_BLOCK_PALETTE_MAX_BITS
                : nativeBiomes.maxIndexedBits();
        if (bits > maxBits) {
            throw new IllegalArgumentException("convertIndexed given "
                    + (isBlocks ? "block" : "biome") + " width " + bits
                    + " beyond the native indexed threshold " + maxBits);
        }
        if (!isBlocks && nativeBiomes.perBlock() && bits != 0) {
            return reduceBiomes(bits, paletteIds, data, dict, identity, sectionY, defaultBiome, faults);
        }
        int[] palette = new int[paletteIds.length];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = dict.indexOf(identityFor(identity, paletteIds[i], isBlocks));
        }
        return new WireSectionCursor.WireContainer(bits, palette, data);
    }

    private static String identityFor(IntFunction<String> lookup, int id, boolean isBlocks) {
        String identity = lookup.apply(id);
        if (identity == null) {
            throw new IllegalArgumentException("no identity for "
                    + (isBlocks ? "block-state" : "biome") + " id " + id);
        }
        return identity;
    }

    /** §2.1 widths: blocks {@code n==1 -> 0 else clamp(ceillog2(n), 4, 12)}; biomes {@code ceillog2(n)}. */
    static int v20Bits(int paletteSize, boolean isBlocks) {
        if (paletteSize <= 1) {
            return 0;
        }
        int ceillog2 = 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
        return isBlocks ? Math.max(4, Math.min(12, ceillog2)) : ceillog2;
    }

    /**
     * Open-addressed {@code int -> first-seen index} map (power-of-two linear probe,
     * {@code -1} = empty) — insertion order retrievable via {@link #idAt}. Ids are
     * non-negative (unpack masks them), so {@code -1} is a safe sentinel.
     */
    private static final class IntFirstSeen {
        private int[] keys;
        private int[] values;
        private int[] order;
        private int size;

        IntFirstSeen(int expectedEntries) {
            int cap = Integer.highestOneBit(Math.max(16, expectedEntries / 4) - 1) << 1;
            this.keys = new int[cap];
            this.values = new int[cap];
            this.order = new int[16];
            java.util.Arrays.fill(this.keys, -1);
        }

        int indexOf(int id) {
            int mask = keys.length - 1;
            int slot = (id * 0x9E3779B9) >>> 16 & mask;
            while (true) {
                int k = keys[slot];
                if (k == id) {
                    return values[slot];
                }
                if (k == -1) {
                    if (size * 2 >= keys.length) {
                        grow();
                        return indexOf(id);
                    }
                    keys[slot] = id;
                    values[slot] = size;
                    if (size == order.length) {
                        order = java.util.Arrays.copyOf(order, size * 2);
                    }
                    order[size] = id;
                    return size++;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void grow() {
            int[] oldKeys = keys, oldValues = values;
            keys = new int[oldKeys.length * 2];
            values = new int[oldKeys.length * 2];
            java.util.Arrays.fill(keys, -1);
            int mask = keys.length - 1;
            for (int i = 0; i < oldKeys.length; i++) {
                if (oldKeys[i] != -1) {
                    int slot = (oldKeys[i] * 0x9E3779B9) >>> 16 & mask;
                    while (keys[slot] != -1) {
                        slot = (slot + 1) & mask;
                    }
                    keys[slot] = oldKeys[i];
                    values[slot] = oldValues[i];
                }
            }
        }

        int size() {
            return size;
        }

        int idAt(int firstSeenIndex) {
            return order[firstSeenIndex];
        }
    }
}
