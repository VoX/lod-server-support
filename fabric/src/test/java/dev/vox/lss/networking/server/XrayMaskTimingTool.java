package dev.vox.lss.networking.server;

import com.mojang.serialization.Lifecycle;
import dev.vox.lss.common.XrayMaskPolicy.FallbackKind;
import dev.vox.lss.common.config.ServerConfigBase;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Measurement tool for the x-ray mask ({@link XrayMaskFilter#mask}), NOT a CI test: it
 * skips itself unless the environment variable {@code LSS_XRAY_MASK_TIMING} is set.
 *
 * <pre>
 * LSS_XRAY_MASK_TIMING=1 bash tools/verify/run-gradle.sh :fabric:test \
 *     --tests '*XrayMaskTimingTool*' --console=plain
 * </pre>
 * It times the mask on sections built here to look like terrain (ores in veins, stone
 * kinds in blobs, caves as tunnels: runs of equal states matter to the mask, so a random
 * scatter would not do), one kind after the other, after a warm-up over all of them. Per
 * kind it reports nanoseconds per section, the minimum and the median over
 * {@value #ROUNDS} rounds, for the mask as it serves ({@link XrayMaskFilter#maskStates})
 * and, in the same rounds turn by turn, for the mask as it served in 0.24.1
 * ({@link XrayMaskFilter#maskCellByCell}: every cell through {@code get} and {@code set},
 * and a section built of the result): other work on the machine moves both, and their
 * ratio much less. The line under each kind is the count of the masked states that
 * {@code LevelChunkSection}'s constructor makes, timed alone: it is part of the first
 * number and no part of the second.
 *
 * <p>With {@code LSS_XRAY_MASK_REGIONS} naming a directory of Overworld region files
 * ({@code r.X.Z.mca}) it also times real sections (those below the default cutoff of 64
 * that the default mask rebuilds, by depth) and whole columns through the disk
 * serializer, with and without the mask. {@code LSS_XRAY_MASK_CHUNKS} bounds how many
 * chunks are read (default 400). Results are printed and, when
 * {@code LSS_XRAY_MASK_OUT} names a file, written there.
 */
class XrayMaskTimingTool {
    private static final int ROUNDS = 21;
    private static final int SECTIONS_PER_KIND = 48;
    private static final long ROUND_NANOS = 40_000_000L;
    private static final long WARMUP_NANOS = 3_000_000_000L;

    private static net.minecraft.core.Registry<Biome> factory; // 1.21.1 line: the seam handle is the biome registry

    private record Input(LevelChunkSection section, int sectionY) {}

    private record Kind(String name, XrayMaskFilter.MaskSet mask, List<Input> inputs) {}

    @Test
    void measure() throws Exception {
        assumeTrue(System.getenv("LSS_XRAY_MASK_TIMING") != null, "not requested (LSS_XRAY_MASK_TIMING is not set)");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var source = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME);
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        source.listElements().forEach(ref -> biomes.register(ref.key(), ref.value(), RegistrationInfo.BUILT_IN));
        biomes.freeze();
        RegistryAccess registryAccess = new RegistryAccess.ImmutableRegistryAccess(List.of(biomes));
        factory = registryAccess.registryOrThrow(Registries.BIOME);

        var mask64 = XrayMaskFilter.MaskSet.resolve(ServerConfigBase.defaultXrayHiddenBlocks(), 64);
        var mask56 = XrayMaskFilter.MaskSet.resolve(ServerConfigBase.defaultXrayHiddenBlocks(), 56);

        var kinds = new ArrayList<Kind>();
        kinds.add(new Kind("stone with ores (y 0..47)", mask64, build(1, Terrain::stoneWithOres)));
        kinds.add(new Kind("deepslate with ores (y -64..-1)", mask64, build(2, Terrain::deepslateWithOres)));
        kinds.add(new Kind("surface under the cutoff (y 48..63)", mask64, build(3, Terrain::surface)));
        kinds.add(new Kind("surface, cutoff 56 through it", mask56, build(3, Terrain::surface)));
        kinds.add(new Kind("many states (a built-up section)", mask64, build(4, Terrain::builtUp)));
        kinds.add(new Kind("more than 256 states (global palette)", mask64, build(5, Terrain::veryManyStates)));
        kinds.add(new Kind("ores mined out (stale palette)", mask64, build(6, Terrain::minedOut)));
        kinds.add(new Kind("no hidden block listed (gate only)", mask64, build(7, Terrain::plainStone)));

        var out = new StringBuilder();
        out.append("x-ray mask timing, ").append(ROUNDS).append(" rounds per line, ns per section (min / median)\n");
        out.append("as in 0.24.1: every cell through get, set for each that is not the replacement, and a section"
                + " built of the result, whose constructor counts the blocks; the ratio is of the medians\n");

        List<Kind> real = List.of();
        List<CompoundTag> chunks = List.of();
        String dir = System.getenv("LSS_XRAY_MASK_REGIONS");
        if (dir != null && !dir.isBlank()) {
            chunks = readChunks(Path.of(dir), intEnv("LSS_XRAY_MASK_CHUNKS", 400));
            real = realKinds(chunks, mask64);
        }

        var all = new ArrayList<Kind>(kinds);
        all.addAll(real);
        var maskEntry = new XrayMaskManager.MaskEntry(mask64, FallbackKind.OVERWORLD, "timing");
        warmUp(all, chunks, registryAccess, maskEntry);

        out.append("\nsections built here (").append(SECTIONS_PER_KIND).append(" per kind)\n").append(HEADER);
        for (Kind kind : kinds) out.append(line(kind));
        if (!real.isEmpty()) {
            out.append("\nreal sections from ").append(chunks.size()).append(" chunks of ").append(dir).append('\n')
                    .append(HEADER);
            for (Kind kind : real) out.append(line(kind));
            out.append("\nwhole columns through the disk serializer (ns per column)\n");
            out.append(columns(chunks, registryAccess, maskEntry));
        }

        System.out.println(out);
        String file = System.getenv("LSS_XRAY_MASK_OUT");
        if (file != null && !file.isBlank()) Files.writeString(Path.of(file), out.toString());
    }

    // ---- timing ----

    private static int intEnv(String name, int fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
    }

    private static long sink;

    /** One pass over a kind's sections: the mask as it serves (the masked states and
     *  their counts), or as it served in 0.24.1 (cell by cell, into a section whose
     *  constructor counts the blocks). */
    private static long pass(Kind kind, boolean asInV0241) {
        int[] replaced = new int[1];
        long acc = 0;
        for (Input input : kind.inputs()) {
            var section = input.section();
            if (asInV0241) {
                var masked = XrayMaskFilter.maskCellByCell(section, input.sectionY(), kind.mask(),
                        FallbackKind.OVERWORLD, factory, replaced);
                acc += replaced[0] + (masked == section ? 0 : masked.getStates().data.storage().getBits());
            } else {
                var masked = XrayMaskFilter.maskStates(section.getStates(), section.hasOnlyAir(), input.sectionY(),
                        kind.mask(), FallbackKind.OVERWORLD, factory);
                acc += masked == null ? 0 : masked.replacedCells() + masked.nonEmptyCount()
                        + masked.states().data.storage().getBits();
            }
        }
        return acc;
    }

    private static void warmUp(List<Kind> kinds, List<CompoundTag> chunks, RegistryAccess registryAccess,
                               XrayMaskManager.MaskEntry maskEntry) {
        long end = System.nanoTime() + WARMUP_NANOS;
        int i = 0;
        while (System.nanoTime() < end) {
            for (Kind kind : kinds) {
                if (kind.inputs().isEmpty()) continue;
                sink += pass(kind, false);
                sink += pass(kind, true);
            }
            if (!chunks.isEmpty()) {
                var chunk = chunks.get(i++ % chunks.size());
                sink += length(NbtSectionSerializer.serializeChunkNbt(chunk, registryAccess, maskEntry, -4, 19, true));
                sink += length(NbtSectionSerializer.serializeChunkNbt(chunk, registryAccess, null, -4, 19, true));
            }
        }
    }

    private static int length(byte[] bytes) {
        return bytes == null ? 0 : bytes.length;
    }

    /**
     * Per body {min, median} of the per-round averages. Each round runs every body in
     * turn, about {@link #ROUND_NANOS} each, so that what else the machine does at the
     * time falls on all of them alike. {@code units} is how many things one call of a
     * body handles.
     */
    private static double[][] rounds(int units, Runnable... bodies) {
        int[] passes = new int[bodies.length];
        for (int b = 0; b < bodies.length; b++) {
            long t0 = System.nanoTime();
            bodies[b].run();
            passes[b] = (int) Math.max(1, ROUND_NANOS / Math.max(1, System.nanoTime() - t0));
        }
        double[][] ns = new double[bodies.length][ROUNDS];
        for (int round = 0; round < ROUNDS; round++) {
            for (int b = 0; b < bodies.length; b++) {
                long start = System.nanoTime();
                for (int p = 0; p < passes[b]; p++) bodies[b].run();
                ns[b][round] = (System.nanoTime() - start) / (double) ((long) passes[b] * units);
            }
        }
        double[][] result = new double[bodies.length][];
        for (int b = 0; b < bodies.length; b++) {
            Arrays.sort(ns[b]);
            result[b] = new double[] {ns[b][0], ns[b][ROUNDS / 2]};
        }
        return result;
    }

    private static final String HEADER = String.format("%-38s %19s %19s %8s%n", "", "as in 0.24.1", "as it serves", "ratio");

    private static String line(Kind kind) {
        if (kind.inputs().isEmpty()) return String.format("%-38s no such section%n", kind.name());
        int rebuilt = 0;
        long replacedCells = 0;
        long paletteEntries = 0;
        int[] replaced = new int[1];
        var maskedSections = new ArrayList<LevelChunkSection>();
        for (Input input : kind.inputs()) {
            paletteEntries += Math.min(paletteSize(input.section().getStates()), 4096);
            var masked = XrayMaskFilter.mask(input.section(), input.sectionY(), kind.mask(),
                    FallbackKind.OVERWORLD, factory, replaced);
            if (masked != input.section()) {
                rebuilt++;
                replacedCells += replaced[0];
                maskedSections.add(masked);
            }
        }
        int sections = kind.inputs().size();
        double[][] ns = rounds(sections, () -> sink += pass(kind, true), () -> sink += pass(kind, false));
        var text = new StringBuilder(String.format(
                "%-38s %8.0f / %8.0f %8.0f / %8.0f %7.1fx   (%d sections, %d rebuilt, palette %.1f entries, %.1f cells hidden)%n",
                kind.name(), ns[0][0], ns[0][1], ns[1][0], ns[1][1], ns[0][1] / ns[1][1], sections, rebuilt,
                paletteEntries / (double) sections, rebuilt == 0 ? 0.0 : replacedCells / (double) rebuilt));
        if (!maskedSections.isEmpty()) {
            double[] ctor = rounds(maskedSections.size(), () -> {
                for (LevelChunkSection masked : maskedSections) {
                    var again = dev.vox.lss.platform.SectionConstruction.withStates(masked.getStates(),
                            dev.vox.lss.platform.SectionConstruction.biomes(masked));
                    sink += again.hasOnlyAir() ? 1 : 0;
                }
            })[0];
            text.append(String.format("%-38s %8.0f / %8.0f%n", "    of that, the section constructor", ctor[0], ctor[1]));
        }
        return text.toString();
    }

    private static String columns(List<CompoundTag> chunks, RegistryAccess registryAccess,
                                  XrayMaskManager.MaskEntry maskEntry) {
        double[][] ns = rounds(chunks.size(), () -> {
            for (CompoundTag chunk : chunks) {
                sink += length(NbtSectionSerializer.serializeChunkNbt(chunk, registryAccess, null, -4, 19, true));
            }
        }, () -> {
            for (CompoundTag chunk : chunks) {
                sink += length(NbtSectionSerializer.serializeChunkNbt(chunk, registryAccess, maskEntry, -4, 19, true));
            }
        });
        return String.format("%-38s %8.0f / %8.0f%n%-38s %8.0f / %8.0f%n%-38s %8.0f / %8.0f%n",
                "no mask", ns[0][0], ns[0][1],
                "default mask, cutoff 64", ns[1][0], ns[1][1],
                "    what the mask adds", ns[1][0] - ns[0][0], ns[1][1] - ns[0][1]);
    }

    // ---- real sections ----

    private static List<CompoundTag> readChunks(Path dir, int limit) throws IOException {
        List<Path> regions;
        try (var files = Files.list(dir)) {
            regions = files.filter(p -> p.getFileName().toString().matches("r\\.-?\\d+\\.-?\\d+\\.mca")).sorted().toList();
        }
        var chunks = new ArrayList<CompoundTag>();
        for (Path region : regions) {
            try (var raf = new RandomAccessFile(region.toFile(), "r")) {
                if (raf.length() < 8192) continue;
                byte[] header = new byte[4096];
                raf.readFully(header);
                // Every seventh chunk: neighbours look alike, a spread says more.
                for (int i = 0; i < 1024 && chunks.size() < limit; i += 7) {
                    int loc = (header[i * 4] & 0xFF) << 16 | (header[i * 4 + 1] & 0xFF) << 8 | header[i * 4 + 2] & 0xFF;
                    if (loc == 0) continue;
                    CompoundTag chunk = readChunk(raf, loc);
                    if (chunk != null && "minecraft:full".equals(chunk.getString("Status"))) chunks.add(chunk);
                }
            }
            if (chunks.size() >= limit) break;
        }
        return chunks;
    }

    /** How many entries the container's palette lists (the whole registry for a global
     *  one). 1.21.1 line: no {@code forEachInPalette} here; the palette is access-widened. */
    private static int paletteSize(net.minecraft.world.level.chunk.PalettedContainer<BlockState> states) {
        return states.data.palette().getSize();
    }

    private static CompoundTag readChunk(RandomAccessFile raf, int sectorOffset) throws IOException {
        long at = (long) sectorOffset * 4096;
        if (at + 5 > raf.length()) return null;
        raf.seek(at);
        int length = raf.readInt();
        if (length <= 1 || at + 4 + length > raf.length()) return null;
        int compression = raf.readByte() & 0xFF;
        byte[] data = new byte[length - 1];
        raf.readFully(data);
        try {
            byte[] nbt = switch (compression) {
                case 1 -> new GZIPInputStream(new ByteArrayInputStream(data)).readAllBytes();
                case 2 -> new InflaterInputStream(new ByteArrayInputStream(data)).readAllBytes();
                case 3 -> data;
                default -> null;   // external (.mcc) and LZ4 chunks are skipped
            };
            if (nbt == null) return null;
            try (var in = new DataInputStream(new ByteArrayInputStream(nbt))) {
                return NbtIo.read(in, NbtAccounter.unlimitedHeap());
            }
        } catch (IOException e) {
            return null;
        }
    }

    /** The real sections below the cutoff, by depth, and those with more than 16 palette
     *  entries of any depth; what the mask leaves alone goes into its own line. */
    private static List<Kind> realKinds(List<CompoundTag> chunks, XrayMaskFilter.MaskSet mask) {
        var byName = new LinkedHashMap<String, List<Input>>();
        for (String name : List.of("real, y -64..-1", "real, y 0..47", "real, y 48..63",
                "real, more than 16 palette entries", "real, not rebuilt (gate only)")) {
            byName.put(name, new ArrayList<>());
        }
        int[] replaced = new int[1];
        for (CompoundTag chunk : chunks) {
            for (var element : chunk.getList("sections", net.minecraft.nbt.Tag.TAG_COMPOUND)) {
                var sectionTag = (CompoundTag) element;
                int sectionY = sectionTag.contains("Y", net.minecraft.nbt.Tag.TAG_ANY_NUMERIC)
                        ? sectionTag.getInt("Y") : Integer.MIN_VALUE;
                if (sectionY < -4 || sectionY > 3) continue;
                var statesTag = sectionTag.get("block_states");
                if (statesTag == null) continue;
                var states = dev.vox.lss.testutil.TestPalettedContainers.blockStatesContainerCodec().parse(NbtOps.INSTANCE, statesTag).result().orElse(null);
                if (states == null) continue;
                var section = new LevelChunkSection(states, dev.vox.lss.testutil.TestPalettedContainers.createForBiomes(factory));
                var input = new Input(section, sectionY);
                var masked = XrayMaskFilter.mask(section, sectionY, mask, FallbackKind.OVERWORLD, factory, replaced);
                if (masked == section) {
                    byName.get("real, not rebuilt (gate only)").add(input);
                    continue;
                }
                byName.get(sectionY < 0 ? "real, y -64..-1" : sectionY < 3 ? "real, y 0..47" : "real, y 48..63").add(input);
                if (paletteSize(states) > 16) byName.get("real, more than 16 palette entries").add(input);
            }
        }
        var kinds = new ArrayList<Kind>();
        for (Map.Entry<String, List<Input>> entry : byName.entrySet()) {
            kinds.add(new Kind(entry.getKey(), mask, entry.getValue()));
        }
        return kinds;
    }

    // ---- sections built here ----

    private interface Shape {
        Input make(Terrain terrain);
    }

    private static List<Input> build(long seed, Shape shape) {
        var inputs = new ArrayList<Input>();
        for (int i = 0; i < SECTIONS_PER_KIND; i++) {
            inputs.add(shape.make(new Terrain(new Random(seed * 1_000_003L + i))));
        }
        return inputs;
    }

    /** A section's cells in storage order (y, then z, then x) and the strokes that fill them. */
    private static final class Terrain {
        private final BlockState[] cells = new BlockState[4096];
        private final Random random;

        Terrain(Random random) {
            this.random = random;
        }

        private static BlockState of(Block block) {
            return block.defaultBlockState();
        }

        private void fill(BlockState state) {
            Arrays.fill(this.cells, state);
        }

        private void put(int x, int y, int z, BlockState state, Predicate<BlockState> over) {
            if ((x | y | z) < 0 || x > 15 || y > 15 || z > 15) return;
            int i = y << 8 | z << 4 | x;
            if (over.test(this.cells[i])) this.cells[i] = state;
        }

        /** A round lump, as stone kinds and gravel come. */
        private void blob(BlockState state, double radius, Predicate<BlockState> over) {
            double cx = this.random.nextDouble() * 16, cy = this.random.nextDouble() * 16, cz = this.random.nextDouble() * 16;
            int r = (int) Math.ceil(radius);
            for (int y = (int) cy - r; y <= cy + r; y++) {
                for (int z = (int) cz - r; z <= cz + r; z++) {
                    for (int x = (int) cx - r; x <= cx + r; x++) {
                        double d = (x - cx) * (x - cx) + (y - cy) * (y - cy) + (z - cz) * (z - cz);
                        if (d <= radius * radius) put(x, y, z, state, over);
                    }
                }
            }
        }

        /** A walk that leaves a thread of cells, thickened to {@code radius}: an ore vein
         *  (radius about 1) or a cave tunnel (2 to 3). */
        private void walk(BlockState state, int steps, double radius, Predicate<BlockState> over) {
            double x = this.random.nextDouble() * 16, y = this.random.nextDouble() * 16, z = this.random.nextDouble() * 16;
            double dx = this.random.nextDouble() - 0.5, dy = (this.random.nextDouble() - 0.5) * 0.6, dz = this.random.nextDouble() - 0.5;
            int r = (int) Math.ceil(radius);
            for (int step = 0; step < steps; step++) {
                for (int oy = -r; oy <= r; oy++) {
                    for (int oz = -r; oz <= r; oz++) {
                        for (int ox = -r; ox <= r; ox++) {
                            if (ox * ox + oy * oy + oz * oz <= radius * radius) {
                                put((int) x + ox, (int) y + oy, (int) z + oz, state, over);
                            }
                        }
                    }
                }
                dx += (this.random.nextDouble() - 0.5) * 0.6;
                dy += (this.random.nextDouble() - 0.5) * 0.3;
                dz += (this.random.nextDouble() - 0.5) * 0.6;
                double length = Math.max(0.3, Math.sqrt(dx * dx + dy * dy + dz * dz));
                x += dx / length * 0.8;
                y += dy / length * 0.8;
                z += dz / length * 0.8;
            }
        }

        private void veins(Block ore, int most, int minSteps, int maxSteps, Predicate<BlockState> over) {
            int n = this.random.nextInt(most + 1);
            for (int i = 0; i < n; i++) {
                walk(of(ore), minSteps + this.random.nextInt(maxSteps - minSteps + 1), 0.9, over);
            }
        }

        private Input section(int sectionY) {
            var section = new LevelChunkSection(factory);
            for (int i = 0; i < 4096; i++) {
                section.setBlockState(i & 15, i >> 8, (i >> 4) & 15, this.cells[i], false);
            }
            return new Input(section, sectionY);
        }

        private void stone() {
            BlockState stone = of(Blocks.STONE);
            Predicate<BlockState> inStone = s -> s == stone;
            fill(stone);
            Block[] kinds = {Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE};
            for (int i = this.random.nextInt(3); i > 0; i--) {
                blob(of(kinds[this.random.nextInt(kinds.length)]), 3 + this.random.nextDouble() * 4, inStone);
            }
            if (this.random.nextInt(3) == 0) blob(of(Blocks.GRAVEL), 2 + this.random.nextDouble() * 2, inStone);
            if (this.random.nextInt(4) == 0) blob(of(Blocks.DIRT), 2 + this.random.nextDouble() * 2, inStone);
        }

        private void caves(BlockState air) {
            if (this.random.nextInt(5) < 3) walk(air, 20 + this.random.nextInt(25), 1.5 + this.random.nextDouble() * 1.5, s -> true);
        }

        static Input stoneWithOres(Terrain t) {
            t.stone();
            Predicate<BlockState> inStone = s -> s == of(Blocks.STONE);
            t.veins(Blocks.COAL_ORE, 3, 6, 17, inStone);
            t.veins(Blocks.IRON_ORE, 2, 4, 9, inStone);
            t.veins(Blocks.COPPER_ORE, 2, 6, 10, inStone);
            t.veins(Blocks.GOLD_ORE, 1, 4, 9, inStone);
            t.veins(Blocks.REDSTONE_ORE, 1, 4, 8, inStone);
            t.veins(Blocks.LAPIS_ORE, 1, 4, 7, inStone);
            // No section without an ore: this kind is about the rebuild.
            t.walk(of(Blocks.COAL_ORE), 8, 0.9, inStone);
            t.caves(of(Blocks.CAVE_AIR));
            if (t.random.nextInt(8) == 0) t.blob(of(Blocks.WATER), 2.5, s -> s.isAir());
            return t.section(t.random.nextInt(3));
        }

        static Input deepslateWithOres(Terrain t) {
            BlockState deepslate = of(Blocks.DEEPSLATE);
            Predicate<BlockState> inDeepslate = s -> s == deepslate;
            t.fill(deepslate);
            for (int i = t.random.nextInt(3); i > 0; i--) t.blob(of(Blocks.TUFF), 3 + t.random.nextDouble() * 3, inDeepslate);
            t.veins(Blocks.DEEPSLATE_IRON_ORE, 2, 4, 9, inDeepslate);
            t.veins(Blocks.DEEPSLATE_GOLD_ORE, 1, 4, 9, inDeepslate);
            t.veins(Blocks.DEEPSLATE_REDSTONE_ORE, 2, 4, 8, inDeepslate);
            t.veins(Blocks.DEEPSLATE_DIAMOND_ORE, 2, 3, 7, inDeepslate);
            t.veins(Blocks.DEEPSLATE_LAPIS_ORE, 1, 4, 7, inDeepslate);
            t.veins(Blocks.DEEPSLATE_COPPER_ORE, 1, 6, 10, inDeepslate);
            t.walk(of(Blocks.DEEPSLATE_REDSTONE_ORE), 6, 0.9, inDeepslate);
            t.caves(of(Blocks.CAVE_AIR));
            int sectionY = -4 + t.random.nextInt(4);
            if (sectionY == -4) {
                // Lava fills what the caves cut below y -54.
                for (int i = 0; i < 10 << 8; i++) {
                    if (t.cells[i].isAir()) t.cells[i] = of(Blocks.LAVA);
                }
            }
            return t.section(sectionY);
        }

        /** World y 48..63: stone under dirt and grass, a pond with sand and clay, plants. */
        static Input surface(Terrain t) {
            t.stone();
            Predicate<BlockState> inStone = s -> s == of(Blocks.STONE);
            t.veins(Blocks.COAL_ORE, 3, 6, 17, inStone);
            t.veins(Blocks.IRON_ORE, 1, 4, 9, inStone);
            t.veins(Blocks.COPPER_ORE, 2, 6, 10, inStone);
            t.walk(of(Blocks.COAL_ORE), 8, 0.9, inStone);
            double ax = t.random.nextDouble() * 6.28, az = t.random.nextDouble() * 6.28;
            int base = 9 + t.random.nextInt(4);
            BlockState leaves = of(Blocks.OAK_LEAVES);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int top = (int) Math.round(base + 2.5 * Math.sin(ax + x * 0.35) + 2.0 * Math.cos(az + z * 0.3));
                    top = Math.max(3, Math.min(15, top));
                    boolean underWater = top < 14;
                    for (int y = 0; y < 16; y++) {
                        int i = y << 8 | z << 4 | x;
                        if (y > top) {
                            t.cells[i] = underWater && y <= 14 ? of(Blocks.WATER) : of(Blocks.AIR);
                        } else if (y == top) {
                            t.cells[i] = !underWater ? of(Blocks.GRASS_BLOCK)
                                    : t.random.nextInt(5) == 0 ? of(Blocks.CLAY)
                                    : t.random.nextInt(3) == 0 ? of(Blocks.GRAVEL) : of(Blocks.SAND);
                        } else if (y >= top - 3) {
                            t.cells[i] = of(Blocks.DIRT);
                        }
                    }
                    if (!underWater && top < 15) {
                        int roll = t.random.nextInt(40);
                        BlockState plant = roll < 8 ? of(Blocks.SHORT_GRASS) : roll == 8 ? of(Blocks.DANDELION)
                                : roll == 9 ? of(Blocks.POPPY) : roll == 10 ? of(Blocks.FERN) : null;
                        if (plant != null) t.cells[(top + 1) << 8 | z << 4 | x] = plant;
                    }
                }
            }
            // A tree: the trunk, and leaves at several distances from it (one state each).
            int tx = 3 + t.random.nextInt(10), tz = 3 + t.random.nextInt(10);
            for (int y = 0; y < 16; y++) {
                int i = y << 8 | tz << 4 | tx;
                if (t.cells[i].isAir() || t.cells[i].is(Blocks.SHORT_GRASS)) t.cells[i] = of(Blocks.OAK_LOG);
            }
            for (int y = 13; y < 16; y++) {
                for (int dz = -2; dz <= 2; dz++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        int distance = Math.max(1, Math.abs(dx) + Math.abs(dz));
                        t.put(tx + dx, y, tz + dz, leaves.setValue(BlockStateProperties.DISTANCE, Math.min(7, distance)),
                                s -> s.isAir());
                    }
                }
            }
            return t.section(3);
        }

        private static List<BlockState> statesOf(Block... blocks) {
            var states = new ArrayList<BlockState>();
            for (Block block : blocks) states.addAll(block.getStateDefinition().getPossibleStates());
            return states;
        }

        private void scatterRuns(List<BlockState> pool, int distinct, int runs) {
            var chosen = new ArrayList<BlockState>();
            for (int i = 0; i < distinct; i++) chosen.add(pool.get(this.random.nextInt(pool.size())));
            for (int i = 0; i < runs; i++) {
                // Built things come in rows: a stair run, a fence line, a wall.
                BlockState state = chosen.get(this.random.nextInt(chosen.size()));
                int x = this.random.nextInt(16), y = this.random.nextInt(16), z = this.random.nextInt(16);
                int length = 1 + this.random.nextInt(6);
                boolean alongX = this.random.nextBoolean();
                for (int k = 0; k < length; k++) put(alongX ? x + k : x, y, alongX ? z : z + k, state, s -> true);
            }
        }

        /** A base dug into stone: rooms, floors, and some 150 block states of furniture. */
        static Input builtUp(Terrain t) {
            t.stone();
            Predicate<BlockState> inStone = s -> s == of(Blocks.STONE);
            t.veins(Blocks.COAL_ORE, 2, 6, 17, inStone);
            t.veins(Blocks.IRON_ORE, 2, 4, 9, inStone);
            for (int room = 0; room < 3; room++) {
                int x0 = t.random.nextInt(9), y0 = t.random.nextInt(11), z0 = t.random.nextInt(9);
                int w = 4 + t.random.nextInt(4), h = 3 + t.random.nextInt(2), d = 4 + t.random.nextInt(4);
                BlockState floor = of(room == 0 ? Blocks.OAK_PLANKS : room == 1 ? Blocks.SPRUCE_PLANKS : Blocks.STONE_BRICKS);
                for (int y = y0; y < y0 + h; y++) {
                    for (int z = z0; z < z0 + d; z++) {
                        for (int x = x0; x < x0 + w; x++) t.put(x, y, z, y == y0 ? floor : of(Blocks.AIR), s -> true);
                    }
                }
            }
            t.scatterRuns(statesOf(Blocks.OAK_STAIRS, Blocks.COBBLESTONE_STAIRS, Blocks.OAK_FENCE, Blocks.REDSTONE_WIRE,
                    Blocks.CHEST, Blocks.FURNACE, Blocks.OAK_DOOR, Blocks.OAK_TRAPDOOR, Blocks.RAIL, Blocks.WALL_TORCH,
                    Blocks.OAK_SLAB, Blocks.LADDER, Blocks.COBBLESTONE_WALL, Blocks.HOPPER), 170, 260);
            return t.section(t.random.nextInt(3));
        }

        static Input veryManyStates(Terrain t) {
            t.stone();
            t.veins(Blocks.COAL_ORE, 2, 6, 17, s -> s == of(Blocks.STONE));
            t.scatterRuns(statesOf(Blocks.REDSTONE_WIRE, Blocks.NOTE_BLOCK, Blocks.OAK_STAIRS, Blocks.CHEST), 500, 700);
            return t.section(t.random.nextInt(3));
        }

        /** Ores that were there and were mined: the palette still lists them. */
        static Input minedOut(Terrain t) {
            Input input = stoneWithOres(t);
            var section = input.section();
            var hidden = XrayMaskFilter.MaskSet.resolve(ServerConfigBase.defaultXrayHiddenBlocks(), 64);
            for (int i = 0; i < 4096; i++) {
                if (hidden.contains(section.getBlockState(i & 15, i >> 8, (i >> 4) & 15))) {
                    section.setBlockState(i & 15, i >> 8, (i >> 4) & 15, of(Blocks.AIR), false);
                }
            }
            return input;
        }

        static Input plainStone(Terrain t) {
            t.stone();
            t.caves(of(Blocks.CAVE_AIR));
            return t.section(t.random.nextInt(3));
        }
    }
}
