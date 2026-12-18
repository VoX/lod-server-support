package dev.vox.lss.networking.server;

import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.common.wire.BiomeShape;
import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.common.wire.NativeToV20Translator;
import dev.vox.lss.common.wire.SectionBiomes;
import dev.vox.lss.common.wire.WireSectionCursor;
import net.minecraft.util.SimpleBitStorage;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The packed layout of a biome container, checked against the game and not against
 * LSS's own reader: every per-block fixture of the 26.4 seams is packed by {@code
 * WireSectionCursor.pack} and read back by {@code SectionBiomes}, so a layout both of
 * them had wrong in the same way would pass every one of those suites. Here the game's
 * {@code SimpleBitStorage} packs the values, and LSS's packer must give the same longs
 * and LSS's readers the same values out of the game's longs.
 *
 * <p>4096 entries are what this line never stores natively (its sections hold 64
 * biomes), which is why the per-block reader has no other check against vanilla here.
 * {@code SimpleBitStorage} itself is the same class for any entry count.
 */
class PackedBiomeLayoutVanillaTest {

    /** A per-block index written out by hand: vanilla's container order is y, z, x. */
    private static int block(int x, int y, int z) {
        return y * 256 + z * 16 + x;
    }

    /** The block a cell is read at, written out by hand: 4q+2 on each axis. */
    private static int centreOf(int cell) {
        return block(4 * (cell % 4) + 2, 4 * (cell / 16) + 2, 4 * ((cell / 4) % 4) + 2);
    }

    /** A registry of its own: nothing here may reach the diagnostics line. */
    private static FaultCounters quiet() {
        return new FaultCounters(() -> 0L, line -> { });
    }

    private static int[] seeded(int entries, int bits, long seed) {
        var rng = new Random(seed);
        int[] values = new int[entries];
        for (int i = 0; i < entries; i++) {
            // Every value of the width, the largest included; the first ones in order,
            // so that a palette of 2^bits entries is used whole where it fits.
            values[i] = i < (1 << bits) ? i : rng.nextInt(1 << bits);
        }
        return values;
    }

    @Test
    void fourThousandNinetySixEntriesPackAsTheGamesBitStoragePacksThem() {
        // Widths 1 to 8 are the indexed palettes of the per-block shape; 9 to 12 are
        // the widths a saved per-block tag has with more than 256 names.
        for (int bits = 1; bits <= 12; bits++) {
            int[] values = seeded(4096, bits, 0x4096 + bits);
            var storage = new SimpleBitStorage(bits, 4096, values);
            long[] raw = storage.getRaw();

            assertArrayEquals(raw, WireSectionCursor.pack(values, bits),
                    bits + " bits: LSS packs the game's longs");
            int[] unpacked = WireSectionCursor.unpack(raw, bits, 4096);
            for (int i = 0; i < 4096; i++) {
                assertEquals(storage.get(i), unpacked[i], bits + " bits, entry " + i);
            }

            // The reader the 4096-to-64 reduction uses, through its two public callers,
            // on the game's own longs: what a cell gets is what the game holds at the
            // cell's sample block.
            int n = 1 << bits;
            int[] paletteValues = new int[n];
            for (int i = 0; i < n; i++) {
                paletteValues[i] = 1000 + i;
            }
            var reshaped = SectionBiomes.otherForm(paletteValues, raw, 0, BiomeShape.PER_CELL, quiet());
            assertNotNull(reshaped, bits + " bits: the game's longs are the per-block form");
            int[] kept = reshaped.pick(paletteValues);
            int[] slots = reshaped.bits() == 0 ? new int[64]
                    : WireSectionCursor.unpack(reshaped.data(), reshaped.bits(), 64);
            for (int c = 0; c < 64; c++) {
                assertEquals(1000 + storage.get(centreOf(c)), kept[slots[c]],
                        bits + " bits, raw tag, cell " + c);
            }
            if (bits <= BiomeShape.PER_BLOCK.maxIndexedBits()) {
                var dict = new IdentityDictionary();
                int[] paletteIds = new int[n];
                for (int i = 0; i < n; i++) {
                    paletteIds[i] = i;
                }
                var container = NativeToV20Translator.convertIndexed(bits, paletteIds, raw, false,
                        dict, id -> "minecraft:biome_" + id, BiomeShape.PER_BLOCK);
                int[] indices = container.bits() == 0 ? new int[64]
                        : WireSectionCursor.unpack(container.data(), container.bits(), 64);
                for (int c = 0; c < 64; c++) {
                    assertEquals("minecraft:biome_" + storage.get(centreOf(c)),
                            dict.entries().get(container.palette()[indices[c]]),
                            bits + " bits, native container, cell " + c);
                }
            }
        }
    }

    @Test
    void sixtyFourEntriesPackAsTheGamesBitStoragePacksThem() {
        // Widths 1 to 6: a palette of up to 64 biomes for 64 cells, v20's whole range.
        for (int bits = 1; bits <= 6; bits++) {
            int[] values = seeded(64, bits, 0x64 + bits);
            var storage = new SimpleBitStorage(bits, 64, values);
            long[] raw = storage.getRaw();

            assertArrayEquals(raw, WireSectionCursor.pack(values, bits),
                    bits + " bits: LSS packs the game's longs");
            int[] unpacked = WireSectionCursor.unpack(raw, bits, 64);
            for (int i = 0; i < 64; i++) {
                assertEquals(storage.get(i), unpacked[i], bits + " bits, entry " + i);
            }

            // The reader of a saved 64-entry tag on a line with per-block biomes, on the
            // game's own longs: every block gets what the game holds for its cell.
            int n = 1 << bits;
            int[] paletteValues = new int[n];
            for (int i = 0; i < n; i++) {
                paletteValues[i] = 1000 + i;
            }
            var reshaped = SectionBiomes.otherForm(paletteValues, raw, 0, BiomeShape.PER_BLOCK, quiet());
            assertNotNull(reshaped, bits + " bits: the game's longs are the cell form");
            int[] kept = reshaped.pick(paletteValues);
            int[] slots = WireSectionCursor.unpack(reshaped.data(), reshaped.bits(), 4096);
            // The game's own packer must agree with what LSS expanded, too.
            assertArrayEquals(new SimpleBitStorage(reshaped.bits(), 4096, slots).getRaw(), reshaped.data());
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int cell = (y / 4) * 16 + (z / 4) * 4 + x / 4;
                        assertEquals(1000 + storage.get(cell), kept[slots[block(x, y, z)]],
                                bits + " bits, block (" + x + "," + y + "," + z + ")");
                    }
                }
            }
        }
    }
}
