package dev.vox.lss.common.wire;

import dev.vox.lss.common.FaultCounters;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two biome layouts and the way between them ({@link SectionBiomes}, the 26.4 line
 * plan §3.1 and §7). Every case names its shape, so the layout this line does not have
 * natively (4096 entries up to 26.3, 64 from 26.4) is pinned here all the same, and
 * the suite reads the same on every line.
 */
class SectionBiomesTest {

    /** A per-block index written out by hand: vanilla's container order is y, z, x. */
    private static int block(int x, int y, int z) {
        return y * 256 + z * 16 + x;
    }

    /** A cell index written out by hand: the same order at two bits an axis. */
    private static int cell(int qx, int qy, int qz) {
        return qy * 16 + qz * 4 + qx;
    }

    /** The block a cell must be read at, written out by hand: fixtures never ask the
     *  code under test where the centre is. */
    private static int centre(int cell) {
        return block(4 * (cell % 4) + 2, 4 * (cell / 16) + 2, 4 * ((cell / 4) % 4) + 2);
    }

    private static int bitsFor(int paletteSize) {
        return 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
    }

    private static int longsFor(int entries, int bits) {
        int perLong = 64 / bits;
        return (entries + perLong - 1) / perLong;
    }

    /** A registry of its own: nothing here may touch the process-wide counters. */
    private static final class Faults {
        final List<String> lines = new ArrayList<>();
        final FaultCounters counters = new FaultCounters(() -> 0L, this.lines::add);

        long count() {
            return this.counters.count(FaultCounters.Site.BIOME_SHAPE);
        }
    }

    // ---- the sampling point and its inverse ------------------------------------

    @Test
    void aCellIsReadAtTheBlockInItsCentre() {
        // Section-local 4q+2 on each axis: the block that sits on noise cell q before
        // vanilla's fuzzy zoom adds its seeded offsets (the likeliest source of that
        // block's biome, not a certain one; exact for data expanded from 64 cells).
        // Literals first, so that a rule that is off by one block on any axis has no way
        // to agree with its own arithmetic.
        assertEquals(546, SectionBiomes.sampleIndex(0), "cell (0,0,0) reads block (2,2,2)");
        assertEquals(550, SectionBiomes.sampleIndex(1), "cell (1,0,0) reads block (6,2,2)");
        assertEquals(610, SectionBiomes.sampleIndex(4), "cell (0,0,1) reads block (2,2,6)");
        assertEquals(1570, SectionBiomes.sampleIndex(16), "cell (0,1,0) reads block (2,6,2)");
        assertEquals(3822, SectionBiomes.sampleIndex(63), "cell (3,3,3) reads block (14,14,14)");
        for (int qy = 0; qy < 4; qy++) {
            for (int qz = 0; qz < 4; qz++) {
                for (int qx = 0; qx < 4; qx++) {
                    assertEquals(block(4 * qx + 2, 4 * qy + 2, 4 * qz + 2),
                            SectionBiomes.sampleIndex(cell(qx, qy, qz)),
                            "cell (" + qx + "," + qy + "," + qz + ")");
                }
            }
        }
    }

