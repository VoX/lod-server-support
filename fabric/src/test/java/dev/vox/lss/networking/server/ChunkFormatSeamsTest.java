package dev.vox.lss.networking.server;

import com.mojang.serialization.Lifecycle;
import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.common.wire.WireSectionCursor;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two things Minecraft 26.4 changed in a saved chunk that compile cleanly and break
 * silently (the 26.4 line plan §1.2, §3.1): the root status key ({@code Status} became
 * {@code status}), and a section's {@code biomes} (64 entries, one per 4x4x4 cell,
 * became 4096, one per block). LSS reads region files without the DataFixer, so after
 * an upgrade a world holds chunks of both kinds, and a serializer that knows one of
 * them generates terrain that is there, or paints it plains.
 *
 * <p>Every fixture is raw NBT built by hand, never a container of this line encoded by
 * this line's codec, and every expectation is read off the v20 bytes with the cursor.
 * So the suite says the same thing on a line whose native section holds 64 biomes and
 * on one whose section holds 4096: one of the two forms is the line's own, the other
 * is not, and both must be served.
 */
class ChunkFormatSeamsTest {

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RegistryAccess REGISTRY_ACCESS;
    private static PalettedContainerFactory FACTORY;
    /** Every vanilla biome, by name; the registry holds them in this order. */
    private static List<String> BIOMES;
    private static final String PLAINS = "minecraft:plains";

    @BeforeAll
    static void setup() {
        var source = VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
        var holders = new ArrayList<>(source.listElements().toList());
        holders.sort((a, b) -> a.key().identifier().toString().compareTo(b.key().identifier().toString()));
        MappedRegistry<Biome> biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        var names = new ArrayList<String>();
        for (var holder : holders) {
            biomes.register(holder.key(), holder.value(), RegistrationInfo.BUILT_IN);
            names.add(holder.key().identifier().toString());
        }
        biomes.freeze();
        REGISTRY_ACCESS = new RegistryAccess.ImmutableRegistryAccess(List.of(biomes));
        FACTORY = PalettedContainerFactory.create(REGISTRY_ACCESS);
        names.remove(PLAINS); // the default: a fixture that holds it could not tell a fallback
        BIOMES = List.copyOf(names);
        assertTrue(BIOMES.size() >= 65, "premise: more biomes than v20's 64 cells, got " + BIOMES.size());
    }

    // ---- fixtures: raw NBT, by hand ------------------------------------------------

    private static CompoundTag chunk(String statusKey, String status, CompoundTag... sections) {
        var c = new CompoundTag();
        if (statusKey != null) c.putString(statusKey, status);
        var list = new ListTag();
        for (var s : sections) list.add(s);
        c.put("sections", list);
        return c;
    }

    private static CompoundTag fullChunk(CompoundTag... sections) {
        return chunk("Status", "minecraft:full", sections);
    }

