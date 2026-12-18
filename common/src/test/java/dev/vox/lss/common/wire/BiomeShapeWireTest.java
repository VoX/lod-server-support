package dev.vox.lss.common.wire;

import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.common.wire.WireSectionCursor.Layout;
import dev.vox.lss.common.wire.WireSectionCursor.WireColumn;
import dev.vox.lss.common.wire.WireSectionCursor.WireContainer;
import dev.vox.lss.common.wire.WireSectionCursor.WireSection;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The native biome shape as an argument of the cursor and both translators (the 26.4
 * line plan §3.1 and §7): a section's NATIVE biome container holds 64 entries up to
 * Minecraft 26.3 and 4096 from 26.4, and v20 holds 64 on every line. Every case names
 * the shape it drives, so what a line with per-block biomes does (reduce on the way to
 * v20, expand on the way out, the same bytes on the direct and the translate route) is
 * pinned on a line that has cells, and the other way round. Nothing here depends on
 * the line's own constants except the case that says so.
 */
class BiomeShapeWireTest {

    private static final BiomeShape CELLS = BiomeShape.PER_CELL;
    private static final BiomeShape BLOCKS = BiomeShape.PER_BLOCK;

    private static final IntFunction<String> BLOCK_NAMES = id -> "minecraft:block_" + id;
    private static final IntFunction<String> BIOME_NAMES = id -> "minecraft:biome_" + id;
    private static final int BIOME_REGISTRY = 400;

    private static final ToIntFunction<String> BLOCK_IDS =
            name -> Integer.parseInt(name.substring("minecraft:block_".length()));
    private static final ToIntFunction<String> BIOME_IDS =
            name -> Integer.parseInt(name.substring("minecraft:biome_".length()));

    private static final WireContainer STONE = new WireContainer(0, new int[] {9}, new long[0]);

    /** A per-block index written out by hand: vanilla's container order is y, z, x. */
    private static int block(int x, int y, int z) {
        return y * 256 + z * 16 + x;
    }

    private static int cell(int qx, int qy, int qz) {
        return qy * 16 + qz * 4 + qx;
    }

    /** The block a cell must be read at, written out by hand: 4q+2 on each axis. */
    private static int centreOf(int cell) {
        int qx = cell % 4, qz = (cell / 4) % 4, qy = cell / 16;
        return block(4 * qx + 2, 4 * qy + 2, 4 * qz + 2);
    }

    private static int bitsFor(int paletteSize) {
        return paletteSize <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
    }

    /** An indexed container the way vanilla shapes one: {@code ceillog2(palette)} bits. */
    private static WireContainer indexed(int[] palette, int[] indices) {
        int bits = bitsFor(palette.length);
        return new WireContainer(bits, palette,
                bits == 0 ? new long[0] : WireSectionCursor.pack(indices, bits));
    }

    private static WireSection section(int y, WireContainer biomes) {
        return new WireSection(y, 4096, 0, STONE, biomes, null, null);
    }

    private static byte[] nativeBody(BiomeShape shape, WireContainer... biomes) {
        var sections = new ArrayList<WireSection>();
        for (int i = 0; i < biomes.length; i++) {
            sections.add(section(i, biomes[i]));
        }
        return WireSectionCursor.emit(new WireColumn(List.of(), sections), Layout.NATIVE, shape);
    }

    private static byte[] toV20(byte[] nativeBody, BiomeShape shape) {
        return NativeToV20Translator.translate(nativeBody, BLOCK_NAMES, BIOME_NAMES, shape);
    }

    private static byte[] toNative(byte[] v20, BiomeShape shape) {
        return V20ToNativeTranslator.translate(v20, BLOCK_IDS, BIOME_IDS, 40_000,
                BIOME_REGISTRY, shape);
    }

    /** The biome id of each of the 64 cells of a v20 section. */
    private static int[] v20Cells(byte[] v20, int sectionIndex) {
        var column = WireSectionCursor.parse(v20, Layout.V20);
        var biomes = column.sections().get(sectionIndex).biomes();
        int[] out = new int[64];
        int[] indices = biomes.bits() == 0 ? new int[64]
                : WireSectionCursor.unpack(biomes.data(), biomes.bits(), 64);
        for (int c = 0; c < 64; c++) {
            out[c] = BIOME_IDS.applyAsInt(column.dictionary().get(biomes.palette()[indices[c]]));
        }
        return out;
    }

    /** The biome id of each entry of a native section's container (indexed or direct). */
    private static int[] nativeEntries(byte[] nativeBody, int sectionIndex, BiomeShape shape) {
        var biomes = WireSectionCursor.parse(nativeBody, Layout.NATIVE, shape)
                .sections().get(sectionIndex).biomes();
        int[] out = new int[shape.entries()];
        if (biomes.bits() == 0) {
            java.util.Arrays.fill(out, biomes.palette()[0]);
            return out;
        }
        int[] values = WireSectionCursor.unpack(biomes.data(), biomes.bits(), shape.entries());
        for (int i = 0; i < out.length; i++) {
            out[i] = biomes.isDirect() ? values[i] : biomes.palette()[values[i]];
        }
        return out;
    }