    @Test
    void everyBlockLiesInTheCellThatIsReadInsideIt() {
        int[] blocksOfCell = new int[64];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int c = SectionBiomes.cellOf(block(x, y, z));
                    assertEquals(cell(x / 4, y / 4, z / 4), c,
                            "block (" + x + "," + y + "," + z + ")");
                    blocksOfCell[c]++;
                }
            }
        }
        for (int c = 0; c < 64; c++) {
            assertEquals(64, blocksOfCell[c], "a cell is 4x4x4 blocks");
            assertEquals(c, SectionBiomes.cellOf(SectionBiomes.sampleIndex(c)),
                    "the block a cell is read at lies in that cell");
        }
    }

    @Test
    void reducingAnExpansionGivesTheCellsBack() {
        var rng = new Random(0x264);
        int[] cells = new int[64];
        for (int i = 0; i < 64; i++) {
            cells[i] = rng.nextInt(200);
        }
        int[] blocks = SectionBiomes.expandCells(cells);
        assertEquals(4096, blocks.length);
        assertArrayEquals(cells, SectionBiomes.sampleCells(
                WireSectionCursor.pack(blocks, 8), 8, null),
                "values held directly (no palette)");
        int[] identityPalette = new int[256];
        for (int i = 0; i < 256; i++) {
            identityPalette[i] = 1000 + i;
        }
        int[] viaPalette = SectionBiomes.sampleCells(
                WireSectionCursor.pack(blocks, 8), 8, identityPalette);
        for (int i = 0; i < 64; i++) {
            assertEquals(1000 + cells[i], viaPalette[i], "a palette gives its VALUE, cell " + i);
        }
    }

    @Test
    void samplingReadsOnlyTheSixtyFourCentres() {
        // Every block that is not a centre holds 7; a reduction that read any other
        // block of a cell (its corner, say) would see it.
        int[] blocks = new int[4096];
        java.util.Arrays.fill(blocks, 7);
        for (int c = 0; c < 64; c++) {
            blocks[centre(c)] = c % 5;
        }
        int[] cells = SectionBiomes.sampleCells(WireSectionCursor.pack(blocks, 3), 3, null);
        for (int c = 0; c < 64; c++) {
            assertEquals(c % 5, cells[c], "cell " + c);
        }
    }

    @Test
    void aSampledIndexBeyondThePaletteReadsAsTheGivenBiomeAndIsCountedOncePerSection() {
        // Three entries pack at two bits, so 3 is an index the palette does not have.
        // Two cells are read at such a block; a block no cell is read at holds it too.
        int[] palette = {11, 12, 13};
        int[] blocks = new int[4096];
        for (int b = 0; b < 4096; b++) {
            blocks[b] = b % 3;
        }
        int[] rotten = blocks.clone();
        rotten[centre(9)] = 3;
        rotten[centre(40)] = 3;
        rotten[block(0, 0, 0)] = 3;
        var faults = new FaultCounters(() -> 0L, line -> { });
        int[] cells = SectionBiomes.sampleCells(WireSectionCursor.pack(rotten, 2), 2, palette, 77, -3, faults);
        for (int c = 0; c < 64; c++) {
            assertEquals(c == 9 || c == 40 ? 77 : palette[blocks[centre(c)]], cells[c], "cell " + c);
        }
        assertEquals(1, faults.count(FaultCounters.Site.BIOME_SHAPE), "once for the section, not once a cell");
        // A caller that names a default and no counters gets the same cells, not an exception.
        assertArrayEquals(cells, SectionBiomes.sampleCells(WireSectionCursor.pack(rotten, 2), 2, palette, 77, -3, null));

        // The same index where no cell is read changes nothing and counts nothing.
        int[] unsampled = blocks.clone();
        unsampled[block(0, 0, 0)] = 3;
        unsampled[block(15, 15, 15)] = 3;
        var quiet = new FaultCounters(() -> 0L, line -> { });
        assertArrayEquals(SectionBiomes.sampleCells(WireSectionCursor.pack(blocks, 2), 2, palette, 77, -3, quiet),
                SectionBiomes.sampleCells(WireSectionCursor.pack(unsampled, 2), 2, palette, 77, -3, quiet));
        assertEquals(0, quiet.count(FaultCounters.Site.BIOME_SHAPE));

        // A wrong length is no biome to default: it stays a refusal with a default named.
        assertThrows(WireFormatException.class,
                () -> SectionBiomes.sampleCells(new long[4], 3, new int[] {1, 2, 3, 4, 5}, 77, -3, quiet));
    }

    @Test
    void samplingRefusesAWrongLengthAndASampledIndexBeyondThePalette() {
        assertThrows(WireFormatException.class,
                () -> SectionBiomes.sampleCells(new long[4], 3, new int[] {1, 2, 3, 4, 5}),
                "four longs are 64 entries, not 4096");
        int[] blocks = new int[4096];
        blocks[centre(9)] = 3;
        long[] data = WireSectionCursor.pack(blocks, 2);
        assertThrows(WireFormatException.class,
                () -> SectionBiomes.sampleCells(data, 2, new int[] {1, 2, 3}),
                "index 3 of a three-entry palette, at a block a cell is read at");
        // The same index where no cell is read is never looked at.
        int[] unsampled = new int[4096];
        unsampled[block(0, 0, 0)] = 3;
        assertEquals(64, SectionBiomes.sampleCells(
                WireSectionCursor.pack(unsampled, 2), 2, new int[] {1, 2, 3}).length);
    }

    // ---- which form a raw tag is in ---------------------------------------------

    @Test
    void theFormOfARawTagIsToldByItsDataLengthAlone() {
        assertEquals(64, SectionBiomes.rawEntries(2, 1), "two biomes, one bit: 64 entries fit one long");
        assertEquals(4096, SectionBiomes.rawEntries(2, 64), "two biomes, one bit: 4096 entries are 64 longs");
        assertEquals(64, SectionBiomes.rawEntries(5, 4), "five biomes, three bits, 21 a long: 4 longs");
        assertEquals(4096, SectionBiomes.rawEntries(5, 196), "five biomes, three bits: 196 longs");
        assertEquals(64, SectionBiomes.rawEntries(10, 4), "ten biomes, four bits: 64 entries are 4 longs");
        assertEquals(4096, SectionBiomes.rawEntries(200, 512), "two hundred biomes, eight bits: 512 longs");
        for (int n = 2; n <= 4096; n++) {
            int bits = bitsFor(n);
            int cellLongs = longsFor(64, bits);
            int blockLongs = longsFor(4096, bits);
            assertTrue(cellLongs < blockLongs, "the two lengths never meet (palette of " + n + ")");
            assertEquals(64, SectionBiomes.rawEntries(n, cellLongs), "palette of " + n);
            assertEquals(4096, SectionBiomes.rawEntries(n, blockLongs), "palette of " + n);
            assertEquals(-1, SectionBiomes.rawEntries(n, cellLongs + 1), "palette of " + n);
            assertEquals(-1, SectionBiomes.rawEntries(n, blockLongs - 1), "palette of " + n);
            assertEquals(-1, SectionBiomes.rawEntries(n, blockLongs + 1), "palette of " + n);
            assertEquals(-1, SectionBiomes.rawEntries(n, 0), "no data, palette of " + n);
        }
        // One entry is uniform in either form and has no data to tell by; the callers
        // never ask. Nothing is a form of an empty or an impossible palette.
        assertEquals(-1, SectionBiomes.rawEntries(1, 1));
        assertEquals(-1, SectionBiomes.rawEntries(0, 1));
        assertEquals(-1, SectionBiomes.rawEntries(4097, 1366));
    }

    // ---- a raw tag of the other form, re-shaped to the native container -----------

    @Test
    void perBlockDataIsSampledForALineWithCells() {
        // A chunk 26.4 saved, read where the native section holds 64 cells. Palette
        // entry 0 is used by no centre; entry 3 is the first a cell uses.
        int[] palette = {100, 200, 300, 400};
        int[] blocks = new int[4096]; // entry 0 everywhere a cell is NOT read
        int[] expected = new int[64];
        for (int c = 0; c < 64; c++) {
            expected[c] = c == 0 ? 3 : 1 + c % 3;
            blocks[centre(c)] = expected[c];
        }
        var faults = new Faults();
        var shaped = SectionBiomes.otherForm(palette, WireSectionCursor.pack(blocks, 2), 5,
                BiomeShape.PER_CELL, faults.counters);
        assertNotNull(shaped);
        // First use: cell 0 takes entry 3, cell 1 entry 2 (1 + 1 % 3), cell 2 entry 3
        // again, cell 3 entry 1. Entry 0 is used by no cell and is gone.
        assertArrayEquals(new int[] {3, 2, 1}, shaped.order());
        assertArrayEquals(new int[] {400, 300, 200}, shaped.pick(palette));
        assertEquals(2, shaped.bits(), "three entries: ceillog2 = 2");
        int[] slots = WireSectionCursor.unpack(shaped.data(), 2, 64);
        for (int c = 0; c < 64; c++) {
            assertEquals(palette[expected[c]], shaped.pick(palette)[slots[c]], "cell " + c);
        }
        assertEquals(0, faults.count(), "a known form is no failure");
    }

    @Test
    void cellDataFillsEveryBlockForALineWithPerBlockBiomes() {
        // A chunk saved before 26.4, read where the native section holds 4096 entries.
        int[] palette = {11, 22, 33, 44, 55};
        int[] cells = new int[64];
        for (int c = 0; c < 64; c++) {
            cells[c] = (c * 7) % 5;
        }
        var faults = new Faults();
        var shaped = SectionBiomes.otherForm(palette, WireSectionCursor.pack(cells, 3), -2,
                BiomeShape.PER_BLOCK, faults.counters);
        assertNotNull(shaped);
        assertEquals(3, shaped.bits(), "five entries: ceillog2 = 3");
        assertEquals(longsFor(4096, 3), shaped.data().length, "the native array holds 4096 entries");
        int[] kept = shaped.pick(palette);
        int[] slots = WireSectionCursor.unpack(shaped.data(), 3, 4096);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(palette[cells[cell(x / 4, y / 4, z / 4)]],
                            kept[slots[block(x, y, z)]],
                            "block (" + x + "," + y + "," + z + ")");
                }
            }
        }
        assertEquals(0, faults.count());
    }

    @Test
    void theReshapedPaletteIsTheOneVanillaWritesToDisk() {
        // First-use order, no entry that no cell uses, entries of one value merged,
        // ceillog2 bits: the result is the same whichever line re-shapes it and equal
        // to what a fresh save of those cells holds.
        int[] palette = {5, 9, 5, 7, 8}; // entries 0 and 2 are one biome; 4 is unused
        int[] cells = new int[64];
        for (int c = 0; c < 64; c++) {
            cells[c] = new int[] {2, 3, 0, 1}[c % 4];
        }
        int[] blocks = SectionBiomes.expandCells(cells);
        var faults = new Faults();
        var fromBlocks = SectionBiomes.otherForm(palette, WireSectionCursor.pack(blocks, 3), 0,
                BiomeShape.PER_CELL, faults.counters);
        var fromCells = SectionBiomes.otherForm(palette, WireSectionCursor.pack(cells, 3), 0,
                BiomeShape.PER_BLOCK, faults.counters);
        assertArrayEquals(new int[] {5, 7, 9}, fromBlocks.pick(palette),
                "5 (entry 2, then entry 0 again), 7, 9; no 8");
        assertArrayEquals(new int[] {5, 7, 9}, fromCells.pick(palette));
        assertEquals(2, fromBlocks.bits());
        assertEquals(2, fromCells.bits());
        assertArrayEquals(new int[] {0, 1, 0, 2}, java.util.Arrays.copyOf(
                WireSectionCursor.unpack(fromBlocks.data(), 2, 64), 4));
        // The per-block result is the cell result with every block filled.
        assertArrayEquals(
                SectionBiomes.expandCells(WireSectionCursor.unpack(fromBlocks.data(), 2, 64)),
                WireSectionCursor.unpack(fromCells.data(), 2, 4096));
    }

    @Test
    void aSectionOfOneBiomeAfterSamplingHasNoData() {
        int[] blocks = new int[4096];
        blocks[block(0, 0, 0)] = 1; // a corner block of another biome: no cell reads it
        var shaped = SectionBiomes.otherForm(new int[] {70, 80},
                WireSectionCursor.pack(blocks, 1), 0, BiomeShape.PER_CELL, new Faults().counters);
        assertEquals(0, shaped.bits());
        assertEquals(0, shaped.data().length);
        assertArrayEquals(new int[] {70}, shaped.pick(new int[] {70, 80}));
    }

    @Test
    void aTagInTheNativeFormIsNotReshapedAndNotCounted() {
        // The line's own form is the line's own codec's to read. When that codec
        // refuses it (the callers only ask then), the refusal is not a shape LSS failed
        // to recognize.
        var faults = new Faults();
        assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, new long[2], 0,
                BiomeShape.PER_CELL, faults.counters), "64 entries at 2 bits where cells are native");
        assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, new long[128], 0,
                BiomeShape.PER_BLOCK, faults.counters), "4096 entries at 2 bits where blocks are native");
        assertEquals(0, faults.count());
        assertTrue(faults.lines.isEmpty());
    }

    @Test
    void dataOfNeitherFormIsCountedAndSaysWhatItSaw() {
        for (var shape : new BiomeShape[] {BiomeShape.PER_CELL, BiomeShape.PER_BLOCK}) {
            var faults = new Faults();
            assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, new long[3], 12,
                    shape, faults.counters), "three longs are neither 2 nor 128");
            assertEquals(1, faults.count(), shape + ": a length neither form has");
            assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, null, 12,
                    shape, faults.counters), "a palette of three needs data");
            assertEquals(2, faults.count(), shape + ": no data at all");
            assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, new long[0], 12,
                    shape, faults.counters));
            assertEquals(3, faults.count(), shape + ": an empty array");
            assertEquals(1, faults.lines.size(), "one line, the rest is the count");
            String line = faults.lines.get(0);
            assertTrue(line.contains("biome.shape"), line);
            assertTrue(line.contains("Y=12") && line.contains("palette of 3")
                    && line.contains("3 data longs"), line);
            assertTrue(line.contains("default biome"), "the line says what was served: " + line);
        }
    }

    @Test
    void anIndexBeyondThePaletteInTheOtherFormIsCounted() {
        // Three entries at two bits leave index 3 free: a cell that holds it points at
        // nothing, in either direction.
        int[] cells = new int[64];
        cells[40] = 3;
        var faults = new Faults();
        assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, WireSectionCursor.pack(cells, 2), 0,
                BiomeShape.PER_BLOCK, faults.counters));
        assertEquals(1, faults.count());
        int[] blocks = new int[4096];
        blocks[centre(40)] = 3;
        assertNull(SectionBiomes.otherForm(new int[] {1, 2, 3}, WireSectionCursor.pack(blocks, 2), 0,
                BiomeShape.PER_CELL, faults.counters));
        assertEquals(2, faults.count());
    }

    @Test
    void theShapeIsOneOfTheTwoVanillaHas() {
        assertEquals(new BiomeShape(64, 3), BiomeShape.PER_CELL);
        assertEquals(new BiomeShape(4096, 8), BiomeShape.PER_BLOCK);
        assertTrue(BiomeShape.PER_BLOCK.perBlock());
        assertTrue(!BiomeShape.PER_CELL.perBlock());
        // A line that changes one constant and not the other must not start.
        assertThrows(IllegalArgumentException.class, () -> new BiomeShape(4096, 3));
        assertThrows(IllegalArgumentException.class, () -> new BiomeShape(64, 8));
        assertThrows(IllegalArgumentException.class, () -> new BiomeShape(512, 6));
        assertEquals(new BiomeShape(NativeSectionShape.NATIVE_BIOME_ENTRIES,
                        NativeSectionShape.NATIVE_BIOME_PALETTE_MAX_BITS),
                NativeSectionShape.NATIVE_BIOMES, "the argument is the two line fields");
    }
}
