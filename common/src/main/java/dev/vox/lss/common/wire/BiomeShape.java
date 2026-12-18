package dev.vox.lss.common.wire;

/**
 * The geometry of one section's biome container: how many entries it holds, and the
 * widest palette that is still INDEXED (a wider container holds registry ids directly).
 *
 * <p>Vanilla has had two, and they are the only two this record accepts:
 * <ul>
 *   <li>{@link #PER_CELL} — 64 entries, one per 4x4x4 cell, palettes up to 3 bits. The
 *       native shape up to Minecraft 26.3, the shape of a chunk saved by those versions,
 *       and the shape v20 carries on EVERY line (wire spec).</li>
 *   <li>{@link #PER_BLOCK} — 4096 entries, one per block, palettes up to 8 bits. The
 *       native shape from 26.4 ({@code Strategy.createForBiomes} went from 2 to 4 bits
 *       an axis there) and the shape of a chunk 26.4 saved.</li>
 * </ul>
 *
 * <p>Which of the two a line's NATIVE layout uses is line data
 * ({@link NativeSectionShape#NATIVE_BIOMES}). The cursor and the translators take it as
 * an argument with the line's own as the default, so the shape this line does not have
 * is tested here all the same.
 */
public record BiomeShape(int entries, int maxIndexedBits) {

    /** One biome per 4x4x4 cell: 64 entries, indexed up to 3 bits. */
    public static final BiomeShape PER_CELL = new BiomeShape(64, 3);

    /** One biome per block: 4096 entries, indexed up to 8 bits. */
    public static final BiomeShape PER_BLOCK = new BiomeShape(4096, 8);

    public BiomeShape {
        if (!(entries == 64 && maxIndexedBits == 3) && !(entries == 4096 && maxIndexedBits == 8)) {
            throw new IllegalArgumentException("no biome container has " + entries
                    + " entries with palettes up to " + maxIndexedBits
                    + " bits (known: 64 with 3, 4096 with 8)");
        }
    }

    /** True for the per-block shape: the one that is reduced to 64 cells for v20 and
     *  that 64 cells are expanded to. */
    public boolean perBlock() {
        return this.entries == 4096;
    }
}