    // ---- the cursor ---------------------------------------------------------------

    @Test
    void theNativeLayoutHoldsAsManyBiomeEntriesAsTheShapeSays() {
        int[] blocks = new int[4096];
        java.util.Arrays.fill(blocks, 1); // all-ones data: a short read runs into set bits
        var perBlock = indexed(new int[] {2, 5}, blocks);
        assertEquals(64, perBlock.data().length, "4096 entries at one bit are 64 longs");
        byte[] body = nativeBody(BLOCKS, perBlock);

        var back = WireSectionCursor.parse(body, Layout.NATIVE, BLOCKS).sections().get(0).biomes();
        assertEquals(1, back.bits());
        assertArrayEquals(new int[] {2, 5}, back.palette());
        assertArrayEquals(perBlock.data(), back.data());
        assertArrayEquals(body, WireSectionCursor.emit(
                WireSectionCursor.parse(body, Layout.NATIVE, BLOCKS), Layout.NATIVE, BLOCKS),
                "parse and emit are the identity on the per-block layout");

        // The other shape does not read these bytes, and does not write this container.
        assertThrows(WireFormatException.class,
                () -> WireSectionCursor.parse(body, Layout.NATIVE, CELLS));
        assertThrows(WireFormatException.class, () -> nativeBody(CELLS, perBlock));
        // And the other way round: 64 entries are not a per-block container.
        var perCell = indexed(new int[] {2, 5}, new int[64]);
        byte[] cellBody = nativeBody(CELLS, perCell);
        assertThrows(WireFormatException.class,
                () -> WireSectionCursor.parse(cellBody, Layout.NATIVE, BLOCKS));
        assertThrows(WireFormatException.class, () -> nativeBody(BLOCKS, perCell));
    }

    @Test
    void theShapeSaysUpToWhichWidthANativeBiomePaletteIsIndexed() {
        // 26.4's biome strategy: linear palettes at 1 to 4 bits, hashmap at 5 to 8,
        // registry ids above. Up to 26.3: linear at 1 to 3, registry ids above.
        var rng = new Random(8);
        for (int bits = 1; bits <= 8; bits++) {
            int n = 1 << bits;
            int[] palette = new int[n];
            int[] blocks = new int[4096];
            for (int i = 0; i < n; i++) {
                palette[i] = 100 + i;
            }
            for (int i = 0; i < 4096; i++) {
                blocks[i] = rng.nextInt(n);
            }
            var container = indexed(palette, blocks);
            assertEquals(bits, container.bits());
            byte[] body = nativeBody(BLOCKS, container);
            var back = WireSectionCursor.parse(body, Layout.NATIVE, BLOCKS).sections().get(0).biomes();
            assertFalse(back.isDirect(), bits + " bits are indexed where biomes are per block");
            assertArrayEquals(palette, back.palette());
            assertArrayEquals(container.data(), back.data());
        }
        // Nine bits and up hold registry ids, with no palette on the wire.
        int[] ids = new int[4096];
        for (int i = 0; i < 4096; i++) {
            ids[i] = rng.nextInt(BIOME_REGISTRY);
        }
        var direct = new WireContainer(9, null, WireSectionCursor.pack(ids, 9));
        byte[] directBody = nativeBody(BLOCKS, direct);
        var back = WireSectionCursor.parse(directBody, Layout.NATIVE, BLOCKS).sections().get(0).biomes();
        assertTrue(back.isDirect());
        assertArrayEquals(direct.data(), back.data());
        assertThrows(WireFormatException.class, () -> nativeBody(BLOCKS,
                        new WireContainer(9, new int[] {1, 2}, WireSectionCursor.pack(ids, 9))),
                "an indexed container at a DIRECT width would not read back");
        // The cell shape keeps its own limit: four bits are DIRECT there.
        assertThrows(WireFormatException.class, () -> nativeBody(CELLS,
                new WireContainer(4, new int[] {1, 2}, WireSectionCursor.pack(new int[64], 4))));
    }

    @Test
    void v20HoldsSixtyFourBiomeEntriesWhateverTheNativeShape() {
        var biomes = indexed(new int[] {1, 2, 3}, new int[64]);
        var column = new WireColumn(List.of("minecraft:block_9", "minecraft:biome_2",
                "minecraft:biome_5", "minecraft:biome_7"),
                List.of(new WireSection(0, 1, 0, new WireContainer(0, new int[] {0}, new long[0]),
                        biomes, null, null)));
        byte[] asCells = WireSectionCursor.emit(column, Layout.V20, CELLS);
        byte[] asBlocks = WireSectionCursor.emit(column, Layout.V20, BLOCKS);
        assertArrayEquals(asCells, asBlocks, "the native shape plays no part in v20");
        assertArrayEquals(asCells, WireSectionCursor.emit(column, Layout.V20));
        assertArrayEquals(asCells, WireSectionCursor.emit(
                WireSectionCursor.parse(asCells, Layout.V20, BLOCKS), Layout.V20, BLOCKS));

        // 4096 biome entries are never v20, on a line of either shape.
        var perBlock = indexed(new int[] {1, 2, 3}, new int[4096]);
        var wide = new WireColumn(column.dictionary(),
                List.of(new WireSection(0, 1, 0, new WireContainer(0, new int[] {0}, new long[0]),
                        perBlock, null, null)));
        assertThrows(WireFormatException.class, () -> WireSectionCursor.emit(wide, Layout.V20, BLOCKS));
        assertThrows(WireFormatException.class, () -> WireSectionCursor.emit(wide, Layout.V20, CELLS));
    }