    /** A section of stone (with one diamond ore when {@code ore}), and the given biomes. */
    private static CompoundTag section(int y, boolean ore, CompoundTag biomes) {
        var states = FACTORY.createForBlockStates();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                states.set(x, 0, z, Blocks.STONE.defaultBlockState());
            }
        }
        if (ore) states.set(3, 0, 3, Blocks.DIAMOND_ORE.defaultBlockState());
        var s = new CompoundTag();
        s.putInt("Y", y);
        s.put("block_states", FACTORY.blockStatesContainerCodec()
                .encodeStart(NbtOps.INSTANCE, states).getOrThrow());
        if (biomes != null) s.put("biomes", biomes);
        return s;
    }

    private static CompoundTag section(int y, CompoundTag biomes) {
        return section(y, false, biomes);
    }

    /** A raw {@code biomes} tag as vanilla saves one: names, and one palette index per
     *  entry packed at {@code ceillog2(names)} bits. 64 indices are the form up to
     *  26.3, 4096 the form from 26.4. */
    private static CompoundTag biomes(List<String> names, int[] indices) {
        var tag = paletteOnly(names);
        tag.putLongArray("data", WireSectionCursor.pack(indices,
                32 - Integer.numberOfLeadingZeros(names.size() - 1)));
        return tag;
    }

    private static CompoundTag paletteOnly(List<String> names) {
        var tag = new CompoundTag();
        var palette = new ListTag();
        for (String name : names) palette.add(StringTag.valueOf(name));
        tag.put("palette", palette);
        return tag;
    }

    /** The per-block index of the block a cell is read at, written out by hand: 4q+2 on
     *  each axis; containers are ordered y, z, x. */
    private static int centreOf(int cell) {
        int qx = cell % 4, qz = (cell / 4) % 4, qy = cell / 16;
        return (4 * qy + 2) * 256 + (4 * qz + 2) * 16 + (4 * qx + 2);
    }

    /**
     * The per-block form of 64 cells, with decoys: the block at each cell's centre
     * holds the cell's biome, and every other block holds one of {@code decoys} (names
     * no cell has). The palette lists the decoys first, then the cells' names in
     * reverse, so nothing about its order or size survives by accident.
     */
    private static CompoundTag perBlock(List<String> cellNames, int[] cells, List<String> decoys, long seed) {
        var palette = new ArrayList<>(decoys);
        for (int i = cellNames.size() - 1; i >= 0; i--) palette.add(cellNames.get(i));
        var rng = new Random(seed);
        int[] blocks = new int[4096];
        for (int b = 0; b < 4096; b++) blocks[b] = rng.nextInt(decoys.size());
        for (int c = 0; c < 64; c++) {
            blocks[centreOf(c)] = palette.indexOf(cellNames.get(cells[c]));
        }
        return biomes(palette, blocks);
    }

    /** 64 cells over {@code n} names the way a fresh save orders them: first use first,
     *  every name used. */
    private static int[] cellsOver(int n, long seed) {
        var rng = new Random(seed);
        int[] cells = new int[64];
        for (int c = 0; c < 64; c++) cells[c] = c < n ? c : rng.nextInt(n);
        return cells;
    }

    // ---- serve and read back ------------------------------------------------------

    private static byte[] serve(CompoundTag chunk, boolean transcode) {
        return serve(chunk, null, transcode);
    }

    private static byte[] serve(CompoundTag chunk, XrayMaskManager.MaskEntry mask, boolean transcode) {
        return NbtSectionSerializer.serializeChunkNbt(chunk, REGISTRY_ACCESS, mask,
                Integer.MIN_VALUE, Integer.MAX_VALUE, transcode);
    }

    /** The biome name of each of the 64 cells of a served section. */
    private static String[] cells(byte[] v20, int sectionIndex) {
        var column = WireSectionCursor.parse(v20, WireSectionCursor.Layout.V20);
        var container = column.sections().get(sectionIndex).biomes();
        int[] indices = container.bits() == 0 ? new int[64]
                : WireSectionCursor.unpack(container.data(), container.bits(), 64);
        String[] out = new String[64];
        for (int c = 0; c < 64; c++) {
            out[c] = column.dictionary().get(container.palette()[indices[c]]);
        }
        return out;
    }

    private static void assertCells(List<String> names, int[] expected, byte[] v20, int sectionIndex, String what) {
        assertNotNull(v20, what + ": served");
        String[] served = cells(v20, sectionIndex);
        for (int c = 0; c < 64; c++) {
            assertEquals(names.get(expected[c]), served[c], what + ", cell " + c);
        }
    }

    private static long shapeFaults() {
        return FaultCounters.global().count(FaultCounters.Site.BIOME_SHAPE);
    }

    // ---- the status key --------------------------------------------------------------

    @Test
    void aFinishedChunkIsServedUnderEitherSpellingOfTheStatusKey() {
        var biomes = paletteOnly(List.of(BIOMES.get(3)));
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] old = serve(chunk("Status", "minecraft:full", section(0, biomes)), transcode);
            byte[] renamed = serve(chunk("status", "minecraft:full", section(0, biomes)), transcode);
            assertNotNull(old, "Status (up to 26.3)");
            assertNotNull(renamed, "status (from 26.4): a chunk read as \"no status\" is generated anew");
            assertArrayEquals(old, renamed, "the key's spelling changes nothing about the chunk");
        }
    }

    @Test
    void aChunkThatIsNotFinishedIsNotServedUnderEitherSpelling() {
        var biomes = paletteOnly(List.of(BIOMES.get(3)));
        for (String key : new String[] {"Status", "status"}) {
            assertNull(serve(chunk(key, "minecraft:features", section(0, biomes)), true), key);
            assertNull(serve(chunk(key, "minecraft:noise_biomes", section(0, biomes)), true),
                    key + ": what an upgrade to 26.4 leaves a chunk at until its biomes are rerun");
            assertNull(serve(chunk(key, "not a status", section(0, biomes)), true), key);
        }
        assertNull(serve(chunk(null, null, section(0, biomes)), true), "no status at all");
    }

    @Test
    void theNewSpellingDecidesWhereAChunkHoldsBoth() {
        // No version writes both. If a tool ever does, the key the newer game reads wins.
        var biomes = paletteOnly(List.of(BIOMES.get(3)));
        var finished = chunk("status", "minecraft:full", section(0, biomes));
        finished.putString("Status", "minecraft:features");
        assertNotNull(serve(finished, true));
        var unfinished = chunk("status", "minecraft:features", section(0, biomes));
        unfinished.putString("Status", "minecraft:full");
        assertNull(serve(unfinished, true));
    }

    @Test
    void theSelectiveParseKeepsTheStatusUnderEitherSpelling() throws Exception {
        // The pool-side parse loads whitelisted root keys and skips the rest. A status
        // key that is not on the list is skipped, and the chunk then has no status.
        assertTrue(SelectiveChunkNbtLoader.ROOT_KEY_WHITELIST.containsAll(List.of("status", "Status")));
        for (String key : new String[] {"Status", "status"}) {
            var full = chunk(key, "minecraft:full", section(0, paletteOnly(List.of(BIOMES.get(3)))));
            full.putInt("DataVersion", 1);
            full.putLong("LastUpdate", 42L);
            var out = new ByteArrayOutputStream();
            try (var data = new DataOutputStream(out)) {
                NbtIo.write(full, data);
            }
            var record = Optional.of(new NbtSectionSerializer.RawChunkRecord(out.toByteArray(), (byte) 3));
            var sparse = NbtSectionSerializer.parseRawChunk(record, 0, 0, true);
            assertEquals(java.util.Set.of(key, "sections"), sparse.keySet(), "what the selective parse keeps");
            byte[] served = NbtSectionSerializer.serializeChunkNbt(sparse, REGISTRY_ACCESS);
            assertNotNull(served, key + ": the sparse tag still says the chunk is finished");
            assertArrayEquals(NbtSectionSerializer.serializeChunkNbt(
                    NbtSectionSerializer.parseRawChunk(record, 0, 0, false), REGISTRY_ACCESS), served);
        }
    }
}
