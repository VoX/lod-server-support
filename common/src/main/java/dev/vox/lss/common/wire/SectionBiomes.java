package dev.vox.lss.common.wire;

import dev.vox.lss.common.FaultCounters;

/**
 * One section's biomes in the two layouts vanilla has stored them in, and the way from
 * one to the other (the 26.4 line plan §3.1): 64 entries, one per 4x4x4 cell, up to
 * Minecraft 26.3; 4096 entries, one per block, from 26.4 ({@link BiomeShape}). No
 * Minecraft type is used here, so both NBT serializers, both translators and their
 * tests share the same rules on every line.
 *
 * <p><b>The two directions.</b>
 * <ul>
 *   <li>4096 to 64 ({@link #sampleIndex}): a cell takes the biome of the block at
 *       section-local {@code 4q+2} on each axis. Exact for data that was expanded from
 *       64 cells. For real per-block data it is a choice, and vanilla has no inverse to
 *       hold it to: 26.4 fills a block's biome through its seeded fuzzy zoom ({@code
 *       BiomeManager.getBiome}: subtract 2, shift, then the nearest of the eight
 *       surrounding noise cells after a seeded random offset on each of them). The
 *       block at {@code 4q+2} sits on noise cell {@code q} before the offsets, so
 *       {@code q} is the likeliest source of its biome, not a certain one. Visible
 *       only where a biome border runs through a cell.</li>
 *   <li>64 to 4096 ({@link #cellOf}): every block takes its cell's biome.</li>
 * </ul>
 * A reduction of an expansion gives the cells back.
 *
 * <p><b>Raw region NBT.</b> A chunk the running version has not saved again is still in
 * the layout of the version that saved it: LSS reads region files without the
 * DataFixer, and {@code DataVersion} is unread by decision (gating on it would turn an
 * upgraded world into a generation storm). So the two forms are told apart by the
 * LENGTH of the {@code data} array alone ({@link #rawEntries}): both pack at
 * {@code ceillog2(palette size)} bits, and at no width from 1 to 12 does a 64-entry
 * array have the length of a 4096-entry one. A one-entry palette has no data and is
 * uniform in either form. A longer palette whose data fits neither length is data LSS
 * does not know: the section is served with the default biome and the event is counted
 * ({@code biome.shape} in the server's diagnostics), because the silent version of that
 * fallback is plains-coloured terrain everywhere after an upgrade.
 */
public final class SectionBiomes {
    private SectionBiomes() {}

    private static final int CELLS = 64;
    private static final int BLOCKS = 4096;
    private static final long[] NO_DATA = new long[0];

    /**
     * The index in a per-block container (vanilla's order: y, then z, then x, 4 bits
     * each) of the block a cell is read at: {@code 4q+2} on each axis, where {@code q}
     * is the cell's own coordinate (the 64-entry order is y, z, x at 2 bits each).
     */
    public static int sampleIndex(int cell) {
        int qx = cell & 3, qz = (cell >> 2) & 3, qy = (cell >> 4) & 3;
        return ((4 * qy + 2) << 8) | ((4 * qz + 2) << 4) | (4 * qx + 2);
    }

