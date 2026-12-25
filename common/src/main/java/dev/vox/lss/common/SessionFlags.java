package dev.vox.lss.common;

/**
 * The one helper that computes a SessionConfig's {@code sessionFlags} (far players on maps,
 * plan §3.2): the map-ingestion deny bit and the far-player map-marker bits for one session, and
 * the "not here" reason a disabled answer adds. Every send site on both server cores passes the
 * int this returns, so no site can drop a bit (the census in {@code MapPolicyWiringContractTest}
 * pins it).
 *
 * <p>The field exists only for a session that declared {@link LSSConstants#CAPABILITY_MAP_POLICY}
 * ({@link LSSConstants#SESSION_FLAGS_ABSENT} otherwise: a 0.10 to 0.18 client hard-kicks on a
 * trailing byte); the encoders additionally require a version-20 frame.
 */
public final class SessionFlags {
    private SessionFlags() {}

    /** The marker bits {@code far_players.map_markers} asks for: none for {@code "off"} (and any
     *  value this version does not know), the World Map bit for {@code "world_map"}, both for
     *  {@code "all"}. */
    public static int markerBits(String mapMarkers) {
        if (mapMarkers == null) return 0;
        return switch (mapMarkers) {
            case "world_map" -> LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP;
            case "all" -> LSSConstants.SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;
            default -> 0;
        };
    }

    /**
     * The markers the server actually offers (implementation review fold): none while
     * {@code far_players.mode} is {@code "off"}, because no far player is sent and no marker could
     * show; otherwise {@code far_players.map_markers}. This is what every send site passes and
     * what the reload compares, so a reload that only switches the mode to or from "off" tells
     * the sessions too.
     *
     * @param farPlayersMode the YAML mode ({@code off}, {@code opt_in}, {@code on},
     *                       {@code required}) or the core's spelling ({@code opt-in})
     */
    public static String effectiveMapMarkers(String farPlayersMode, String mapMarkers) {
        return "off".equals(farPlayersMode) || mapMarkers == null ? "off" : mapMarkers;
    }

    /**
     * The flags for one session, before the answer's reason is added.
     *
     * @param sessionCapabilities the session's own capabilities
     * @param denyMapIngestion    the per-player map-ingestion decision at send time
     * @param mapMarkers          {@code far_players.map_markers} at send time
     */
    public static int of(int sessionCapabilities, boolean denyMapIngestion, String mapMarkers) {
        if ((sessionCapabilities & LSSConstants.CAPABILITY_MAP_POLICY) == 0) {
            return LSSConstants.SESSION_FLAGS_ABSENT;
        }
        return (denyMapIngestion ? LSSConstants.SESSION_FLAG_DENY_MAP_INGESTION : 0) | markerBits(mapMarkers);
    }

    /**
     * The flags an answer carries: unchanged for an enabled answer or a frame without the field;
     * on {@code enabled=false}, the one reason bit is added, and the marker bits survive only when
     * the reason is {@link LSSConstants#SESSION_FLAG_OFF_WORLD} — the one disabled answer whose
     * session keeps its far players (a registered session in a world whose distance is 0). Every
     * other disabled answer (the service switched off, a revocation, a refusal) ends the
     * session's far players, so it carries no marker bits.
     */
    public static int answer(int sessionFlags, boolean enabled, int offReason) {
        if (enabled || sessionFlags < 0) return sessionFlags;
        int reason = offReason & LSSConstants.SESSION_FLAG_OFF_REASONS;
        int flags = sessionFlags | reason;
        if (reason != LSSConstants.SESSION_FLAG_OFF_WORLD) flags &= ~LSSConstants.SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;
        return flags;
    }

    /** Whether {@code sessionFlags} (present) carries the map-ingestion deny bit. */
    public static boolean denies(int sessionFlags) {
        return sessionFlags >= 0 && (sessionFlags & LSSConstants.SESSION_FLAG_DENY_MAP_INGESTION) != 0;
    }

    /** The bits a session's state follows: everything but the per-answer reason (the memo and the
     *  client's flags-only fast path compare these). */
    public static int withoutReasons(int sessionFlags) {
        return sessionFlags < 0 ? sessionFlags : sessionFlags & ~LSSConstants.SESSION_FLAG_OFF_REASONS;
    }
}
