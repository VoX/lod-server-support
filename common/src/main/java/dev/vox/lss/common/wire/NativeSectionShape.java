package dev.vox.lss.common.wire;

/**
 * The NATIVE section-header shape descriptor (V-2/S1, version-port-isolation-plan.md §3):
 * the per-MC-line facts of the native section layout as first-class values, so a support
 * port edits THIS file instead of flavoring the cursor, both NBT serializers, and the
 * three relationship-pinning tests (the recorded ~134-line churn on the 1.21.11 port).
 *
 * <p>Four independent fields (the plan-review MAJOR said two; the V-2 execution
 * review added the cursor's line-level fold, and the 1.21.1 port found the long-array
 * prefix axis — one value cannot express the recorded flavor):
 * <ul>
 *   <li>{@link #NATIVE_COUNT_SHORTS} — LINE-level, consumed by the cursor's parse+emit:
 *       how many count shorts the native section header carries after sectionY.</li>
 *   <li>{@link #NATIVE_LONG_ARRAY_PREFIXED} — LINE-level, consumed by the cursor's
 *       parse+emit: whether the native container long array carries a VarInt length
 *       prefix (1.21.1's vanilla {@code writeLongArray}) or bare words (26.x,
 *       1.21.11).</li>
 *   <li>{@link #foldedCountForNativeHeader} — LINE-level, the cursor emit's one-short
 *       value (client-side vanilla semantics; recorded 1.21.11: the sum).</li>
 *   <li>the family folds ({@link #foldedCountFabricFamily}/{@link #foldedCountPaperFamily})
 *       — PER-PLATFORM-FAMILY, consumed by each serializer's header sites: what VALUE a
 *       one-short header carries. On 1.21.11 Fabric's vanilla recalc writes
 *       {@code nonEmpty + fluid} while Paper's (Moonrise) recalc writes {@code nonEmpty}
 *       alone — same line, different fold.</li>
 * </ul>
 *
 * <p><b>Scope hygiene (pinned by {@code NativeSectionShapeTest}):</b> this descriptor
 * carries NATIVE fields ONLY. The V20 layout is line-invariant wire spec — its two-short
 * count header and {@code V20_BLOCK_MAX_BITS}/{@code V20_BIOME_MAX_BITS} must NEVER
 * derive from here: a per-line edit there forks the never-tiered wire silently, and both
 * ends of that line would agree with each other.
 */
public final class NativeSectionShape {
    private NativeSectionShape() {}

    /**
     * Count shorts in the NATIVE section header after the sectionY byte. 26.x = 2
     * ({@code nonEmptyBlockCount}, {@code fluidCount} — the split pair vanilla's
     * {@code LevelChunkSection.write} emits); 1.21.x = 1. The cursor reads/writes the
     * second short only when this is 2 (V20 always carries both — wire spec).
     */
    public static final int NATIVE_COUNT_SHORTS = 2;

    /**
     * Fourth LINE-level field (found at the 1.21.1 port, back-flowed per the T3 rule):
     * whether the NATIVE container long array is VarInt-length-prefixed. 1.21.1's
     * vanilla {@code PalettedContainer$Data.write} uses {@code writeLongArray} (prefix,
     * empty array included — javap-verified there); 26.x and 1.21.11 write the words
     * bare. V20 is prefix-free on every line (wire spec — never derive this there).
     * Consumed by the cursor's NATIVE parse+emit; the branches are dead code while
     * this is false, kept so a port flips the constant instead of re-flavoring the
     * cursor.
     */
    public static final boolean NATIVE_LONG_ARRAY_PREFIXED = false;

    /**
     * The LINE-level fold the CURSOR's one-short NATIVE emit writes (V-2 review
     * MAJOR-1: this is a third, line-level field — the recorded 1.21.11 cursor sums
     * {@code nonEmpty + fluid} for BOTH families' v20→native egress, because the
     * consumer of cursor-emitted native bytes is always a CLIENT of that line and
     * client semantics are vanilla's count rule; the per-family folds below model the
     * serializers' own disk paths and merely COINCIDE with this on 1.21.11's fabric
     * side). Unreachable while {@link #NATIVE_COUNT_SHORTS} is 2.
     */
    public static int foldedCountForNativeHeader(int nonEmpty, int fluid) {
        throw new IllegalStateException(
                "no single-short fold on a " + NATIVE_COUNT_SHORTS + "-short line");
    }

