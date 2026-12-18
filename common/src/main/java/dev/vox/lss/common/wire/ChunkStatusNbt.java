package dev.vox.lss.common.wire;

import java.util.List;

/**
 * What the root of a SAVED chunk says about its terrain, beyond the plain
 * {@code minecraft:full}: the one other state in which a chunk on disk is finished
 * terrain.
 *
 * <p><b>The state.</b> Minecraft 26.4 holds a section's biomes per block and computes
 * them in a generation step of their own. Its chunk fix ({@code MoveNoiseBiomesFix})
 * therefore takes every chunk that was past that step back to it. Read from a world that
 * a 26.4 server upgraded with {@code --forceUpgrade} (2026-12-18; the fixture and how it
 * was made: {@code upgraded-chunks/README.md} in the fabric test resources), a chunk
 * that was {@code Status: minecraft:full} becomes:
 * <pre>
 *   status: "minecraft:noise_biomes"
 *   retrogen: { target_status: "minecraft:full", statuses_to_rerun: ["minecraft:biomes"] }
 *   sections[i]: { Y, block_states, noise_biomes, SkyLight?, BlockLight? }   (no "biomes")
 * </pre>
 * Its blocks, its light and {@code isLightOn} are untouched, byte for byte; the old
 * {@code biomes} tag (64 entries, one per 4x4x4 cell) is the new {@code noise_biomes}
 * tag, also byte for byte. {@code --forceUpgrade} and "Optimize World" write this for
 * every chunk of the world. The game turns such a chunk back into
 * {@code status: minecraft:full} with per-block {@code biomes} the first time it loads
 * it, and until then nothing on disk says {@code full}.
 *
 * <p>The serializers read region files without the game, so to them such a chunk was
 * "not finished": every chunk of an upgraded world would have gone to generation.
 * {@link #finishedAwaitingBiomes} names the state exactly as the fix writes it and
 * nothing wider; a chunk in it is served, with its biomes read from
 * {@link #SECTION_NOISE_BIOMES_KEY}.
 *
 * <p><b>Why not the {@code biomes} tag.</b> A chunk that the game loaded and saved again
 * while still at this status carries BOTH tags in every section: {@code noise_biomes}
 * with the real biomes and {@code biomes} as a placeholder (one entry,
 * {@code minecraft:plains}; seen in the same world). At this status {@code biomes} is
 * never the terrain's biomes.
 *
 * <p><b>A no-op where the state does not exist.</b> No Minecraft before 26.4 writes the
 * status {@code minecraft:noise_biomes} or a root {@code retrogen}, and none can open a
 * world 26.4 saved, so on those lines the question is never answered with yes.
 */
public final class ChunkStatusNbt {
    private ChunkStatusNbt() {}

    /** The status of a finished chunk. */
    public static final String FULL = "minecraft:full";

    /** The status 26.4's chunk fix takes a chunk back to (its biomes not computed yet). */
    public static final String NOISE_BIOMES = "minecraft:noise_biomes";

    /** The one generation step 26.4's chunk fix asks to run again. */
    public static final String BIOMES_STEP = "minecraft:biomes";

    /** Root compound of a chunk whose generation is partly repeated (26.4; it also
     *  replaces the {@code below_zero_retrogen} of worlds from before 1.18). */
    public static final String RETROGEN_KEY = "retrogen";
    public static final String RETROGEN_TARGET_KEY = "target_status";
    public static final String RETROGEN_RERUN_KEY = "statuses_to_rerun";
    public static final String RETROGEN_BELOW_ZERO_KEY = "has_below_zero_retrogen";

    /** A section's biomes as the game last computed them for a finished chunk. */
    public static final String SECTION_BIOMES_KEY = "biomes";

    /** A section's biomes per 4x4x4 cell, where 26.4's chunk fix moved them. */
    public static final String SECTION_NOISE_BIOMES_KEY = "noise_biomes";

    /**
     * True for a chunk that was finished before Minecraft 26.4 upgraded it and that
     * waits only for 26.4 to compute its per-block biomes: its terrain is complete and
     * may be served from disk.
     *
     * <p>Exactly what the fix writes, so that nothing else is taken for finished:
     * <ul>
     *   <li>the status is {@link #NOISE_BIOMES};</li>
     *   <li>the chunk has a {@code retrogen} entry whose {@code target_status} is
     *       {@link #FULL} (a chunk that was at {@code terrain} or
     *       {@code initialize_light} has that as its target and is not finished);</li>
     *   <li>its {@code statuses_to_rerun} names {@link #BIOMES_STEP} and nothing else
     *       (a list that asks for any other step, or an entry that is no string, means
     *       blocks are still to be generated; no list at all is not what the fix
     *       writes);</li>
     *   <li>it is not a chunk from before 1.18 that still needs its blocks below Y=0
     *       ({@code has_below_zero_retrogen}).</li>
     * </ul>
     *
     * @param status           the chunk's status string, or null
     * @param retrogenTarget   {@code retrogen.target_status}, or null where there is no
     *                         {@code retrogen} entry or it names no target
     * @param belowZeroRetrogen {@code retrogen.has_below_zero_retrogen}
     * @param statusesToRerun  {@code retrogen.statuses_to_rerun} as strings (null for an
     *                         entry that is not a string), or null where the list is
     *                         absent
     */
    public static boolean finishedAwaitingBiomes(String status, String retrogenTarget,
                                                 boolean belowZeroRetrogen,
                                                 List<String> statusesToRerun) {
        if (!NOISE_BIOMES.equals(status) || !FULL.equals(retrogenTarget) || belowZeroRetrogen) {
            return false;
        }
        if (statusesToRerun == null || statusesToRerun.isEmpty()) {
            return false;
        }
        for (String step : statusesToRerun) {
            if (!BIOMES_STEP.equals(step)) {
                return false;
            }
        }
        return true;
    }
}
