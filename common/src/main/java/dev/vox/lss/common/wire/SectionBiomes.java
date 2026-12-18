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

    /**
     * The 64 cells of a packed per-block container (4096 values at {@code bits}; the
     * {@code SimpleBitStorage} layout). With a palette the values are indices into it
     * and the result holds palette VALUES; without one ({@code null}: a container that
     * holds its values directly) the values themselves. Only the 64 sampled values are
     * read, so an index beyond the palette is the pinned failure only where a cell
     * takes it.
     *
     * @throws WireFormatException on a wrong data length or a sampled index beyond the
     *                             palette
     */
    static int[] sampleCells(long[] data, int bits, int[] palette) {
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
        for (int cell = 0; cell < CELLS; cell++) {
            int value = valueAt(data, bits, sampleIndex(cell));
            if (palette == null) {
                cells[cell] = value;
            } else if (value < palette.length) {
                cells[cell] = palette[value];
            } else {
                throw new WireFormatException("packed biome value " + value
                        + " outside palette of " + palette.length);
            }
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
     * {@link #otherForm(int[], long[], int, BiomeShape, FaultCounters)} for this line's
     * native shape, counting into the registry diagnostics read.
     */
    public static Reshaped otherForm(int[] paletteValues, long[] data, int sectionY) {
        return otherForm(paletteValues, data, sectionY, NativeSectionShape.NATIVE_BIOMES,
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
        int outBits = kept == 1 ? 0 : 32 - Integer.numberOfLeadingZeros(kept - 1);
        long[] packed = outBits == 0 ? NO_DATA
                : WireSectionCursor.pack(nativeBiomes.perBlock() ? expandCells(cells) : cells, outBits);
        return new Reshaped(outBits, java.util.Arrays.copyOf(order, kept), packed);
    }
}
