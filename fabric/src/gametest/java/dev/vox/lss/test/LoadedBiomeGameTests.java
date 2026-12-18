package dev.vox.lss.test;

import static dev.vox.lss.test.TestPositions.chunkAt;
import static dev.vox.lss.test.TestPositions.holdChunk;
import static dev.vox.lss.test.TestPositions.releaseChunk;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.processing.RequestRegistration;
import dev.vox.lss.common.wire.NativeSectionShape;
import dev.vox.lss.common.wire.WireSectionCursor;
import dev.vox.lss.networking.server.ChunkDiskReader;
import dev.vox.lss.networking.server.SectionSerializer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.commands.FillBiomeCommand;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A loaded chunk whose sections really hold more than one biome, on a real server. Every
 * other game test runs on the flat preset, where a section has one biome and its container
 * no data, so nothing there reads a biome container the game built in memory.
 *
 * <p>The biomes come from the game's own fill ({@code FillBiomeCommand.fill}, what
 * {@code /fillbiome} runs): two boxes of two biomes that end on no 4x4x4 cell boundary,
 * over the flat world's one biome. What that leaves in memory is not what a save writes: the
 * fill keeps the container's first palette entry whether or not a block still uses it and
 * orders the rest as it met them, and a save writes the palette again in the order of first
 * use.
 *
 * <p>What is held on every line: the column served from memory right after the fill and the
 * column served from the region file after the save both give, cell for cell, the game's
 * own biomes; and the chunk loaded back from that save is served as the very bytes its
 * region file gave.
 *
 * <p>What is held only where a section holds a biome per block: memory right after the fill
 * and the save are the same BYTES. There every route to the wire builds the 64 cells'
 * palette again from the cells, so the container's own palette order cannot show. Where a
 * section holds 64 cells, a loaded chunk's biome palette goes to the wire in the order the
 * container has it, and after a fill that order can differ from the save's (the same cells,
 * other bytes: this test's two boxes happen to leave them equal, one box alone would not).
 * That difference is older than this test and costs at most one re-send of equal terrain;
 * it is recorded in the 0.25.0 plan, not asserted here.
 *
 * <p>Each served cell is also held to the game: it is the biome the game's own container
 * gives at the block the cell is read at ({@code 4q+2} on each axis). Where a section holds
 * a biome per block (Minecraft 26.4) the box edges run through cells, so that block is one
 * of several different ones and the choice is tested; where it holds 64 cells the game
 * snaps the boxes to cells and the same code reads the cell itself.
 */
public class LoadedBiomeGameTests {
    private static final Map<UUID, RequestRegistration> TEST_REGISTRATIONS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static RequestRegistration registration(UUID uuid) {
        return TEST_REGISTRATIONS.computeIfAbsent(uuid, ignored -> new RequestRegistration());
    }

    /** Far from every other test's chunks (their offsets end at 312). */
    private static final int FILLED_BIOME_CHUNK_OFFSET = 336;

    /** Entries on one axis of a section's biome container: 4 cells, or 16 blocks. */
    private static final int CONTAINER_EDGE = NativeSectionShape.NATIVE_BIOME_ENTRIES == 4096 ? 16 : 4;
    private static final int BLOCKS_PER_ENTRY = 16 / CONTAINER_EDGE;

    private static String name(Holder<Biome> biome) {
        return biome.unwrapKey().orElseThrow().location().toString(); // 1.21.1 line: location()
    }

