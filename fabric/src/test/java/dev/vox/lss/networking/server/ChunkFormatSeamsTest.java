package dev.vox.lss.networking.server;

import com.mojang.serialization.Lifecycle;
import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.common.wire.NativeSectionShape;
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
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import org.junit.jupiter.api.AfterEach;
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
    /** Every vanilla biome, by name, and after them the test's own (1.21.1 line, see
     *  {@link #setup}); the registry holds them in this order. */
    private static List<String> BIOMES;
    private static final String PLAINS = "minecraft:plains";

    @BeforeAll
    static void setup() {
        // 1.21.1 line: createLookup and location(), this game's spellings.
        var source = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME);
        var holders = new ArrayList<>(source.listElements().toList());
        holders.sort((a, b) -> a.key().location().toString().compareTo(b.key().location().toString()));
        MappedRegistry<Biome> biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        var names = new ArrayList<String>();
        for (var holder : holders) {
            biomes.register(holder.key(), holder.value(), RegistrationInfo.BUILT_IN);
            names.add(holder.key().location().toString());
        }
        // 1.21.1 line: this Minecraft has 64 biomes, 63 beside plains, and the cases
        // below need more names than v20 has cells (a 65th to be the one no cell holds).
        // So the registry gets eight of the test's own after the game's: to the
        // serializers a biome is a name the registry knows, whoever registered it.
        for (int i = 0; i < 8; i++) {
            var key = net.minecraft.resources.ResourceKey.create(Registries.BIOME,
                    net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("lss_test", "biome_" + i));
            biomes.register(key, new Biome.BiomeBuilder()
                    .hasPrecipitation(false).temperature(0.5F).downfall(0.5F)
                    .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder()
                            .fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                    .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY)
                    .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
                    .build(), RegistrationInfo.BUILT_IN);
            names.add(key.location().toString());
        }
        biomes.freeze();
        REGISTRY_ACCESS = new RegistryAccess.ImmutableRegistryAccess(List.of(biomes));
        names.remove(PLAINS); // the default: a fixture that holds it could not tell a fallback
        BIOMES = List.copyOf(names);
        assertTrue(BIOMES.size() >= 65, "premise: more biomes than v20's 64 cells, got " + BIOMES.size());
    }

    /** The counter these cases move is the process-wide one that diagnostics print.
     *  What they record must not stay on the line other suites of this JVM read. */
    @AfterEach
    void forgetWhatWasCounted() {
        FaultCounters.global().forgetForTest(FaultCounters.Site.BIOME_SHAPE);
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
        var states = dev.vox.lss.testutil.TestPalettedContainers.createForBlockStates();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                states.set(x, 0, z, Blocks.STONE.defaultBlockState());
            }
        }
        if (ore) states.set(3, 0, 3, Blocks.DIAMOND_ORE.defaultBlockState());
        var s = new CompoundTag();
        s.putInt("Y", y);
        s.put("block_states", dev.vox.lss.testutil.TestPalettedContainers.blockStatesContainerCodec()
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
            assertNull(serve(chunk(key, "minecraft:light", section(0, biomes)), true), key);
            assertNull(serve(chunk(key, "minecraft:empty", section(0, biomes)), true), key);
            assertNull(serve(chunk(key, "not a status", section(0, biomes)), true), key);
        }
        assertNull(serve(chunk(null, null, section(0, biomes)), true), "no status at all");
        // minecraft:noise_biomes is left out of this list on purpose: 26.4's chunk fix
        // (MoveNoiseBiomesFix) leaves EVERY finished chunk it upgrades at that status,
        // with a retrogen entry that targets full, and such a chunk is terrain that is
        // there. UpgradedChunkTest holds the serializer to real chunks of such a world,
        // served and unserved; ChunkStatusNbt has the rule.
    }

    /** What 26.4's chunk fix adds to a chunk it leaves waiting for a biome rerun. */
    private static CompoundTag retrogen(String target, String... rerun) {
        var tag = new CompoundTag();
        tag.putString("target_status", target);
        var list = new ListTag();
        for (String status : rerun) list.add(StringTag.valueOf(status));
        tag.put("statuses_to_rerun", list);
        return tag;
    }

    /**
     * The state 26.4's chunk fix leaves a finished chunk in, built by hand in this line's
     * own blocks: status {@code noise_biomes}, a {@code retrogen} entry that targets full
     * and re-runs only the biomes, and each section's biomes under {@code noise_biomes}
     * in the 64-entry layout. It is served as the bytes of its twin that says full and
     * holds the same cells under {@code biomes}, and it is not served when any part of
     * that state differs. {@code UpgradedChunkTest} holds the same rule to real chunks of
     * an upgraded world, which only a game at least as new as the one that saved them can
     * decode; this case runs on every line.
     */
    @Test
    void aChunkWaitingOnlyForItsBiomesIsServedAsItsFinishedTwin() {
        var names = BIOMES.subList(0, 3);
        int[] cells = new int[64];
        for (int i = 0; i < 64; i++) cells[i] = (i * 7 + i / 5) % 3;
        java.util.function.Supplier<CompoundTag> waitingSection = () -> {
            var section = section(0, null);
            section.put("noise_biomes", biomes(names, cells));
            return section;
        };
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] twin = serve(fullChunk(section(0, biomes(names, cells))), transcode);
            assertNotNull(twin, "premise: the finished twin is served");
            assertFalse(Arrays.equals(twin, serve(fullChunk(section(0, paletteOnly(List.of(PLAINS)))), transcode)),
                    "premise: its biomes are not the default");

            var waiting = chunk("status", "minecraft:noise_biomes", waitingSection.get());
            waiting.put("retrogen", retrogen("minecraft:full", "minecraft:biomes"));
            assertArrayEquals(twin, serve(waiting, transcode), "served as its finished twin (transcode " + transcode + ")");

            // At this status a biomes tag is the game's placeholder: it is not read.
            var placeholderSection = waitingSection.get();
            placeholderSection.put("biomes", paletteOnly(List.of(PLAINS)));
            var withPlaceholder = chunk("status", "minecraft:noise_biomes", placeholderSection);
            withPlaceholder.put("retrogen", retrogen("minecraft:full", "minecraft:biomes"));
            assertArrayEquals(twin, serve(withPlaceholder, transcode), "the placeholder under biomes is not read");

            // Anything else at noise_biomes is a chunk still being made.
            assertNull(serve(chunk("status", "minecraft:noise_biomes", waitingSection.get()), transcode), "no retrogen entry");
            for (var other : List.of(retrogen("minecraft:light", "minecraft:biomes"),
                    retrogen("minecraft:full", "minecraft:biomes", "minecraft:features"),
                    retrogen("minecraft:full"))) {
                var notFinished = chunk("status", "minecraft:noise_biomes", waitingSection.get());
                notFinished.put("retrogen", other);
                assertNull(serve(notFinished, transcode), "not the state the fix leaves a finished chunk in: " + other);
            }
            var belowZero = chunk("status", "minecraft:noise_biomes", waitingSection.get());
            var entry = retrogen("minecraft:full", "minecraft:biomes");
            entry.putBoolean("has_below_zero_retrogen", true);
            belowZero.put("retrogen", entry);
            assertNull(serve(belowZero, transcode), "terrain below zero is still to be made");
        }
    }

    /**
     * The other half of the upgraded-chunk rule: nothing THIS Minecraft writes below FULL
     * is served. Every chunk status in the game's own registry, FULL aside, under either
     * spelling of the key: alone; with the entry a world from before 1.18 carries
     * ({@code below_zero_retrogen}, targeting full); and with a stranger's root
     * {@code retrogen} of exactly the upgrade's form plus {@code noise_biomes} in the
     * section. The rule asks for the status first, so only the status
     * {@code noise_biomes} with that entry is served, and only a game from 26.4 on has
     * that status at all.
     */
    @Test
    void noUnfinishedStatusOfThisMinecraftIsServed() {
        var names = BIOMES.subList(0, 2);
        int[] cells = new int[64];
        for (int i = 0; i < 64; i++) cells[i] = i % 2;
        var registry = net.minecraft.core.registries.BuiltInRegistries.CHUNK_STATUS;
        int statuses = 0;
        for (var status : registry) {
            if (status == net.minecraft.world.level.chunk.status.ChunkStatus.FULL) continue;
            String name = registry.getKey(status).toString();
            boolean theUpgradesOwnState = name.equals("minecraft:noise_biomes");
            for (String key : new String[] {"Status", "status"}) {
                for (boolean transcode : new boolean[] {true, false}) {
                    String what = name + " under " + key + " (transcode " + transcode + ")";
                    assertNull(serve(chunk(key, name, section(0, biomes(names, cells))), transcode), what);

                    var before118 = chunk(key, name, section(0, biomes(names, cells)));
                    var belowZero = new CompoundTag();
                    belowZero.putString("target_status", "minecraft:full");
                    before118.put("below_zero_retrogen", belowZero);
                    assertNull(serve(before118, transcode), what + " with below_zero_retrogen");

                    var section = section(0, biomes(names, cells));
                    section.put("noise_biomes", biomes(names, cells));
                    var withAStrangersEntry = chunk(key, name, section);
                    withAStrangersEntry.put("retrogen", retrogen("minecraft:full", "minecraft:biomes"));
                    if (theUpgradesOwnState) {
                        assertNotNull(serve(withAStrangersEntry, transcode), what + ": the state the upgrade leaves");
                    } else {
                        assertNull(serve(withAStrangersEntry, transcode), what + " with a stranger's retrogen");
                    }
                }
            }
            statuses++;
        }
        assertTrue(statuses >= 8, "this game's statuses below full: " + statuses);
    }

    @Test
    void theLinesOwnSpellingDecidesWhereAChunkHoldsBoth() {
        // No Minecraft writes both. A chunk that holds both was written by this line's
        // game and then given a root string of the other name by a mod or a tool (or the
        // other way round): the key this line's game reads is the chunk's status, and
        // the other one is not LSS's to interpret. Reading the other spelling first
        // would send a finished chunk to generation because of a stranger's tag.
        String own = NativeSectionShape.CHUNK_STATUS_KEY;
        String other = NativeSectionShape.CHUNK_STATUS_KEY_OTHER;
        assertEquals(java.util.Set.of("Status", "status"), java.util.Set.of(own, other));
        var biomes = paletteOnly(List.of(BIOMES.get(3)));
        for (boolean transcode : new boolean[] {true, false}) {
            var finished = chunk(own, "minecraft:full", section(0, biomes));
            finished.putString(other, "minecraft:features");
            assertNotNull(serve(finished, transcode), own + " says finished; " + other + " is not asked");
            assertArrayEquals(serve(chunk(own, "minecraft:full", section(0, biomes)), transcode),
                    serve(finished, transcode));
            var foreign = chunk(own, "minecraft:full", section(0, biomes));
            foreign.putString(other, "anything a mod might keep there");
            assertNotNull(serve(foreign, transcode));
            var unfinished = chunk(own, "minecraft:features", section(0, biomes));
            unfinished.putString(other, "minecraft:full");
            assertNull(serve(unfinished, transcode), own + " says unfinished");
        }
    }

    @Test
    void theLinesOwnSpellingIsTheOneItsMinecraftReads() {
        // The pair is line data (NativeSectionShape). What holds it to the line is the
        // game: its own reader of a saved chunk's status finds the status under the
        // line's key and under no other. A port that leaves the two the wrong way round
        // is red here, on its own Minecraft.
        // 1.21.1 line: there is no SerializableChunkData here. This Minecraft's chunk
        // reader is ChunkSerializer, and what it makes of a saved chunk's status is
        // getChunkTypeFromTag (the same getString of the same key as its read()): a
        // level chunk where the status it finds is full, a proto chunk for every other
        // status and for none.
        var own = new CompoundTag();
        own.putString(NativeSectionShape.CHUNK_STATUS_KEY, "minecraft:full");
        assertEquals(ChunkType.LEVELCHUNK, ChunkSerializer.getChunkTypeFromTag(own));
        var other = new CompoundTag();
        other.putString(NativeSectionShape.CHUNK_STATUS_KEY_OTHER, "minecraft:full");
        assertEquals(ChunkType.PROTOCHUNK, ChunkSerializer.getChunkTypeFromTag(other),
                "this Minecraft does not read the other spelling");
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
            assertEquals(java.util.Set.of(key, "sections"), sparse.getAllKeys(), "what the selective parse keeps");
            byte[] served = NbtSectionSerializer.serializeChunkNbt(sparse, REGISTRY_ACCESS);
            assertNotNull(served, key + ": the sparse tag still says the chunk is finished");
            assertArrayEquals(NbtSectionSerializer.serializeChunkNbt(
                    NbtSectionSerializer.parseRawChunk(record, 0, 0, false), REGISTRY_ACCESS), served);
        }
    }

    // ---- biomes: the two forms ---------------------------------------------------------

    @Test
    void perBlockBiomesAreServedAsTheBiomeAtEachCellsCentre() {
        // A chunk 26.4 saved: 4096 biome entries. Three biomes at the cell centres, two
        // more everywhere else. Plains (the default every unreadable shape falls back
        // to) is nowhere in it.
        var names = BIOMES.subList(0, 3);
        int[] cells = cellsOver(3, 1);
        var chunk = fullChunk(section(0, perBlock(names, cells, BIOMES.subList(10, 12), 2)));
        long faults = shapeFaults();
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] served = serve(chunk, transcode);
            assertCells(names, cells, served, 0, "transcode " + transcode);
            var dictionary = WireSectionCursor.parse(served, WireSectionCursor.Layout.V20).dictionary();
            assertFalse(dictionary.contains(PLAINS), "nothing fell back to the default biome");
            assertFalse(dictionary.contains(BIOMES.get(10)) || dictionary.contains(BIOMES.get(11)),
                    "a biome at no cell centre is not in the column: " + dictionary);
        }
        assertArrayEquals(serve(chunk, false), serve(chunk, true), "transcoder and object path");
        assertEquals(faults, shapeFaults(), "a known form is no recovered error");
    }

    @Test
    void cellBiomesAreServedCellForCell() {
        // A chunk saved before 26.4: 64 entries.
        var names = BIOMES.subList(0, 5);
        int[] cells = cellsOver(5, 3);
        var chunk = fullChunk(section(0, biomes(names, cells)));
        long faults = shapeFaults();
        assertCells(names, cells, serve(chunk, true), 0, "transcoder");
        assertCells(names, cells, serve(chunk, false), 0, "object path");
        assertArrayEquals(serve(chunk, false), serve(chunk, true), "transcoder and object path");
        assertEquals(faults, shapeFaults());
    }

    @Test
    void aPerBlockChunkIsServedWithTheBytesOfTheCellChunkThatHoldsItsCentres() {
        // The whole rule in one comparison. Two saves of "the same" section: one holds
        // 64 cells, the other 4096 blocks whose cell centres hold those cells' biomes
        // and whose other blocks hold biomes no cell has, behind a palette in another
        // order. They must be the same column, byte for byte, by both routes: the cell
        // read at 4q+2, the unused palette entries gone, the palette in first-use order.
        // Serving plains, reading another block of the cell, or keeping the per-block
        // palette would each change a byte.
        long faults = shapeFaults();
        long direct = NbtSectionSerializer.DIRECT_V20_EMITS.get();
        for (int n : new int[] {2, 5, 8, 12, 40, 64}) {
            var names = BIOMES.subList(0, n);
            int[] cells = cellsOver(n, 10 + n);
            var asCells = fullChunk(section(0, biomes(names, cells)), section(1, biomes(names, cells)));
            var asBlocks = fullChunk(section(0, perBlock(names, cells, BIOMES.subList(64, 65), 20 + n)),
                    section(1, perBlock(names, cells, BIOMES.subList(64, BIOMES.size()), 30 + n)));
            byte[] expected = serve(asCells, true);
            assertCells(names, cells, expected, 0, n + " biomes, cell form");
            assertArrayEquals(expected, serve(asCells, false), n + " biomes, cell form, object path");
            assertArrayEquals(expected, serve(asBlocks, true), n + " biomes, per-block form");
            assertArrayEquals(expected, serve(asBlocks, false), n + " biomes, per-block form, object path");
            byte[] plains = serve(fullChunk(section(0, null), section(1, null)), true);
            assertFalse(Arrays.equals(plains, expected), "premise: this is not the default-biome column");
        }
        assertTrue(NbtSectionSerializer.DIRECT_V20_EMITS.get() > direct,
                "premise: some of these columns took the direct route, so both routes were compared");
        assertEquals(faults, shapeFaults());
    }

    @Test
    void aPerBlockPaletteWiderThanV20AllowsIsReducedToWhatTheCellsUse() {
        // Every vanilla biome but plains in one section: a per-block palette of 7 bits
        // or more, where v20 has 6. The 64 cells cannot use more than 64 of them.
        int[] cells = cellsOver(64, 7);
        var names = BIOMES.subList(0, 64);
        var chunk = fullChunk(section(0, perBlock(names, cells, BIOMES.subList(64, BIOMES.size()), 8)));
        assertTrue(BIOMES.size() > 64, "premise: the saved palette (every name) needs more than six bits");
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] served = serve(chunk, transcode);
            assertCells(names, cells, served, 0, "transcode " + transcode);
            var container = WireSectionCursor.parse(served, WireSectionCursor.Layout.V20)
                    .sections().get(0).biomes();
            assertEquals(6, container.bits(), "64 biomes: ceillog2 = 6, v20's widest");
            assertEquals(64, container.palette().length);
            assertEquals(64, new LinkedHashSet<>(Arrays.stream(container.palette()).boxed().toList()).size(),
                    "no entry twice, none unused");
        }
        assertArrayEquals(serve(chunk, false), serve(chunk, true));
    }

    @Test
    void aOneEntryPaletteIsUniformInEitherForm() {
        // One name and no data is how both forms save a section of one biome. Stray
        // data of either length changes nothing: there is no index to read.
        var name = List.of(BIOMES.get(9));
        var bare = paletteOnly(name);
        var withCellData = paletteOnly(name);
        withCellData.putLongArray("data", new long[] {-1L});
        var withBlockData = paletteOnly(name);
        withBlockData.putLongArray("data", new long[64]);
        long faults = shapeFaults();
        byte[] expected = serve(fullChunk(section(0, bare)), true);
        assertCells(name, new int[64], expected, 0, "one entry");
        for (var tag : List.of(bare, withCellData, withBlockData)) {
            assertArrayEquals(expected, serve(fullChunk(section(0, tag)), true));
            assertArrayEquals(expected, serve(fullChunk(section(0, tag)), false));
        }
        assertEquals(faults, shapeFaults());
    }

    @Test
    void everyWriterOfASectionsBiomesKnowsBothForms() {
        // A masked column: the section with the hidden ore is rebuilt by the mask and
        // written with its biomes beside it; the section without is transcoded; a mixed
        // column takes the translate route. Each of those writes the section's biomes.
        var mask = new XrayMaskManager.MaskEntry(
                XrayMaskFilter.MaskSet.resolve(List.of("diamond_ore"), 64),
                dev.vox.lss.common.XrayMaskPolicy.FallbackKind.OVERWORLD, "test");
        // Five biomes and three decoys: eight palette entries, which the transcoder of
        // a line with 64 native entries still takes (more would go to the object path).
        var names = BIOMES.subList(0, 5);
        int[] low = cellsOver(5, 40);
        int[] high = cellsOver(5, 41);
        var asBlocks = fullChunk(section(0, true, perBlock(names, low, BIOMES.subList(20, 23), 42)),
                section(1, false, perBlock(names, high, BIOMES.subList(20, 23), 43)));
        var asCells = fullChunk(section(0, true, biomes(names, low)), section(1, false, biomes(names, high)));
        long direct = NbtSectionSerializer.DIRECT_V20_EMITS.get();
        byte[] served = serve(asBlocks, mask, true);
        assertEquals(direct, NbtSectionSerializer.DIRECT_V20_EMITS.get(),
                "premise: the masked section keeps this column off the direct route");
        assertCells(names, low, served, 0, "the masked section");
        assertCells(names, high, served, 1, "the transcoded section beside it");
        assertArrayEquals(served, serve(asBlocks, mask, false), "all sections by the object path");
        assertArrayEquals(serve(asCells, mask, true), served, "the same column saved in the cell form");
        byte[] unmasked = serve(asBlocks, null, true);
        assertFalse(Arrays.equals(unmasked, served), "premise: the mask changed the column");
        assertCells(names, low, unmasked, 0, "unmasked");
    }

    // ---- biomes: what is neither form ---------------------------------------------------

    @Test
    void biomeDataOfNeitherFormIsCountedAndServedWithTheDefault() {
        // Three biomes pack at two bits: 2 longs for 64 entries, 128 for 4096. Three
        // longs, or none, are a layout LSS does not know. The section is still served,
        // with the default biome, and the event is in diagnostics instead of nowhere.
        var names = BIOMES.subList(0, 3);
        var threeLongs = paletteOnly(names);
        threeLongs.putLongArray("data", new long[3]);
        var noData = paletteOnly(names);
        for (var tag : List.of(threeLongs, noData)) {
            for (boolean transcode : new boolean[] {true, false}) {
                long before = shapeFaults();
                byte[] served = serve(fullChunk(section(0, tag), section(1, tag)), transcode);
                assertNotNull(served);
                for (int s = 0; s < 2; s++) {
                    for (String cell : cells(served, s)) {
                        assertEquals(PLAINS, cell);
                    }
                }
                assertEquals(before + 2, shapeFaults(), "one for each section, transcode " + transcode);
            }
        }
        assertTrue(FaultCounters.global().diagLine().contains("biome.shape="),
                "the count is on the diagnostics line: " + FaultCounters.global().diagLine());
    }

    @Test
    void aBiomeIndexBeyondThePaletteWhereACellIsReadIsTheDefaultBiomeAndCounted() {
        // A 4096-entry tag with three names packs at two bits, so the value 3 points at
        // nothing: bit-rot, or a region an editor wrote. Minecraft's own unpack keeps such
        // an array as it is (the object path below goes through it), so a loaded chunk
        // holds the index too and writes it out again. Read at a cell's block it used to
        // fail the whole column on every serve, and from disk that failure can end in
        // generation over terrain that is fine. The column is served: that cell has the
        // default biome and the section is counted once. Where no cell is read the index
        // changes nothing.
        var names = BIOMES.subList(0, 3);
        int[] cells = cellsOver(3, 4);
        var rng = new Random(9);
        int[] blocks = new int[4096];
        for (int b = 0; b < 4096; b++) blocks[b] = rng.nextInt(3);
        for (int c = 0; c < 64; c++) blocks[centreOf(c)] = cells[c];
        int[] rotten = blocks.clone();
        rotten[centreOf(21)] = 3;
        int[] unsampled = blocks.clone();
        unsampled[0] = 3;
        unsampled[4095] = 3;
        boolean native4096 = NativeSectionShape.NATIVE_BIOMES.perBlock();

        byte[] bothPaths = null;
        for (boolean transcode : new boolean[] {true, false}) {
            String what = "transcode " + transcode;
            byte[] clean = serve(fullChunk(section(0, biomes(names, blocks))), transcode);
            assertCells(names, cells, clean, 0, what + ", the premise");

            long before = shapeFaults();
            assertArrayEquals(clean, serve(fullChunk(section(0, biomes(names, unsampled))), transcode),
                    what + ": an index no cell reads changes nothing");
            assertEquals(before, shapeFaults(), what + ": and counts nothing");

            byte[] served = serve(fullChunk(section(0, biomes(names, rotten))), transcode);
            assertNotNull(served, what + ": the column is served");
            String[] servedCells = cells(served, 0);
            assertEquals(PLAINS, servedCells[21], what + ": the cell read at the index has the default biome");
            for (int c = 0; c < 64; c++) {
                if (c == 21) continue;
                // Where the tag is this line's own layout the other cells keep their
                // biomes. Where it is the other layout (a line with 64 native entries)
                // the older rule for a tag LSS re-shapes holds: the whole section has
                // the default.
                assertEquals(native4096 ? names.get(cells[c]) : PLAINS, servedCells[c], what + ", cell " + c);
            }
            assertEquals(before + 1, shapeFaults(), what + ": counted once for the section");
            if (bothPaths == null) bothPaths = served;
            assertArrayEquals(bothPaths, served, "transcoder and object path");
        }
    }

    @Test
    void anUnknownBiomeNameStaysTheQuietDefault() {
        // A biome of a mod that was removed. That was a silent default before, in a
        // world that is otherwise fine, and it stays one, whichever form the data has.
        var names = List.of(BIOMES.get(0), "removedmod:lost_biome");
        int[] cells = cellsOver(2, 5);
        long before = shapeFaults();
        for (var tag : List.of(biomes(names, cells),
                perBlock(names, cells, List.of(BIOMES.get(1)), 6),
                paletteOnly(List.of("removedmod:lost_biome")))) {
            for (boolean transcode : new boolean[] {true, false}) {
                byte[] served = serve(fullChunk(section(0, tag)), transcode);
                for (String cell : cells(served, 0)) {
                    assertEquals(PLAINS, cell);
                }
            }
        }
        assertEquals(before, shapeFaults(), "an unknown name is not an unknown shape");
    }

    @Test
    void aTagWithoutAPaletteStaysTheQuietDefault() {
        // No palette, or no biomes tag at all (vanilla's light-only cap sections): the
        // defaults these always were. Only a palette of two or more known biomes with
        // data of neither form is the counted case. (An EMPTY palette is not a default
        // on this path and never was: the game's codec accepts it and the container
        // then fails on write, which the reader treats as a read error. Unchanged.)
        var noPalette = new CompoundTag();
        noPalette.putLongArray("data", new long[2]);
        long before = shapeFaults();
        for (var tag : Arrays.asList(noPalette, null)) {
            for (boolean transcode : new boolean[] {true, false}) {
                byte[] served = serve(fullChunk(section(0, tag)), transcode);
                for (String cell : cells(served, 0)) {
                    assertEquals(PLAINS, cell);
                }
            }
        }
        assertEquals(before, shapeFaults());
    }
}
