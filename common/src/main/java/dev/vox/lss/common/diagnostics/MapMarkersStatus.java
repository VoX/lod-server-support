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
    /** Every installed Xaero map failed to bind (an unsupported version). */
    UNSUPPORTED,
    /** {@code far_players.show_on_maps} is off. */
    OFF_IN_SETTINGS,
    /** No LOD session: receiving is off, or nothing (Voxy or Map Ingestion) takes the terrain. */
    NEEDS_LOD,
    /** The server allows no marker (or is older than 0.26, or has no LSS). */
    NOT_ON_SERVER,
    /** The server allows the World Map only, and only the Minimap can show markers here. */
    WORLD_MAP_ONLY,
    SHOWN_WORLD_MAP,
    SHOWN_MINIMAP,
    SHOWN_BOTH;

    /** One Xaero map's state on this client. */
    public enum Half {
        ABSENT,
        /** Installed; registers on a coming client tick. */
        PENDING,
        READY,
        FAILED;

        boolean usable() { return this == PENDING || this == READY; }
    }

    /**
     * @param lodSession receiving is on and something takes the terrain (the far-player feed
     *                   rides the LOD session: no handshake is sent without it)
     * @param serverBits the connection's {@code SESSION_FLAG_FAR_PLAYER_*} bits
     */
    public static MapMarkersStatus of(boolean connected, Half worldMap, Half minimap,
                                      boolean showOnMaps, boolean lodSession, int serverBits) {
        if (worldMap == Half.ABSENT && minimap == Half.ABSENT) return NO_XAERO;
        if (!worldMap.usable() && !minimap.usable()) return UNSUPPORTED;
        if (!showOnMaps) return OFF_IN_SETTINGS;
        if (!connected) return NOT_CONNECTED;
        if (!lodSession) return NEEDS_LOD;
        boolean worldMapOn = worldMap.usable() && (serverBits & LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP) != 0;
        boolean minimapOn = minimap.usable() && (serverBits & LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP) != 0;
        if (worldMapOn && minimapOn) return SHOWN_BOTH;
        if (worldMapOn) return SHOWN_WORLD_MAP;
        if (minimapOn) return SHOWN_MINIMAP;
        if ((serverBits & LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP) != 0) return WORLD_MAP_ONLY;
        return NOT_ON_SERVER;
    }
}
