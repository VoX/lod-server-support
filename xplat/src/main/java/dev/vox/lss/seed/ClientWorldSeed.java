package dev.vox.lss.seed;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.config.LSSClientConfig;
import net.minecraft.client.Minecraft;

import java.util.OptionalLong;

/**
 * The world axis's Minecraft-facing half: build a {@link WorldSubKey.Context} out of
 * the live client. Deliberately thin — every DECISION lives in {@link WorldSubKey},
 * which is pure and unit-tested; this class only reads, and is exercised in-game.
 *
 * <p>Called at every manager build AND at every dimension/cache-phase entry (plan
 * §2.1's fresh-per-derive rule): per-world seeds are real — the respawn packet carries
 * one per destination world — and 26.2 re-sends spawn info through the config state on
 * a proxy backend switch, so each derive point reads whatever seed the CURRENT level
 * carries rather than keeping a stale one. {@code Minecraft.level} is non-null at every
 * real derive point (the session config arrives long after the level exists; a
 * dimension entry IS a level).
 *
 * <p>No timing hazard, no state: an unreadable read is the caller's carry-forward
 * question ({@link WorldSubKey#carryForward}), never latched here.
 */
public final class ClientWorldSeed {

    private ClientWorldSeed() {
    }

    /** The live context, with the {@code useWorldSubBuckets} switch folded in. */
    public static WorldSubKey.Context context() {
        return context(LSSClientConfig.CONFIG.useWorldSubBuckets());
    }

    /** Seam for the switch (config-independent tests). */
    public static WorldSubKey.Context context(boolean subBucketsEnabled) {
        var mc = Minecraft.getInstance();
        var serverData = mc.getCurrentServer();
        boolean singleplayer = mc.getSingleplayerServer() != null;
        // The world axis's remote-eligibility: every shape that is NOT a single-player
        // world qualifies — the direct remote test (serverData with an ip), and BOTH
        // "unknown" flavors (no serverData at all, and serverData with a null ip; the
        // glue buckets both as `unknown`, and stock Voxy splits its UNKNOWN twin by
        // world id, so LSS must not go coarser there — plan §2.3). Single-player worlds
        // (which have seeds) are excluded here AND by the predicate's own term; a stale
        // currentServer surviving into single-player is likewise killed by that term.
        boolean remote = (serverData != null && serverData.ip != null) || !singleplayer;
        boolean realm = serverData != null && serverData.isRealm();
        OptionalLong seed = readBiomeZoomSeed(mc, subBucketsEnabled);
        return new WorldSubKey.Context(subBucketsEnabled, remote, realm, singleplayer,
                seed.isPresent(), seed.orElse(0L));
    }

    /**
     * LINE FLAVOR (26.4): there is no seed to read. Minecraft 26.4 no longer tells the
     * client the world's hashed seed: {@code CommonPlayerSpawnInfo} lost {@code seed}, a
     * {@code ClientLevel} has no {@code BiomeManager} and {@code Level.getBiomeManager()}
     * is gone (javap, 26.4). Up to 26.3 this read {@code BiomeManager.biomeZoomSeed}
     * through an accessor mixin, which this line does not carry.
     *
     * <p>Empty means "we could not read it", as it always did, so every caller keeps the
     * path it already has for that: client caches use the bare address bucket
     * ({@link WorldSubKey}), and Distant Horizons receipts are off (26.4 line plan 3.4,
     * with what that costs: a returning player downloads their radius once more after
     * the server moves to 26.4, and worlds behind one proxy address share a bucket).
     * {@code SeedAccessorContractTest} holds this to the game: it is red on the day a
     * 26.4.x client is told a seed again.
     *
     * <p>{@code diagnose} keeps "switch off = zero behaviour change" true of the LOG as
     * well as the key.
     */
    private static OptionalLong readBiomeZoomSeed(Minecraft mc, boolean diagnose) {
        if (diagnose && mc.level != null && !SEED_ABSENCE_LOGGED) {
            SEED_ABSENCE_LOGGED = true;
            LSSLogger.debug("no world seed on this Minecraft — keeping the bare address bucket");
        }
        return OptionalLong.empty();
    }

    /** One debug line a client run, not one per derive point. */
    private static volatile boolean SEED_ABSENCE_LOGGED;
}