    @Test
    void theV20BiomeEntryCountIsALiteralNeverTheLinesShape() throws Exception {
        // Scope hygiene, as for the v20 widths (NativeSectionShapeTest): a port that
        // derived the v20 entry count from the line's native shape would fork the wire,
        // and both ends of that line would agree with each other.
        String source = Files.readString(locate(
                "common/src/main/java/dev/vox/lss/common/wire/WireSectionCursor.java"));
        var m = Pattern.compile("V20_BIOME_ENTRIES\\s*=\\s*(\\S+?);").matcher(source);
        assertTrue(m.find(), "V20_BIOME_ENTRIES declaration not found in WireSectionCursor");
        assertEquals("64", m.group(1), "v20 carries 64 biome entries on every line (wire spec)");
        assertEquals(64, WireSectionCursor.V20_BIOME_ENTRIES);
    }

    @Test
    void theOverloadsWithoutAShapeUseTheLinesOwn() {
        var shape = NativeSectionShape.NATIVE_BIOMES;
        var rng = new Random(3);
        int[] entries = new int[shape.entries()];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = rng.nextInt(4);
        }
        byte[] body = nativeBody(shape, indexed(new int[] {3, 1, 4, 5}, entries));
        assertArrayEquals(body, WireSectionCursor.emit(
                WireSectionCursor.parse(body, Layout.NATIVE), Layout.NATIVE));
        byte[] v20 = NativeToV20Translator.translate(body, BLOCK_NAMES, BIOME_NAMES);
        assertArrayEquals(toV20(body, shape), v20);
        assertArrayEquals(toNative(v20, shape), V20ToNativeTranslator.translate(v20,
                BLOCK_IDS, BIOME_IDS, 40_000, BIOME_REGISTRY));
        var dictA = new IdentityDictionary();
        var dictB = new IdentityDictionary();
        var a = NativeToV20Translator.convertIndexed(2, new int[] {3, 1, 4, 5},
                WireSectionCursor.pack(entries, 2), false, dictA, BIOME_NAMES);
        var b = NativeToV20Translator.convertIndexed(2, new int[] {3, 1, 4, 5},
                WireSectionCursor.pack(entries, 2), false, dictB, BIOME_NAMES, shape);
        assertEquals(a.bits(), b.bits());
        assertArrayEquals(a.palette(), b.palette());
        assertArrayEquals(a.data(), b.data());
        assertEquals(dictA.entries(), dictB.entries());
    }

    // ---- native per-block biomes to v20: reduce -------------------------------------

    @Test
    void aCellTakesTheBiomeOfTheBlockAtItsCentre() {
        // Cell (1,2,3) spans blocks x 4-7, y 8-11, z 12-15. Its centre (6,10,14) holds
        // biome 30 and its other 63 blocks hold biome 20; everything else is biome 10.
        int[] blocks = new int[4096];
        for (int y = 8; y < 12; y++) {
            for (int z = 12; z < 16; z++) {
                for (int x = 4; x < 8; x++) {
                    blocks[block(x, y, z)] = 1;
                }
            }
        }
        blocks[block(6, 10, 14)] = 2;
        byte[] v20 = toV20(nativeBody(BLOCKS, indexed(new int[] {10, 20, 30}, blocks)), BLOCKS);
        int[] cells = v20Cells(v20, 0);
        for (int c = 0; c < 64; c++) {
            assertEquals(c == cell(1, 2, 3) ? 30 : 10, cells[c], "cell " + c);
        }
        assertEquals(List.of("minecraft:block_9", "minecraft:biome_10", "minecraft:biome_30"),
                WireSectionCursor.parse(v20, Layout.V20).dictionary(),
                "biome 20 is at no centre, so the column does not name it");

        // The converse: the biome of the cell's corner block (4,8,12) alone is not the
        // cell's biome. A reduction that read 4q instead of 4q+2 would answer 30 here.
        int[] corner = new int[4096];
        for (int y = 8; y < 12; y++) {
            for (int z = 12; z < 16; z++) {
                for (int x = 4; x < 8; x++) {
                    corner[block(x, y, z)] = 1;
                }
            }
        }
        corner[block(4, 8, 12)] = 2;
        int[] cornerCells = v20Cells(
                toV20(nativeBody(BLOCKS, indexed(new int[] {10, 20, 30}, corner)), BLOCKS), 0);
        assertEquals(20, cornerCells[cell(1, 2, 3)]);
    }

    @Test
    void perBlockBiomesReduceToTheirCentresAtEveryWidth() {
        // Indexed at every width of the per-block shape (1 to 8 bits) and held directly
        // (9 bits): each of the 64 v20 cells is the biome at 4q+2, and never a default.
        var rng = new Random(0x2604);
        for (int bits = 1; bits <= 9; bits++) {
            int n = bits == 9 ? BIOME_REGISTRY : 1 << bits;
            int[] palette = new int[n];
            for (int i = 0; i < n; i++) {
                palette[i] = bits == 9 ? i : 399 - i;
            }
            int[] blocks = new int[4096];
            for (int i = 0; i < 4096; i++) {
                blocks[i] = rng.nextInt(n);
            }
            var container = bits == 9
                    ? new WireContainer(9, null, WireSectionCursor.pack(blocks, 9))
                    : indexed(palette, blocks);
            byte[] v20 = toV20(nativeBody(BLOCKS, container), BLOCKS);
            int[] cells = v20Cells(v20, 0);
            var seen = new LinkedHashSet<Integer>();
            for (int c = 0; c < 64; c++) {
                assertEquals(palette[blocks[centreOf(c)]], cells[c], bits + " bits, cell " + c);
                seen.add(cells[c]);
            }
            assertTrue(seen.size() > 1, "the fixture has more than one biome at its centres");
        }
    }

    @Test
    void aReducedPaletteHoldsOnlyWhatTheCellsUseAndFitsV20() {
        // 200 biomes in one section (8 bits natively, two more than v20 allows), every
        // one of them present. Only what stands at the 64 centres reaches v20: in
        // first-seen order, at ceillog2 bits.
        int[] palette = new int[200];
        for (int i = 0; i < 200; i++) {
            palette[i] = i;
        }
        int[] blocks = new int[4096];
        for (int i = 0; i < 4096; i++) {
            blocks[i] = 40 + i % 160; // biomes 40..199 everywhere a cell is not read
        }
        for (int c = 0; c < 64; c++) {
            blocks[centreOf(c)] = (c * 7) % 40; // forty biomes at the centres
        }
        byte[] v20 = toV20(nativeBody(BLOCKS, indexed(palette, blocks)), BLOCKS);
        var column = WireSectionCursor.parse(v20, Layout.V20);
        var biomes = column.sections().get(0).biomes();
        assertEquals(40, biomes.palette().length, "forty biomes are used; 160 are dropped");
        assertEquals(6, biomes.bits(), "ceillog2(40), inside v20's six");
        assertEquals(41, column.dictionary().size(), "the block and the forty biomes");
        var expectedOrder = new LinkedHashSet<Integer>();
        for (int c = 0; c < 64; c++) {
            expectedOrder.add((c * 7) % 40);
        }
        int at = 0;
        for (int id : expectedOrder) {
            assertEquals("minecraft:biome_" + id,
                    column.dictionary().get(biomes.palette()[at++]), "first-seen palette order");
        }

        // The widest case: 64 different biomes at the 64 centres still fit (six bits).
        for (int c = 0; c < 64; c++) {
            blocks[centreOf(c)] = c;
        }
        var widest = WireSectionCursor.parse(
                toV20(nativeBody(BLOCKS, indexed(palette, blocks)), BLOCKS), Layout.V20)
                .sections().get(0).biomes();
        assertEquals(6, widest.bits());
        assertEquals(64, widest.palette().length);

        // One biome at every centre is a single value with no data, whatever the rest holds.
        for (int c = 0; c < 64; c++) {
            blocks[centreOf(c)] = 17;
        }
        var uniform = WireSectionCursor.parse(
                toV20(nativeBody(BLOCKS, indexed(palette, blocks)), BLOCKS), Layout.V20)
                .sections().get(0).biomes();
        assertEquals(0, uniform.bits());
        assertEquals(0, uniform.data().length);
        assertEquals(1, uniform.palette().length);
    }

    @Test
    void theDirectRouteAndTheTranslateRouteGiveTheSameBytesForPerBlockBiomes() {
        // What the serializers' two routes do on a line with per-block biomes: the
        // translate route emits native bytes and translates the column; the direct
        // route hands each container's descriptor to convertIndexed. One uniform
        // section, one at a single bit, one whose palette has a duplicate and an unused
        // entry, one at the eight-bit limit.
        var rng = new Random(77);
        int[] oneBit = new int[4096];
        int[] threeBit = new int[4096];
        int[] eightBit = new int[4096];
        for (int i = 0; i < 4096; i++) {
            oneBit[i] = rng.nextInt(2);
            threeBit[i] = rng.nextInt(5);
            eightBit[i] = rng.nextInt(256);
        }
        int[] pal256 = new int[256];
        for (int i = 0; i < 256; i++) {
            pal256[i] = i;
        }
        var containers = List.of(
                new WireContainer(0, new int[] {7}, new long[0]),
                indexed(new int[] {7, 3}, oneBit),
                new WireContainer(3, new int[] {12, 3, 12, 40, 41, 99},
                        WireSectionCursor.pack(threeBit, 3)),
                indexed(pal256, eightBit));

        byte[] viaTranslate = toV20(nativeBody(BLOCKS, containers.toArray(new WireContainer[0])), BLOCKS);

        var dict = new IdentityDictionary();
        var sections = new ArrayList<WireSection>();
        for (int i = 0; i < containers.size(); i++) {
            var c = containers.get(i);
            sections.add(new WireSection(i, 4096, 0,
                    NativeToV20Translator.convertIndexed(STONE.bits(), STONE.palette(), STONE.data(),
                            true, dict, BLOCK_NAMES, BLOCKS),
                    NativeToV20Translator.convertIndexed(c.bits(), c.palette(), c.data(),
                            false, dict, BIOME_NAMES, BLOCKS),
                    null, null));
        }
        byte[] direct = WireSectionCursor.emit(new WireColumn(dict.entries(), sections), Layout.V20);
        assertArrayEquals(viaTranslate, direct);
        int[] cells = v20Cells(direct, 2);
        for (int c = 0; c < 64; c++) {
            assertEquals(new int[] {12, 3, 12, 40, 41, 99}[threeBit[centreOf(c)]], cells[c]);
        }
    }

    @Test
    void aSampledIndexBeyondThePaletteIsTheDefaultBiomeOnBothRoutesAndCountedOnce() {
        // A per-block container whose palette has three entries at two bits: the value 3
        // points at nothing. The game's own unpack keeps such an array as it is, so a
        // region file and a loaded chunk can both hold it. Where a cell is read at such a
        // block the cell is the default biome, the other cells are untouched, and the
        // section is counted once; where no cell is read it changes nothing.
        int[] palette = {12, 40, 41};
        int defaultBiome = 1;
        var rng = new Random(5);
        int[] clean = new int[4096];
        for (int i = 0; i < 4096; i++) {
            clean[i] = rng.nextInt(3);
        }
        int[] rotten = clean.clone();
        rotten[centreOf(cell(1, 2, 3))] = 3;
        rotten[centreOf(cell(0, 0, 0))] = 3;
        rotten[block(0, 0, 0)] = 3;
        int[] unsampled = clean.clone();
        unsampled[block(0, 0, 0)] = 3;
        unsampled[block(5, 9, 12)] = 3;

        java.util.function.BiFunction<int[], FaultCounters, byte[]> viaTranslate = (blocks, faults) ->
                NativeToV20Translator.translate(
                        nativeBody(BLOCKS, new WireContainer(2, palette, WireSectionCursor.pack(blocks, 2))),
                        BLOCK_NAMES, BIOME_NAMES, BLOCKS, defaultBiome, faults);
        java.util.function.BiFunction<int[], FaultCounters, byte[]> direct = (blocks, faults) -> {
            var dict = new IdentityDictionary();
            var section = new WireSection(0, 4096, 0,
                    NativeToV20Translator.convertIndexed(STONE.bits(), STONE.palette(), STONE.data(),
                            true, dict, BLOCK_NAMES, BLOCKS),
                    NativeToV20Translator.convertIndexedBiomes(2, palette, WireSectionCursor.pack(blocks, 2),
                            dict, BIOME_NAMES, BLOCKS, 0, defaultBiome, faults),
                    null, null);
            return WireSectionCursor.emit(new WireColumn(dict.entries(), List.of(section)), Layout.V20);
        };

        byte[] expectedClean = null;
        byte[] expectedRotten = null;
        for (var route : List.of(viaTranslate, direct)) {
            var faults = new FaultCounters(() -> 0L, line -> { });
            byte[] served = route.apply(rotten, faults);
            int[] cells = v20Cells(served, 0);
            for (int c = 0; c < 64; c++) {
                boolean beyond = c == cell(1, 2, 3) || c == cell(0, 0, 0);
                assertEquals(beyond ? defaultBiome : palette[clean[centreOf(c)]], cells[c], "cell " + c);
            }
            assertEquals(1, faults.count(FaultCounters.Site.BIOME_SHAPE), "one section, counted once");

            byte[] cleanBytes = route.apply(clean, faults);
            assertArrayEquals(cleanBytes, route.apply(unsampled, faults), "an index no cell reads changes nothing");
            assertEquals(1, faults.count(FaultCounters.Site.BIOME_SHAPE), "and counts nothing");

            if (expectedClean == null) {
                expectedClean = cleanBytes;
                expectedRotten = served;
            }
            assertArrayEquals(expectedClean, cleanBytes, "the two routes, clean");
            assertArrayEquals(expectedRotten, served, "the two routes, with the index beyond the palette");
        }

        // A caller that names no default (tools, tests that own their input) keeps the refusal.
        byte[] rottenNative = nativeBody(BLOCKS, new WireContainer(2, palette, WireSectionCursor.pack(rotten, 2)));
        assertThrows(WireFormatException.class, () -> toV20(rottenNative, BLOCKS));
        assertThrows(WireFormatException.class, () -> NativeToV20Translator.convertIndexed(2, palette,
                WireSectionCursor.pack(rotten, 2), false, new IdentityDictionary(), BIOME_NAMES, BLOCKS));

        // A line with cells never samples: the same call with the cell shape hands its
        // 64 entries on as they are, default or not.
        int[] cellIndices = new int[64];
        for (int c = 0; c < 64; c++) {
            cellIndices[c] = c % 3;
        }
        byte[] cellNative = nativeBody(CELLS, indexed(palette, cellIndices));
        var none = new FaultCounters(() -> 0L, line -> { });
        assertArrayEquals(toV20(cellNative, CELLS), NativeToV20Translator.translate(cellNative,
                BLOCK_NAMES, BIOME_NAMES, CELLS, defaultBiome, none));
        assertEquals(0, none.count(FaultCounters.Site.BIOME_SHAPE));
    }

    @Test
    void sixtyFourCellsGoToV20WithoutTheirBlocksAndGiveTheSameBytesUnderSeededFuzz() {
        // A line with a biome per block reads a 64-entry tag (an upgraded world) as its
        // cells. The direct route used to expand them to 4096 blocks, pack those, and
        // sample 64 back; it now palettizes the cells as they are. Same bytes, for every
        // palette size a tag can have, with duplicates and unused entries in the palette.
        var rng = new Random(20261218);
        for (int round = 0; round < 400; round++) {
            int n = 2 + rng.nextInt(round % 7 == 0 ? 63 : 7);
            int[] values = new int[n];
            for (int i = 0; i < n; i++) {
                values[i] = rng.nextInt(round % 5 == 0 ? 4 : BIOME_REGISTRY);
            }
            int[] tagCells = new int[64];
            int used = 1 + rng.nextInt(n);
            for (int c = 0; c < 64; c++) {
                tagCells[c] = rng.nextInt(used);
            }
            long[] tagData = WireSectionCursor.pack(tagCells, bitsFor(n));
            var faults = new FaultCounters(() -> 0L, line -> { });

            var cells = SectionBiomes.otherFormCells(values, tagData, 0, BLOCKS, faults);
            var reshaped = SectionBiomes.otherForm(values, tagData, 0, BLOCKS, faults);
            assertEquals(reshaped.bits(), cells.bits(), "round " + round);
            assertArrayEquals(reshaped.order(), cells.order(), "round " + round);
            assertArrayEquals(reshaped.data(), cells.nativeData(BLOCKS), "the native container, when one is written");
            assertEquals(reshaped.data().length, SectionBiomes.nativeDataLongs(cells.bits(), BLOCKS), "and its size");
            assertEquals(SectionBiomes.otherForm(values, tagData, 0, CELLS, faults) == null,
                    SectionBiomes.otherFormCells(values, tagData, 0, CELLS, faults) == null,
                    "on a line with cells the tag is native: both leave it to the line's codec");

            var viaBlocks = new IdentityDictionary();
            var expected = reshaped.bits() == 0
                    ? NativeToV20Translator.convertIndexed(0, reshaped.pick(values), reshaped.data(),
                            false, viaBlocks, BIOME_NAMES, BLOCKS)
                    : NativeToV20Translator.convertIndexedBiomes(reshaped.bits(), reshaped.pick(values),
                            reshaped.data(), viaBlocks, BIOME_NAMES, BLOCKS, 0, 1, faults);
            var viaCells = new IdentityDictionary();
            var actual = NativeToV20Translator.convertBiomeCells(cells.pick(values), cells.cells(),
                    viaCells, BIOME_NAMES);
            assertEquals(expected.bits(), actual.bits(), "round " + round);
            assertArrayEquals(expected.palette(), actual.palette(), "round " + round);
            assertArrayEquals(expected.data(), actual.data(), "round " + round);
            assertEquals(viaBlocks.entries(), viaCells.entries(), "the dictionary, in the same order");
            assertEquals(0, faults.count(FaultCounters.Site.BIOME_SHAPE));
        }
        // The size without the array, at every width and in both shapes.
        for (int bits = 0; bits <= 6; bits++) {
            for (var shape : List.of(CELLS, BLOCKS)) {
                assertEquals(SectionBiomes.nativeData(new int[64], bits, shape).length,
                        SectionBiomes.nativeDataLongs(bits, shape), bits + " bits, " + shape);
            }
        }
    }

    @Test
    void theDirectRouteTakesItsWidthLimitFromTheShape() {
        var dict = new IdentityDictionary();
        // Eight bits are an indexed palette where biomes are per block; nine are not.
        NativeToV20Translator.convertIndexed(8, new int[256], new long[512], false, dict,
                BIOME_NAMES, BLOCKS);
        assertThrows(IllegalArgumentException.class, () -> NativeToV20Translator.convertIndexed(
                9, new int[512], new long[586], false, dict, BIOME_NAMES, BLOCKS));
        // Where they are per cell, three bits are the limit, as before.
        NativeToV20Translator.convertIndexed(3, new int[8], new long[4], false, dict,
                BIOME_NAMES, CELLS);
        assertThrows(IllegalArgumentException.class, () -> NativeToV20Translator.convertIndexed(
                4, new int[16], new long[4], false, dict, BIOME_NAMES, CELLS));
        // A descriptor of the wrong size for its shape is refused, not misread.
        assertThrows(WireFormatException.class, () -> NativeToV20Translator.convertIndexed(
                2, new int[] {1, 2, 3}, new long[2], false, dict, BIOME_NAMES, BLOCKS),
                "two longs are 64 entries at two bits, not 4096");
    }

    @Test
    void aLineWithCellsKeepsItsIndexedBiomesVerbatim() {
        // The rule this line has always had, stated for the shape: 64 native entries go
        // to v20 with their palette (unused and duplicate entries included) and their
        // longs untouched. Only per-block containers are reduced and palettized anew.
        int[] cells = new int[64];
        for (int c = 0; c < 64; c++) {
            cells[c] = 1 + c % 2;
        }
        var container = new WireContainer(3, new int[] {50, 60, 70, 60, 80},
                WireSectionCursor.pack(cells, 3));
        var biomes = WireSectionCursor.parse(toV20(nativeBody(CELLS, container), CELLS), Layout.V20)
                .sections().get(0).biomes();
        assertEquals(3, biomes.bits());
        assertEquals(5, biomes.palette().length);
        assertArrayEquals(container.data(), biomes.data());
    }

    // ---- v20 to native per-block biomes: expand ---------------------------------------

    @Test
    void everyBlockTakesTheBiomeOfItsCell() {
        var rng = new Random(0xE);
        for (int n : new int[] {2, 3, 8, 9, 40, 64}) {
            int[] palette = new int[n];
            var names = new ArrayList<String>();
            names.add("minecraft:block_9");
            for (int i = 0; i < n; i++) {
                palette[i] = 1 + i;
                names.add("minecraft:biome_" + (300 - i));
            }
            int[] cells = new int[64];
            for (int c = 0; c < 64; c++) {
                cells[c] = c < n ? c : rng.nextInt(n);
            }
            byte[] v20 = WireSectionCursor.emit(new WireColumn(names, List.of(new WireSection(0, 1, 0,
                    new WireContainer(0, new int[] {0}, new long[0]),
                    indexed(palette, cells), null, null))), Layout.V20);

            byte[] nativeBody = toNative(v20, BLOCKS);
            var biomes = WireSectionCursor.parse(nativeBody, Layout.NATIVE, BLOCKS)
                    .sections().get(0).biomes();
            assertFalse(biomes.isDirect(), n + " biomes are an indexed per-block palette");
            assertEquals(bitsFor(n), biomes.bits());
            int[] entries = nativeEntries(nativeBody, 0, BLOCKS);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        assertEquals(300 - cells[cell(x / 4, y / 4, z / 4)], entries[block(x, y, z)],
                                n + " biomes, block (" + x + "," + y + "," + z + ")");
                    }
                }
            }
            assertThrows(WireFormatException.class,
                    () -> WireSectionCursor.parse(nativeBody, Layout.NATIVE, CELLS),
                    "the expanded column is not the cell layout");
        }
    }

    @Test
    void expansionKeepsASingleValueAndCollapsesIdentitiesThatResolveToOneId() {
        // One value stays one value (no data in either shape).
        byte[] uniform = WireSectionCursor.emit(new WireColumn(
                List.of("minecraft:block_9", "minecraft:biome_4"),
                List.of(new WireSection(0, 1, 0, new WireContainer(0, new int[] {0}, new long[0]),
                        new WireContainer(0, new int[] {1}, new long[0]), null, null))), Layout.V20);
        var single = WireSectionCursor.parse(toNative(uniform, BLOCKS), Layout.NATIVE, BLOCKS)
                .sections().get(0).biomes();
        assertEquals(0, single.bits());
        assertArrayEquals(new int[] {4}, single.palette());

        // Two identities that the receiving side resolves to one id (its fallback for a
        // biome it does not have): the palette collapses, and a section that is then
        // one biome is a single value. The packed indices are remapped, not reused.
        int[] cells = new int[64];
        for (int c = 0; c < 64; c++) {
            cells[c] = c % 2;
        }
        byte[] twoNames = WireSectionCursor.emit(new WireColumn(
                List.of("minecraft:block_9", "minecraft:biome_4", "minecraft:biome_5"),
                List.of(new WireSection(0, 1, 0, new WireContainer(0, new int[] {0}, new long[0]),
                        indexed(new int[] {1, 2}, cells), null, null))), Layout.V20);
        var collapsed = WireSectionCursor.parse(V20ToNativeTranslator.translate(twoNames,
                        BLOCK_IDS, name -> 77, 40_000, BIOME_REGISTRY, BLOCKS), Layout.NATIVE, BLOCKS)
                .sections().get(0).biomes();
        assertEquals(0, collapsed.bits());
        assertArrayEquals(new int[] {77}, collapsed.palette());
    }

    // ---- both directions ----------------------------------------------------------------

    @Test
    void reduceOfExpandIsTheSameV20BytesUnderSeededFuzz() {
        // A v20 column as the emitters write one (first-seen palettes, ceillog2 bits)
        // survives the trip through the per-block native layout byte for byte: what a
        // per-block line receives, stores natively and serves again is what it got.
        var rng = new Random(0x64_4096L);
        for (int round = 0; round < 60; round++) {
            int sectionCount = 1 + rng.nextInt(3);
            var dict = new IdentityDictionary();
            var sections = new ArrayList<WireSection>();
            for (int s = 0; s < sectionCount; s++) {
                int n = 1 + rng.nextInt(64);
                var ids = new LinkedHashSet<Integer>();
                while (ids.size() < n) {
                    ids.add(rng.nextInt(BIOME_REGISTRY));
                }
                int[] idList = ids.stream().mapToInt(Integer::intValue).toArray();
                int[] cells = new int[64];
                for (int c = 0; c < 64; c++) {
                    cells[c] = c < n ? c : rng.nextInt(n); // first-seen, every entry used
                }
                int[] palette = new int[n];
                int blockIndex = dict.indexOf("minecraft:block_9");
                for (int i = 0; i < n; i++) {
                    palette[i] = dict.indexOf("minecraft:biome_" + idList[i]);
                }
                sections.add(new WireSection(s, 1, 0,
                        new WireContainer(0, new int[] {blockIndex}, new long[0]),
                        indexed(palette, cells), null, null));
            }
            byte[] v20 = WireSectionCursor.emit(new WireColumn(dict.entries(), sections), Layout.V20);
            byte[] perBlock = toNative(v20, BLOCKS);
            assertArrayEquals(v20, toV20(perBlock, BLOCKS), "round " + round);
        }
    }

    @Test
    void expandOfReduceAgreesWithTheOriginalAtEveryCentre() {
        // Real per-block data does not survive v20 (one biome a cell is all it carries;
        // the recorded decision of the 26.4 plan). What does survive is the biome at
        // each cell's centre, and after the trip the whole cell has it.
        var rng = new Random(0x4096_64L);
        for (int round = 0; round < 20; round++) {
            int n = 2 + rng.nextInt(255);
            int[] palette = new int[n];
            for (int i = 0; i < n; i++) {
                palette[i] = i;
            }
            int[] blocks = new int[4096];
            for (int i = 0; i < 4096; i++) {
                blocks[i] = rng.nextInt(n);
            }
            byte[] original = nativeBody(BLOCKS, indexed(palette, blocks));
            byte[] back = toNative(toV20(original, BLOCKS), BLOCKS);
            int[] entries = nativeEntries(back, 0, BLOCKS);
            for (int b = 0; b < 4096; b++) {
                int c = cell((b % 16) / 4, (b / 256) / 4, ((b / 16) % 16) / 4);
                assertEquals(blocks[centreOf(c)], entries[b], "round " + round + " block " + b);
            }
        }
    }

    @Test
    void aPerBlockLineServesTheBytesACellLineServesForTheSameCells() {
        // The same 64 biomes, held natively as cells on one line and as 4096 blocks
        // (every block its cell's biome) on the other, are the same v20 bytes: a client
        // cannot tell which line served it. (Palettes as vanilla writes them: first
        // seen, nothing unused.)
        var rng = new Random(0xC0FFEE);
        for (int round = 0; round < 40; round++) {
            int n = 1 + rng.nextInt(64);
            var ids = new LinkedHashSet<Integer>();
            while (ids.size() < n) {
                ids.add(rng.nextInt(BIOME_REGISTRY));
            }
            int[] palette = ids.stream().mapToInt(Integer::intValue).toArray();
            int[] cells = new int[64];
            for (int c = 0; c < 64; c++) {
                cells[c] = c < n ? c : rng.nextInt(n);
            }
            int[] blocks = new int[4096];
            for (int b = 0; b < 4096; b++) {
                blocks[b] = cells[cell((b % 16) / 4, (b / 256) / 4, ((b / 16) % 16) / 4)];
            }
            // More than eight biomes are held directly where cells are native.
            WireContainer cellContainer;
            if (n <= 8) {
                cellContainer = indexed(palette, cells);
            } else {
                int[] direct = new int[64];
                for (int c = 0; c < 64; c++) {
                    direct[c] = palette[cells[c]];
                }
                cellContainer = new WireContainer(9, null, WireSectionCursor.pack(direct, 9));
            }
            byte[] fromCells = toV20(nativeBody(CELLS, cellContainer), CELLS);
            byte[] fromBlocks = toV20(nativeBody(BLOCKS, indexed(palette, blocks)), BLOCKS);
            assertArrayEquals(fromCells, fromBlocks, "round " + round + ", " + n + " biomes");
        }
    }

    private static Path locate(String repoRelative) {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            Path candidate = dir.resolve(repoRelative);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("cannot locate " + repoRelative);
    }
}
