package dev.vox.lss.common.diagnostics;

import dev.vox.lss.common.LSSConstants;

/**
 * Why far players are, or are not, on this player's Xaero maps (far players on maps plan §3.7):
 * the {@code /lss status} "Map markers:" line. One answer, the first cause that applies, and
 * never more than the client knows: a server older than 0.26 and a server that left the setting
 * off look the same on the wire, so both are {@link #NOT_ON_SERVER}.
 */
public enum MapMarkersStatus {
    NOT_CONNECTED,
    /** Neither Xaero's World Map nor its Minimap is installed. */
    NO_XAERO,
    /** An installed Xaero map has not registered yet and none has (implementation review fold). */
    WAITING,
    /** Every installed Xaero map failed to bind (an unsupported version). */
    UNSUPPORTED,
    /** {@code far_players.show_on_maps} is off. */
    OFF_IN_SETTINGS,
    /** No LOD session: receiving is off, or nothing (Voxy or Map Ingestion) takes the terrain. */
    NEEDS_LOD,
    /** The server refused or revoked this session (a disabled answer for any reason but "this
     *  world is off", or a revocation it keeps private): no far players, so no markers. */
    NOT_AVAILABLE,
    /** The server allows no marker (or is older than 0.26, or has no LSS). */
    NOT_ON_SERVER,
    /** The server allows the World Map only, and only the Minimap can show markers here. */
    WORLD_MAP_ONLY,
    /** On for a map: the client registered with it and the server allows it. Not a claim that a
     *  marker is drawn: Xaero needs a tab-list entry and its own options on, and the roster may be
     *  empty. */
    ON_WORLD_MAP,
    ON_MINIMAP,
    ON_BOTH;

    /** One Xaero map's state on this client. */
    public enum Half {
        ABSENT,
        /** Installed; registers on a coming client tick. */
        PENDING,
        READY,
        FAILED
    }

    /**
     * @param lodSession this connection has an LOD session, see {@link #lodSession}
     * @param refused    the server's answer is disabled for a reason other than "this world is
     *                   off" (or a revocation with no reason given)
     * @param serverBits the connection's {@code SESSION_FLAG_FAR_PLAYER_*} bits
     */
    public static MapMarkersStatus of(boolean connected, Half worldMap, Half minimap,
                                      boolean showOnMaps, boolean lodSession, boolean refused,
                                      int serverBits) {
        if (worldMap == Half.ABSENT && minimap == Half.ABSENT) return NO_XAERO;
        boolean worldMapReady = worldMap == Half.READY, minimapReady = minimap == Half.READY;
        boolean anyPending = worldMap == Half.PENDING || minimap == Half.PENDING;
        if (!worldMapReady && !minimapReady && !anyPending) return UNSUPPORTED;
        // The player's own switch and the connection outrank a map that is still starting.
        if (!showOnMaps) return OFF_IN_SETTINGS;
        if (!connected) return NOT_CONNECTED;
        if (!worldMapReady && !minimapReady) return WAITING;
        if (!lodSession) return NEEDS_LOD;
        if (refused) return NOT_AVAILABLE;
        boolean worldMapOn = worldMapReady && (serverBits & LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP) != 0;
        boolean minimapOn = minimapReady && (serverBits & LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP) != 0;
        if (worldMapOn && minimapOn) return ON_BOTH;
        if (worldMapOn) return ON_WORLD_MAP;
        if (minimapOn) return ON_MINIMAP;
        if ((serverBits & LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP) != 0) return WORLD_MAP_ONLY;
        return NOT_ON_SERVER;
    }

    /**
     * Whether the connection has the LOD session the far-player feed rides on: the server
     * answered it (turning reception off later keeps the session and its far players, so the
     * markers stay; release review 0.26.0), or, before an answer, receiving is on and something
     * (Voxy or Map Ingestion) takes the terrain, without which no handshake is sent.
     */
    public static boolean lodSession(boolean answered, boolean receiving, boolean hasConsumers) {
        return answered || (receiving && hasConsumers);
    }

    /** Whether a session answer counts as refused for {@link #of}: answered, disabled, and the
     *  reason is not "this world is off". */
    public static boolean refused(boolean answered, boolean serverEnabled, int serverOffReason) {
        return answered && !serverEnabled && serverOffReason != LSSConstants.SESSION_FLAG_OFF_WORLD;
    }
}