    /** What the game holds at the block each cell is read at, section by section. */
    private static Map<Integer, String[]> gameCells(ServerLevel level, LevelChunk chunk) {
        var out = new TreeMap<Integer, String[]>();
        var sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            var container = sections[i].getBiomes();
            String[] names = new String[64];
            for (int cell = 0; cell < 64; cell++) {
                int qx = cell & 3, qz = (cell >> 2) & 3, qy = (cell >> 4) & 3;
                names[cell] = name(container.get((4 * qx + 2) / BLOCKS_PER_ENTRY,
                        (4 * qy + 2) / BLOCKS_PER_ENTRY, (4 * qz + 2) / BLOCKS_PER_ENTRY));
            }
            out.put(level.getMinSection() + i, names); // 1.21.1 line: getMinSection()
        }
        return out;
    }

    /** True when some cell of the section holds blocks of different biomes. */
    private static boolean aCellIsSplit(LevelChunk chunk, int sectionIndex) {
        var container = chunk.getSections()[sectionIndex].getBiomes();
        for (int cell = 0; cell < 64; cell++) {
            int qx = cell & 3, qz = (cell >> 2) & 3, qy = cell >> 4;
            var first = container.get(4 * qx, 4 * qy, 4 * qz);
            for (int b = 1; b < 64; b++) {
                if (container.get(4 * qx + (b & 3), 4 * qy + (b >> 4), 4 * qz + ((b >> 2) & 3)) != first) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Every served section's 64 cells against the game's; returns how many sections. */
    private static int assertServedCells(GameTestHelper helper, byte[] served, Map<Integer, String[]> game,
                                         String what) {
        var column = WireSectionCursor.parse(served, WireSectionCursor.Layout.V20);
        for (var section : column.sections()) {
            var container = section.biomes();
            int[] indices = container.bits() == 0 ? new int[64]
                    : WireSectionCursor.unpack(container.data(), container.bits(), 64);
            String[] expected = game.get((int) section.sectionY());
            helper.assertTrue(expected != null, what + ": section " + section.sectionY() + " is one the chunk has");
            for (int cell = 0; cell < 64; cell++) {
                String servedName = column.dictionary().get(container.palette()[indices[cell]]);
                helper.assertTrue(expected[cell].equals(servedName), what + ": section " + section.sectionY()
                        + " cell " + cell + " is served as " + servedName + ", the game holds " + expected[cell]
                        + " at the block it is read at");
            }
        }
        return column.sections().size();
    }

    private static String describeMismatch(byte[] disk, byte[] memory) {
        if (disk == null || memory == null) {
            return "one side served nothing: region file " + (disk == null ? "null" : disk.length + " bytes")
                    + ", memory " + (memory == null ? "null" : memory.length + " bytes");
        }
        return "the column served from memory after the fill is not the column served from its save: lengths "
                + memory.length + " and " + disk.length + ", first difference at byte " + Arrays.mismatch(disk, memory);
    }

    // 1.21.1 line: the game's own @GameTest (template, timeoutTicks).
    @GameTest(template = "fabric-gametest-api-v1:empty", timeoutTicks = 1600)
    public void aChunkWithFilledBiomesIsServedFromMemoryAsFromItsSave(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var origin = chunkAt(helper.absolutePos(BlockPos.ZERO));
        int cx = origin.x() + FILLED_BIOME_CHUNK_OFFSET;
        int cz = origin.z() + 7;
        var chunkPos = chunkAt(cx, cz);
        var chunkSource = level.getChunkSource();
        int bx = cx * 16, bz = cz * 16;
        // 1.21.1 line: getMinBuildHeight(), registryOrThrow and getHolderOrThrow.
        int floor = level.getMinBuildHeight();
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        // Two biomes the game test world is not made of (its flat overworld is one biome;
        // the premise below fails by name if a preset ever uses one of these).
        Holder<Biome> swamp = biomes.getHolderOrThrow(Biomes.SWAMP);
        Holder<Biome> jungle = biomes.getHolderOrThrow(Biomes.JUNGLE);

        // The chunk goes to disk once first: what is loaded back holds its BLOCKS as a save
        // orders them, so that the biomes are the only thing memory and disk can differ in.
        holdChunk(chunkSource, chunkPos);
        level.getChunk(cx, cz);
        helper.runAfterDelay(8, () -> releaseChunk(chunkSource, chunkPos));

        var reader = new ChunkDiskReader(1, false);
        var readerId = UUID.randomUUID();
        reader.registerPlayer(readerId, registration(readerId));
        var step = new AtomicInteger();
        var settledAt = new AtomicInteger();
        var fromMemory = new AtomicReference<byte[]>();
        var fromDisk = new AtomicReference<byte[]>();
        var game = new AtomicReference<Map<Integer, String[]>>();

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getTick() >= 10, "waiting for the chunk to be made and let go");
            switch (step.get()) {
                case 0 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null, "waiting for the new chunk to unload");
                    level.save(null, true, false);
                    holdChunk(chunkSource, chunkPos);
                    level.getChunk(cx, cz);
                    settledAt.set((int) helper.getTick() + 20);
                    step.set(1);
                    helper.assertTrue(false, "chunk saved and loaded back, letting its light settle");
                }
                case 1 -> {
                    helper.assertTrue(helper.getTick() >= settledAt.get(), "letting the loaded chunk's light settle");
                    LevelChunk chunk = level.getChunk(cx, cz);
                    // Two boxes that end on no cell boundary (cells start at 0, 4, 8, 12): the
                    // second overlaps the first and reaches into the section above.
                    var first = FillBiomeCommand.fill(level, new BlockPos(bx + 1, floor + 1, bz + 1),
                            new BlockPos(bx + 9, floor + 9, bz + 6), swamp);
                    var second = FillBiomeCommand.fill(level, new BlockPos(bx + 6, floor + 4, bz + 5),
                            new BlockPos(bx + 13, floor + 19, bz + 11), jungle);
                    helper.assertTrue(first.left().isPresent() && second.left().isPresent(),
                            "the game filled both boxes: " + first + ", " + second);

                    var cells = gameCells(level, chunk);
                    game.set(cells);
                    var lowest = new HashSet<>(Arrays.asList(cells.get(level.getMinSection())));
                    helper.assertTrue(lowest.size() == 3, "premise: the lowest section's cells hold three biomes (the world's own, swamp, jungle): " + lowest);
                    if (BLOCKS_PER_ENTRY == 1) {
                        helper.assertTrue(aCellIsSplit(chunk, 0),
                                "premise: a box edge runs through a cell, so the block a cell is read at is a choice");
                    }

                    byte[] served = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
                    helper.assertTrue(served != null, "the filled chunk is served from memory");
                    int sections = assertServedCells(helper, served, cells, "from memory");
                    helper.assertTrue(sections >= 1, "at least the lowest section is served");
                    fromMemory.set(served);
                    releaseChunk(chunkSource, chunkPos);
                    step.set(2);
                    helper.assertTrue(false, "filled and served from memory, waiting for the unload");
                }
                case 2 -> {
                    helper.assertTrue(chunkSource.getChunkNow(cx, cz) == null, "waiting for the filled chunk to unload");
                    level.save(null, true, false);
                    reader.submitReadDirect(readerId, registration(readerId), LSSConstants.DIM_STR_OVERWORLD,
                            level, cx, cz, 0, 0L);
                    step.set(3);
                    helper.assertTrue(false, "disk read submitted, awaiting result");
                }
                case 3 -> {
                    var result = reader.getPlayerQueue(readerId).poll();
                    helper.assertTrue(result != null, "waiting for the disk read result");
                    reader.shutdown();
                    helper.assertTrue(!result.notFound() && result.sectionBytes() != null,
                            "the filled chunk is served from its region file");
                    assertServedCells(helper, result.sectionBytes(), game.get(), "from the region file");
                    if (BLOCKS_PER_ENTRY == 1) {
                        // Only where the cells are palettized again on every route (see above).
                        helper.assertTrue(Arrays.equals(result.sectionBytes(), fromMemory.get()),
                                describeMismatch(result.sectionBytes(), fromMemory.get()));
                    }
                    fromDisk.set(result.sectionBytes());
                    step.set(4);
                    helper.assertTrue(false, "memory and disk agree, loading the chunk back");
                }
                // The usual direction as well: loaded back from that save, it is served the
                // same. Re-evaluated until equal, so a tick of light settling only delays it.
                case 4 -> {
                    LevelChunk chunk = level.getChunk(cx, cz);
                    byte[] again = SectionSerializer.serializeColumn(level, chunk, cx, cz).serializedSections();
                    helper.assertTrue(Arrays.equals(fromDisk.get(), again), describeMismatch(fromDisk.get(), again));
                }
                default -> helper.fail("unexpected step " + step.get());
            }
        });
    }
}
