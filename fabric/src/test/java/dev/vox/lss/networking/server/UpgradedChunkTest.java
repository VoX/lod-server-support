package dev.vox.lss.networking.server;

import com.mojang.serialization.Lifecycle;
import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.common.wire.SectionBiomes;
import dev.vox.lss.common.wire.WireSectionCursor;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A world that Minecraft 26.4 upgraded in place ({@code --forceUpgrade}, "Optimize
 * World") holds no chunk that says {@code full}: every finished chunk waits at
 * {@code status: minecraft:noise_biomes} with a {@code retrogen} entry and its biomes
 * under {@code noise_biomes}, until the game loads it once. Read as "not finished", each
 * of them would be sent to generation: a load storm on every upgraded server.
 *
 * <p>The fixtures are REAL chunks, read out of the region files of such a world
 * ({@code upgraded-chunks/README.md} says how it was made). One chunk is kept three
 * times: as 26.3 saved it, as 26.4's upgrade left it, and as 26.4 saved it after loading
 * it. What the suite holds the serializer to is the terrain itself: the upgraded chunk
 * is served, and served as the very bytes the chunk gave before the upgrade.
 *
 * <p>Nothing here names a line: the 26.3 form, the upgraded form and the 26.4 form are
 * all chunks a serializer can be handed, whatever it was built for.
 */
class UpgradedChunkTest {

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final String SAVED_BY_26_3 = "chunk-2-2.saved-by-26.3.nbt.gz";
    private static final String FORCEUPGRADED = "chunk-2-2.forceupgraded-by-26.4.nbt.gz";
    private static final String LOADED_AND_SAVED = "chunk-2-2.loaded-and-saved-by-26.4.nbt.gz";
    private static final String WAS_TERRAIN = "chunk-0-6.forceupgraded-by-26.4.was-terrain.nbt.gz";
    private static final String STILL_NOISE_BIOMES =
            "chunk-0-5.loaded-and-saved-by-26.4.still-noise-biomes.nbt.gz";

    private static final String PLAINS = "minecraft:plains";
    /** The overworld's sections, as the disk reader passes them. */
    private static final int MIN_SECTION = -4, MAX_SECTION = 19;

    private static RegistryAccess REGISTRY_ACCESS;

    @BeforeAll
    static void setup() {
        var source = VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
        var holders = new ArrayList<>(source.listElements().toList());
        holders.sort((a, b) -> a.key().identifier().toString().compareTo(b.key().identifier().toString()));
        MappedRegistry<Biome> biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        for (var holder : holders) {
            biomes.register(holder.key(), holder.value(), RegistrationInfo.BUILT_IN);
        }
        biomes.freeze();
        REGISTRY_ACCESS = new RegistryAccess.ImmutableRegistryAccess(List.of(biomes));
    }

    @AfterEach
    void forgetWhatWasCounted() {
        FaultCounters.global().forgetForTest(FaultCounters.Site.BIOME_SHAPE);
    }

    // ---- fixtures and helpers --------------------------------------------------------

    private static CompoundTag load(String name) throws IOException {
        try (var in = UpgradedChunkTest.class.getResourceAsStream("/upgraded-chunks/" + name)) {
            assertNotNull(in, "fixture " + name);
            return NbtIo.readCompressed(in, NbtAccounter.unlimitedHeap());
        }
    }

    private static byte[] serve(CompoundTag chunk, boolean transcode) {
        return NbtSectionSerializer.serializeChunkNbt(chunk, REGISTRY_ACCESS, null,
                MIN_SECTION, MAX_SECTION, transcode);
    }

    private static List<CompoundTag> sections(CompoundTag chunk) {
        var out = new ArrayList<CompoundTag>();
        for (var tag : chunk.getList("sections").orElseThrow()) out.add((CompoundTag) tag);
        return out;
    }

    /** The biome name of each of the 64 cells of a served section. */
    private static String[] cells(WireSectionCursor.WireColumn column, WireSectionCursor.WireSection section) {
        var container = section.biomes();
        int[] indices = container.bits() == 0 ? new int[64]
                : WireSectionCursor.unpack(container.data(), container.bits(), 64);
        String[] out = new String[64];
        for (int c = 0; c < 64; c++) {
            out[c] = column.dictionary().get(container.palette()[indices[c]]);
        }
        return out;
    }

    private static List<String> names(CompoundTag container) {
        var out = new ArrayList<String>();
        for (var tag : container.getList("palette").orElseThrow()) out.add(((StringTag) tag).value());
        return out;
    }

    /** The finished upgraded chunk, changed the way {@code change} says. */
    private static CompoundTag upgradedWith(Consumer<CompoundTag> change) throws IOException {
        var chunk = load(FORCEUPGRADED);
        change.accept(chunk);
        return chunk;
    }

    // ---- what the fixtures are (so that a wrong file is red here, not green below) ------

    @Test
    void theFixturesAreWhatTheReadmeSays() throws IOException {
        var before = load(SAVED_BY_26_3);
        assertEquals("minecraft:full", before.getStringOr("Status", null));
        assertFalse(before.contains("status") || before.contains("retrogen"));
        for (var s : sections(before)) assertTrue(s.contains("biomes") && !s.contains("noise_biomes"));

        var upgraded = load(FORCEUPGRADED);
        assertEquals("minecraft:noise_biomes", upgraded.getStringOr("status", null));
        assertFalse(upgraded.contains("Status"));
        var retrogen = upgraded.getCompound("retrogen").orElseThrow();
        assertEquals(Set.of("target_status", "statuses_to_rerun"), retrogen.keySet());
        assertEquals("minecraft:full", retrogen.getStringOr("target_status", null));
        assertEquals(List.of(StringTag.valueOf("minecraft:biomes")),
                List.copyOf(retrogen.getList("statuses_to_rerun").orElseThrow()));
        var beforeSections = sections(before);
        var upgradedSections = sections(upgraded);
        assertEquals(beforeSections.size(), upgradedSections.size());
        boolean twoBiomes = false;
        for (int i = 0; i < beforeSections.size(); i++) {
            var b = beforeSections.get(i);
            var u = upgradedSections.get(i);
            assertFalse(u.contains("biomes"), "the upgrade leaves no biomes tag");
            assertEquals(b.get("biomes"), u.get("noise_biomes"), "the old biomes, moved");
            assertEquals(b.get("block_states"), u.get("block_states"), "blocks untouched");
            assertEquals(b.get("SkyLight"), u.get("SkyLight"), "sky light untouched");
            assertEquals(b.get("BlockLight"), u.get("BlockLight"), "block light untouched");
            twoBiomes |= names(u.getCompound("noise_biomes").orElseThrow()).size() > 1;
        }
        assertTrue(twoBiomes, "premise: a section with more than one biome");

        var loaded = load(LOADED_AND_SAVED);
        assertEquals("minecraft:full", loaded.getStringOr("status", null));
        assertFalse(loaded.contains("retrogen"));
        for (var s : sections(loaded)) assertTrue(s.contains("biomes") && !s.contains("noise_biomes"));
    }

    // ---- the upgraded chunk is terrain that is there --------------------------------

    @Test
    void aChunkTheUpgradeLeftWaitingForItsBiomesIsServedAsItWasBeforeTheUpgrade() throws IOException {
        var before = load(SAVED_BY_26_3);
        var upgraded = load(FORCEUPGRADED);
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] was = serve(before, transcode);
            byte[] is = serve(upgraded, transcode);
            assertNotNull(was, "premise: the chunk 26.3 saved is served");
            assertNotNull(is, "a finished chunk the upgrade took back to noise_biomes is terrain"
                    + " that is there: unserved, it goes to generation (transcode " + transcode + ")");
            assertArrayEquals(was, is, "the same blocks, light and biomes: the same column");
        }
        assertArrayEquals(serve(upgraded, false), serve(upgraded, true), "transcoder and object path");
        var column = WireSectionCursor.parse(serve(upgraded, true), WireSectionCursor.Layout.V20);
        assertTrue(column.sections().size() >= 8, "a real column: " + column.sections().size() + " sections");
        assertTrue(column.dictionary().contains("minecraft:forest")
                && column.dictionary().contains("minecraft:sulfur_caves"),
                "the chunk's own biomes are in the column: " + column.dictionary());
        assertFalse(column.dictionary().contains(PLAINS), "nothing fell back to the default biome");
    }

    @Test
    void theBiomesAreTheOnesUnderNoiseBiomesCellForCell() throws IOException {
        var upgraded = load(FORCEUPGRADED);
        byte[] bytes = serve(upgraded, true);
        assertNotNull(bytes, "the upgraded chunk is served");
        var column = WireSectionCursor.parse(bytes, WireSectionCursor.Layout.V20);
        int compared = 0;
        for (var tag : sections(upgraded)) {
            int y = tag.getIntOr("Y", Integer.MIN_VALUE);
            var served = column.sections().stream().filter(s -> s.sectionY() == y).findFirst().orElse(null);
            if (served == null) continue; // an all-air, unlit section is not in a column
            var container = tag.getCompound("noise_biomes").orElseThrow();
            var palette = names(container);
            long[] data = container.getLongArray("data").orElse(null);
            int bits = palette.size() == 1 ? 0 : 32 - Integer.numberOfLeadingZeros(palette.size() - 1);
            int[] indices = bits == 0 ? new int[64] : WireSectionCursor.unpack(data, bits, 64);
            String[] got = cells(column, served);
            for (int c = 0; c < 64; c++) {
                assertEquals(palette.get(indices[c]), got[c], "section " + y + ", cell " + c);
            }
            compared++;
        }
        assertTrue(compared >= 8, "sections compared: " + compared);
    }

    @Test
    void theSelectiveParseKeepsWhatTellsAnUpgradedChunk() throws IOException {
        // The pool-side parse loads the listed root keys and skips the rest. Without
        // retrogen on the list the sparse chunk is a plain noise_biomes chunk: unserved.
        var upgraded = load(FORCEUPGRADED);
        var out = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(out)) {
            NbtIo.write(upgraded, data);
        }
        var record = Optional.of(new NbtSectionSerializer.RawChunkRecord(out.toByteArray(), (byte) 3));
        var sparse = NbtSectionSerializer.parseRawChunk(record, 2, 2, true);
        assertEquals(Set.of("status", "sections", "retrogen"), sparse.keySet(),
                "what the selective parse keeps of an upgraded chunk");
        byte[] served = serve(sparse, true);
        assertNotNull(served, "the sparse tag still tells a finished chunk");
        assertArrayEquals(serve(NbtSectionSerializer.parseRawChunk(record, 2, 2, false), true), served);
        assertArrayEquals(serve(upgraded, true), served);
    }

    @Test
    void whateverThisMinecraftsOwnChunkFixDoesToAChunkItIsServedAsBefore() throws IOException {
        // The fixtures are files; this is the game. Its own DataFixer, in this JVM, takes
        // the chunk 26.3 saved to this Minecraft's version: nothing happens where this
        // Minecraft is 26.3, and from 26.4 the fix leaves the chunk waiting at
        // noise_biomes. Either way the chunk is terrain that is there, and it is served
        // as the very column it was.
        int current = SharedConstants.getCurrentVersion().dataVersion().version();
        var before = load(SAVED_BY_26_3);
        int savedBy = before.getIntOr("DataVersion", -1);
        assertEquals(5023, savedBy, "premise: the fixture's data version (26.3)");
        var fixed = DataFixTypes.CHUNK.update(DataFixers.getDataFixer(), load(SAVED_BY_26_3), savedBy, current);
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] was = serve(before, transcode);
            assertNotNull(was);
            assertArrayEquals(was, serve(fixed, transcode),
                    "the chunk as this Minecraft's own fix leaves it (data version " + current
                            + ", status " + fixed.getStringOr("status", fixed.getStringOr("Status", "?"))
                            + ") is the column it was (transcode " + transcode + ")");
        }
        // And on the Minecraft that made the upgraded fixture, the fixer's result IS that
        // fixture: the file is what the game writes, not a one-off of one world.
        var kept = load(FORCEUPGRADED);
        if (current == kept.getIntOr("DataVersion", -1)) {
            assertEquals(kept.get("status"), fixed.get("status"));
            assertEquals(kept.get("retrogen"), fixed.get("retrogen"));
            assertEquals(kept.get("sections"), fixed.get("sections"));
        }
    }

    // ---- and nothing else at that status is ---------------------------------------------

    @Test
    void aChunkTheUpgradeFoundUnfinishedStaysUnserved() throws IOException {
        var wasTerrain = load(WAS_TERRAIN);
        assertEquals("minecraft:noise_biomes", wasTerrain.getStringOr("status", null));
        assertEquals("minecraft:terrain",
                wasTerrain.getCompound("retrogen").orElseThrow().getStringOr("target_status", null));
        var stillNoiseBiomes = load(STILL_NOISE_BIOMES);
        assertEquals("minecraft:initialize_light",
                stillNoiseBiomes.getCompound("retrogen").orElseThrow().getStringOr("target_status", null));
        for (boolean transcode : new boolean[] {true, false}) {
            assertNull(serve(wasTerrain, transcode), "was at terrain");
            assertNull(serve(stillNoiseBiomes, transcode), "was at initialize_light");
        }
    }

    @Test
    void onlyExactlyWhatTheUpgradeWritesForAFullChunkIsTakenForFinished() throws IOException {
        for (boolean transcode : new boolean[] {true, false}) {
            assertNotNull(serve(upgradedWith(c -> { }), transcode), "premise: unchanged, it is served");
            assertNull(serve(upgradedWith(c -> c.remove("retrogen")), transcode),
                    "no retrogen entry: a chunk that was at biomes");
            assertNull(serve(upgradedWith(c -> c.getCompound("retrogen").orElseThrow()
                    .putString("target_status", "minecraft:light")), transcode), "target light");
            assertNull(serve(upgradedWith(c -> c.getCompound("retrogen").orElseThrow()
                    .remove("target_status")), transcode), "no target");
            assertNull(serve(upgradedWith(c -> c.getCompound("retrogen").orElseThrow()
                    .putBoolean("has_below_zero_retrogen", true)), transcode),
                    "blocks below Y=0 still to be generated");
            assertNull(serve(upgradedWith(c -> c.getCompound("retrogen").orElseThrow()
                    .getList("statuses_to_rerun").orElseThrow()
                    .add(StringTag.valueOf("minecraft:features"))), transcode), "another step to re-run");
            assertNull(serve(upgradedWith(c -> c.getCompound("retrogen").orElseThrow()
                    .remove("statuses_to_rerun")), transcode), "no list of steps");
            assertNull(serve(upgradedWith(c -> c.putString("status", "minecraft:biomes")), transcode),
                    "the retrogen entry at another status");
            assertNull(serve(upgradedWith(c -> c.putString("status", "minecraft:empty")), transcode),
                    "a chunk from before 1.18 waits at empty with a target of full");
        }
    }

    @Test
    void atThisStatusABiomesTagIsAPlaceholderAndIsNotRead() throws IOException {
        // The real shape: a proto-chunk the game loaded and saved while still at
        // noise_biomes holds both tags in every section, and "biomes" is one entry of
        // plains whatever the terrain's biomes are.
        var real = load(STILL_NOISE_BIOMES);
        boolean realBiomeThatIsNotPlains = false;
        for (var s : sections(real)) {
            assertEquals(List.of(PLAINS), names(s.getCompound("biomes").orElseThrow()), "the placeholder");
            assertFalse(s.getCompound("biomes").orElseThrow().contains("data"));
            realBiomeThatIsNotPlains |= !names(s.getCompound("noise_biomes").orElseThrow()).contains(PLAINS);
        }
        assertTrue(realBiomeThatIsNotPlains, "premise: the terrain's biomes are not plains");

        // A finished chunk saved in that shape is served from noise_biomes all the same.
        var withPlaceholder = upgradedWith(c -> {
            for (var s : sections(c)) {
                var placeholder = new CompoundTag();
                var palette = new ListTag();
                palette.add(StringTag.valueOf(PLAINS));
                placeholder.put("palette", palette);
                s.put("biomes", placeholder);
            }
        });
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] served = serve(withPlaceholder, transcode);
            assertNotNull(served);
            assertArrayEquals(serve(load(FORCEUPGRADED), transcode), served,
                    "the placeholder changes nothing (transcode " + transcode + ")");
            assertFalse(WireSectionCursor.parse(served, WireSectionCursor.Layout.V20)
                    .dictionary().contains(PLAINS), "plains was never the terrain's biome");
        }
    }

    // ---- after the game has loaded it once ---------------------------------------------

    @Test
    void theChunkTheGameLoadedAndSavedIsFullWithABiomePerBlock() throws IOException {
        var loaded = load(LOADED_AND_SAVED);
        boolean perBlockData = false;
        for (boolean transcode : new boolean[] {true, false}) {
            byte[] bytes = serve(loaded, transcode);
            assertNotNull(bytes, "status full again: served (transcode " + transcode + ")");
            var column = WireSectionCursor.parse(bytes, WireSectionCursor.Layout.V20);
            assertFalse(column.dictionary().contains(PLAINS), "nothing fell back to the default biome");
            int compared = 0;
            for (var tag : sections(loaded)) {
                int y = tag.getIntOr("Y", Integer.MIN_VALUE);
                var served = column.sections().stream().filter(s -> s.sectionY() == y).findFirst().orElse(null);
                if (served == null) continue;
                var container = tag.getCompound("biomes").orElseThrow();
                var palette = names(container);
                String[] got = cells(column, served);
                if (palette.size() == 1) {
                    for (int c = 0; c < 64; c++) assertEquals(palette.get(0), got[c]);
                } else {
                    // One biome per block: 4096 entries at ceillog2(palette) bits. A
                    // served cell is the biome of the block the reduction reads it at.
                    int bits = 32 - Integer.numberOfLeadingZeros(palette.size() - 1);
                    long[] data = container.getLongArray("data").orElseThrow();
                    assertEquals((4096 + 64 / bits - 1) / (64 / bits), data.length, "the per-block form");
                    int[] indices = WireSectionCursor.unpack(data, bits, 4096);
                    for (int c = 0; c < 64; c++) {
                        assertEquals(palette.get(indices[SectionBiomes.sampleIndex(c)]), got[c],
                                "section " + y + ", cell " + c);
                    }
                    perBlockData = true;
                }
                compared++;
            }
            assertTrue(compared >= 8, "sections compared: " + compared);
        }
        assertTrue(perBlockData, "premise: a section with more than one biome in the per-block form");
        assertArrayEquals(serve(loaded, false), serve(loaded, true), "transcoder and object path");
    }
}