    /**
     * The value a ONE-short native header carries in the FABRIC family (vanilla's own
     * recalc semantics on that line). Unreachable while {@link #NATIVE_COUNT_SHORTS}
     * is 2 — a 1-short line replaces the body with its recorded fold (1.21.11:
     * {@code nonEmpty + fluid}); reaching it on a two-short line is a caller bug.
     */
    public static int foldedCountFabricFamily(int nonEmpty, int fluid) {
        throw new IllegalStateException(
                "no single-short fold on a " + NATIVE_COUNT_SHORTS + "-short line");
    }

    /**
     * The PAPER-family twin of {@link #foldedCountFabricFamily} (1.21.11: Moonrise's
     * recalc writes {@code nonEmpty} alone). Same unreachability rule.
     */
    public static int foldedCountPaperFamily(int nonEmpty, int fluid) {
        throw new IllegalStateException(
                "no single-short fold on a " + NATIVE_COUNT_SHORTS + "-short line");
    }

    /**
     * True when the two platform families produce identical native count headers — the
     * cross-module corpus parity's strict-vs-normalized flip key: strict byte identity
     * between the fabric and paper goldens holds only while the families agree (26.x:
     * trivially, both write the pair verbatim; 1.21.11: they diverge and the parity
     * compares count-normalized bodies instead).
     */
    public static boolean familiesFoldIdentically() {
        return NATIVE_COUNT_SHORTS == 2;
    }

    /**
     * Fifth LINE-level field (the 26.4 line plan §3.1): how many biome entries a NATIVE
     * section carries. 64 up to 26.3 (one per 4x4x4 cell); 4096 from 26.4 (one per
     * block: vanilla's {@code Strategy.createForBiomes} went from 2 to 4 bits an axis,
     * and {@code LevelChunkSection.write} carries that container). Consumed by the
     * cursor's NATIVE parse+emit, by both translators (v20 keeps 64 on every line, so
     * 4096 are reduced on the way in and 64 expanded on the way out) and by both NBT
     * serializers. Change it together with {@link #NATIVE_BIOME_PALETTE_MAX_BITS}:
     * {@link BiomeShape} refuses a pair vanilla never had.
     */
    // 26.4 LINE VALUE: one biome per block (javap: PalettedContainerFactory's biome strategy is
    // Strategy.createForBiomes at 4 bits an axis; createForNoiseBiomes is the old 2-bit shape).
    public static final int NATIVE_BIOME_ENTRIES = 4096;

    /**
     * The widest INDEXED native biome container; a wider one holds registry ids
     * directly. 3 with 64 entries (up to 26.3), 8 with 4096 (26.4: linear up to 4
     * bits, hashmap from 5 to 8).
     */
    // 26.4 LINE VALUE: indexed up to 8 bits (linear to 4, hashmap from 5 to 8), global above.
    public static final int NATIVE_BIOME_PALETTE_MAX_BITS = 8;

    /** The two fields above as the one argument the cursor and the translators take.
     *  Their overloads without it use this, so a line's code never names a shape. */
    public static final BiomeShape NATIVE_BIOMES =
            new BiomeShape(NATIVE_BIOME_ENTRIES, NATIVE_BIOME_PALETTE_MAX_BITS);

    /**
     * LINE-level, and no part of the section layout (it is kept here because this is
     * the file a port edits): the root key under which THIS line's Minecraft saves a
     * chunk's status. {@code Status} up to 26.3; {@code status} from 26.4, whose chunk
     * fix renames it. Both NBT serializers read this key first and
     * {@link #CHUNK_STATUS_KEY_OTHER} only where it is absent, and the selective root
     * parse keeps both. The line's own key comes first so that a chunk this line's game
     * wrote is judged by the key the game itself reads: on a line that never writes the
     * other spelling, a root string of that name is somebody else's, and must not make a
     * finished chunk look unfinished.
     */
    // 26.4 LINE VALUE: this line's game writes and reads "status" (MoveNoiseBiomesFix renames it).
    public static final String CHUNK_STATUS_KEY = "status";

    /**
     * The status key of the lines on the other side of the 26.4 rename: read only where
     * {@link #CHUNK_STATUS_KEY} is absent. Region files are read without the DataFixer,
     * so a world holds chunks of whichever version saved them last.
     */
    // 26.4 LINE VALUE: a chunk no 26.4 game has touched yet (a world opened without
    // --forceUpgrade) still says "Status".
    public static final String CHUNK_STATUS_KEY_OTHER = "Status";
}