    /** The cell (64-entry index) that a block (per-block index) lies in. */
    public static int cellOf(int block) {
        int x = block & 15, z = (block >> 4) & 15, y = (block >> 8) & 15;
        return ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2);
    }

    /** {@link #sampleCells(long[], int, int[], int, int, FaultCounters)} asked not to
     *  repair: a sampled index beyond the palette is a {@link WireFormatException}. */
    static final int STRICT = -1;

    /**
     * {@link #sampleCells(long[], int, int[], int, int, FaultCounters)} for a caller
     * that owns its input (tools, tests): a sampled index beyond the palette is a
     * {@link WireFormatException}.
     */
    static int[] sampleCells(long[] data, int bits, int[] palette) {
        return sampleCells(data, bits, palette, STRICT, 0, null);
    }

    /**
     * The 64 cells of a packed per-block container (4096 values at {@code bits}; the
     * {@code SimpleBitStorage} layout). With a palette the values are indices into it
     * and the result holds palette VALUES; without one ({@code null}: a container that
     * holds its values directly) the values themselves. Only the 64 sampled values are
     * read, so an index beyond the palette matters only where a cell takes it.
     *
     * <p><b>A sampled index beyond the palette</b> is in the file, not made by LSS:
     * bit-rot, or a region an editor wrote. The game's own {@code
     * PalettedContainer.unpack} copies a per-block biome array unchecked at every
     * indexed width, so a loaded chunk holds it too and writes it out again. The
     * serving paths pass the default biome as {@code beyondPalette}: that cell reads as
     * it, the rest of the section keeps its biomes, and the section is counted once as
     * {@code biome.shape} (the count a 64-entry tag with such an index already gets).
     * Throwing here failed the whole column on every serve, and from a region file the
     * failure read as "not there", which can end in generation over terrain that is
     * fine. With {@link #STRICT} it stays a {@link WireFormatException}.
     *
     * @param beyondPalette the value of a cell whose sampled index the palette does not
     *                      have, or {@link #STRICT}
     * @param sectionY      for the diagnostics line only
     * @throws WireFormatException on a wrong data length, or under {@link #STRICT} on a
     *                             sampled index beyond the palette
     */
    static int[] sampleCells(long[] data, int bits, int[] palette, int beyondPalette,
                             int sectionY, FaultCounters faults) {
        if (bits <= 0 || bits > 32) {
            throw new WireFormatException("biome container width " + bits);
        }
        int valuesPerLong = 64 / bits;
        int expected = (BLOCKS + valuesPerLong - 1) / valuesPerLong;
        if (data.length != expected) {
            throw new WireFormatException("per-block biome data has " + data.length
                    + " longs, " + bits + " bits imply " + expected);
        }
        int[] cells = new int[CELLS];
        int beyond = -1;
        for (int cell = 0; cell < CELLS; cell++) {
            int value = valueAt(data, bits, sampleIndex(cell));
            if (palette == null) {
                cells[cell] = value;
            } else if (value < palette.length) {
                cells[cell] = palette[value];
            } else if (beyondPalette == STRICT) {
                throw new WireFormatException("packed biome value " + value
                        + " outside palette of " + palette.length);
            } else {
                cells[cell] = beyondPalette;
                if (beyond < 0) {
                    beyond = value;
                }
            }
        }
        if (beyond >= 0 && faults != null) {       // a caller that counts nothing still gets the default
            int first = beyond;
            int n = palette.length;
            faults.record(FaultCounters.Site.BIOME_SHAPE, () -> "the per-block biomes of"
                    + " section Y=" + sectionY + " point at entry " + first + " of a palette of "
                    + n + " at a block a cell is read at; such cells have the default biome");
        }
        return cells;
    }

    /** 64 cells as 4096 per-block values: every block takes its cell's value. */
    static int[] expandCells(int[] cells) {
        int[] blocks = new int[BLOCKS];
        for (int block = 0; block < BLOCKS; block++) {
            blocks[block] = cells[cellOf(block)];
        }
        return blocks;
    }

    private static int valueAt(long[] data, int bits, int index) {
        int valuesPerLong = 64 / bits;
        return (int) ((data[index / valuesPerLong] >>> ((index % valuesPerLong) * bits))
                & ((1L << bits) - 1));
    }

    /**
     * Which form a raw {@code biomes} tag is in, by its data length alone: 64, 4096, or
     * -1 for neither (no data, or a length neither form has for this palette). Both
     * forms pack at {@code ceillog2(paletteSize)} bits on disk, whatever the container
     * does in memory. Asked for palettes of two or more; a one-entry palette is uniform
     * and has no data to tell by.
     */
    public static int rawEntries(int paletteSize, int dataLongs) {
        if (paletteSize < 2 || paletteSize > BLOCKS || dataLongs <= 0) {
            return -1;
        }
        int valuesPerLong = 64 / (32 - Integer.numberOfLeadingZeros(paletteSize - 1));
        if (dataLongs == (CELLS + valuesPerLong - 1) / valuesPerLong) {
            return CELLS;
        }
        if (dataLongs == (BLOCKS + valuesPerLong - 1) / valuesPerLong) {
            return BLOCKS;
        }
        return -1;
    }

    /**
     * A raw {@code biomes} tag of the OTHER form, re-shaped to a line's native
     * container: {@code order} lists the palette entries the cells use (indices into
     * the tag's own palette, in the order the cells first use them; entries no cell
     * uses are dropped and entries with one value merged), and {@code data} is the
     * native-sized array packed at {@code bits = ceillog2(order.length)} (no data for
     * one entry). That is the layout vanilla itself writes to disk, so a serializer can
     * emit it as a container or hand it to the line's own codec, and both give the same
     * bytes.
     */
    public record Reshaped(int bits, int[] order, long[] data) {
        /** The values of the kept palette entries, in {@link #order}. */
        public int[] pick(int[] paletteValues) {
            int[] out = new int[this.order.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = paletteValues[this.order[i]];
            }
            return out;
        }
    }

    /**
     * A raw {@code biomes} tag of the OTHER form as its 64 cells, before anything is
     * packed: {@code order} as in {@link Reshaped}, and {@code cells} the slot in it of
     * each of the 64 cells. On a line whose native section holds 4096 entries this is
     * what the tag of an upgraded world holds (64 cells, under {@code noise_biomes} or
     * in a chunk the older game saved), and v20 carries 64 cells as well: a serializer
     * that emits v20 without a native body in between takes the cells as they are
     * ({@code NativeToV20Translator.convertBiomeCells}) and asks for {@link
     * #nativeData} only where a native container is really written. Expanding to 4096
     * entries, packing them and sampling 64 back gives the same cells: that round trip
     * was most of the cost of serving a section with more than one biome from an
     * upgraded world.
     */
    public record Cells(int[] order, int[] cells) {
        /** The width a container of the kept entries packs at ({@code 0}: one entry). */
        public int bits() {
            return this.order.length == 1 ? 0 : 32 - Integer.numberOfLeadingZeros(this.order.length - 1);
        }

        /** The values of the kept palette entries, in {@link #order}. */
        public int[] pick(int[] paletteValues) {
            int[] out = new int[this.order.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = paletteValues[this.order[i]];
            }
            return out;
        }

        /** The data of the native container of these cells: {@link Reshaped#data}. */
        public long[] nativeData(BiomeShape nativeBiomes) {
            return SectionBiomes.nativeData(this.cells, bits(), nativeBiomes);
        }
    }

    /**
     * The packed data of a native container that holds {@code cells} (64 slots, at
     * {@code bits}): every block its cell's slot where the shape is per block, the
     * cells themselves where it is not; no data at zero bits.
     */
    public static long[] nativeData(int[] cells, int bits, BiomeShape nativeBiomes) {
        return bits == 0 ? NO_DATA
                : WireSectionCursor.pack(nativeBiomes.perBlock() ? expandCells(cells) : cells, bits);
    }

    /** How many longs {@link #nativeData} gives, without making them. */
    public static int nativeDataLongs(int bits, BiomeShape nativeBiomes) {
        if (bits == 0) {
            return 0;
        }
        int valuesPerLong = 64 / bits;
        return (nativeBiomes.entries() + valuesPerLong - 1) / valuesPerLong;
    }

    /**
     * {@link #otherForm(int[], long[], int, BiomeShape, FaultCounters)} for this line's
     * native shape, counting into the registry diagnostics read.
     */
    public static Reshaped otherForm(int[] paletteValues, long[] data, int sectionY) {
        return otherForm(paletteValues, data, sectionY, NativeSectionShape.NATIVE_BIOMES,
                FaultCounters.global());
    }

    /**
     * {@link #otherFormCells(int[], long[], int, BiomeShape, FaultCounters)} for this
     * line's native shape, counting into the registry diagnostics read.
     */
    public static Cells otherFormCells(int[] paletteValues, long[] data, int sectionY) {
        return otherFormCells(paletteValues, data, sectionY, NativeSectionShape.NATIVE_BIOMES,
                FaultCounters.global());
    }

    /**
     * Reads a raw {@code biomes} tag that is NOT in the native form. {@code
     * paletteValues} are the tag's palette entries (two or more, all of them known: an
     * unknown biome name is the caller's quiet default and never comes here), as any
     * numbers that are equal exactly for equal biomes; {@code data} is its long array,
     * or null when it has none.
     *
     * <p>Returns the {@link Reshaped} biomes when the tag is in the other known form;
     * null otherwise, and then the caller serves its default. Null is silent when the
     * data has the native form's length (the tag is the line's own codec's to read, and
     * its refusal is not a shape LSS failed to recognize). It is counted, as {@code
     * biome.shape}, when the data fits neither form or a cell points beyond the palette.
     */
    public static Reshaped otherForm(int[] paletteValues, long[] data, int sectionY,
                                     BiomeShape nativeBiomes, FaultCounters faults) {
        Cells cells = otherFormCells(paletteValues, data, sectionY, nativeBiomes, faults);
        return cells == null ? null
                : new Reshaped(cells.bits(), cells.order(), cells.nativeData(nativeBiomes));
    }

    /**
     * {@link #otherForm(int[], long[], int, BiomeShape, FaultCounters)} up to the 64
     * cells: the same reading, the same answers of null and the same counts, without
     * the native container's data.
     */
    public static Cells otherFormCells(int[] paletteValues, long[] data, int sectionY,
                                       BiomeShape nativeBiomes, FaultCounters faults) {
        int n = paletteValues.length;
        int longs = data == null ? 0 : data.length;
        int form = rawEntries(n, longs);
        if (form == nativeBiomes.entries()) {
            return null;
        }
        if (form < 0) {
            faults.record(FaultCounters.Site.BIOME_SHAPE, () -> "the biomes of section Y="
                    + sectionY + " (a palette of " + n + ", " + longs + " data longs) are"
                    + " in neither the 64-entry nor the 4096-entry layout");
            return null;
        }
        int bits = 32 - Integer.numberOfLeadingZeros(n - 1);
        // The 64 cells as slots of the kept palette, entries kept in first-use order.
        int[] cells = new int[CELLS];
        int[] slotOf = new int[n];
        java.util.Arrays.fill(slotOf, -1);
        int[] order = new int[Math.min(n, CELLS)];
        int kept = 0;
        for (int cell = 0; cell < CELLS; cell++) {
            int index = valueAt(data, bits, form == BLOCKS ? sampleIndex(cell) : cell);
            if (index >= n) {
                faults.record(FaultCounters.Site.BIOME_SHAPE, () -> "the biomes of section Y="
                        + sectionY + " point at entry " + index + " of a palette of " + n);
                return null;
            }
            int slot = slotOf[index];
            if (slot < 0) {
                for (int s = 0; s < kept && slot < 0; s++) {
                    if (paletteValues[order[s]] == paletteValues[index]) {
                        slot = s;
                    }
                }
                if (slot < 0) {
                    slot = kept;
                    order[kept++] = index;
                }
                slotOf[index] = slot;
            }
            cells[cell] = slot;
        }
        return new Cells(java.util.Arrays.copyOf(order, kept), cells);
    }
}
