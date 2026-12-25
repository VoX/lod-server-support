package dev.vox.lss.config.menu;

import dev.vox.lss.config.LSSClientConfig;
import dev.vox.lss.networking.client.FarPlayerRenderer;
import dev.vox.lss.platform.LoaderServices;

/**
 * The environment facts the options catalog's CONDITIONAL surfaces read at page-build
 * time (sodium-options-page-generations-plan.md D1): the booleans behind the
 * conditional tooltips ({@link Tooltip.Condition}) and the hidden options
 * ({@link Visibility}). Computed ONCE per page build by {@link #current()} — every
 * renderer resolves the same facts the same way, so a legacy-Sodium page and a modern
 * one never disagree about which tooltip the user sees.
 *
 * Modern tooltips resolve the governor state when displayed; legacy pages resolve
 * it when opened. Neither path activates a saved draft.
 *
 * <p>A plain record so tests enumerate every combination (the lang-key completeness
 * pin walks {@link Tooltip#keys()} instead, but the resolve tests flip these).
 *
 * @param governorOn               {@code enableAdaptiveTransferRate} — the join-slow-start
 *                                 toggle is inert without it (its tooltip says so)
 * @param mapModSupported          a supported map mod is installed (Xaero's World Map, or a
 *                                 JourneyMap build whose internals resolved) — the map
 *                                 ingestion toggle is inert without one (its tooltip says so)
 * @param farPlayerRenderAvailable this loader's tree renders far players
 *                                 ({@link FarPlayerRenderer#RENDER_AVAILABLE} — true on both
 *                                 loaders on this line since v0.14.0; where a loader/line's
 *                                 render path is a stub it is false and the renderer-only
 *                                 options hide; "Share My Position" is the prefs carrier and
 *                                 always shows)
 * @param mapIngestionServerBlocked the connected server asks clients not to write LOD
 *                                 terrain into map mods (map-policy plan A4) — the map
 *                                 ingestion tooltip says "Turned off by this server"
 * @param mapMarkerAnswer          the connected server's far-player map-marker answer (far
 *                                 players on maps plan §5) — the Show Far Players on Maps and
 *                                 Share My Position tooltips state it
 * @param xaeroMapInstalled        Xaero's World Map or Minimap is installed (the Show Far Players
 *                                 on Maps tooltip says it needs one otherwise)
 */
public record MenuContext(boolean governorOn, boolean mapModSupported,
                          boolean farPlayerRenderAvailable, boolean nativeTerrain,
                          boolean mapIngestionServerBlocked, MapMarkerAnswer mapMarkerAnswer,
                          boolean xaeroMapInstalled) {

    /** What the connected server answered about far players on maps. */
    public enum MapMarkerAnswer {
        /** No session answer to read (not connected, or no answer yet). */
        NONE,
        /** The server refused or revoked this session (a disabled answer for any reason but
         *  "this world is off"): no far players here, so no markers, whatever the setting says
         *  (the same rule as {@code MapMarkersStatus.refused}). */
        REFUSED,
        /** The server allows no marker (or predates 0.26). */
        NOT_ON_SERVER,
        WORLD_MAP_ONLY,
        WORLD_MAP_AND_MINIMAP;

        /** From a session answer's {@code SESSION_FLAG_FAR_PLAYER_*} bits. */
        public static MapMarkerAnswer of(boolean answered, boolean refused, int serverBits) {
            if (!answered) return NONE;
            if (refused) return REFUSED;
            if ((serverBits & dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP) != 0) return WORLD_MAP_AND_MINIMAP;
            if ((serverBits & dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP) != 0) return WORLD_MAP_ONLY;
            return NOT_ON_SERVER;
        }
    }

    public MenuContext {
        if (mapMarkerAnswer == null) mapMarkerAnswer = MapMarkerAnswer.NONE;
    }

    public MenuContext(boolean governorOn, boolean mapModSupported, boolean farPlayerRenderAvailable,
                       boolean nativeTerrain, boolean mapIngestionServerBlocked) {
        this(governorOn, mapModSupported, farPlayerRenderAvailable, nativeTerrain, mapIngestionServerBlocked,
                MapMarkerAnswer.NONE, true);
    }

    public MenuContext(boolean governorOn, boolean mapModSupported, boolean farPlayerRenderAvailable,
                       boolean nativeTerrain, boolean mapIngestionServerBlocked, MapMarkerAnswer mapMarkerAnswer) {
        this(governorOn, mapModSupported, farPlayerRenderAvailable, nativeTerrain, mapIngestionServerBlocked,
                mapMarkerAnswer, true);
    }

    public MenuContext(boolean governorOn, boolean mapModSupported, boolean farPlayerRenderAvailable) {
        this(governorOn, mapModSupported, farPlayerRenderAvailable, true, false);
    }

    public MenuContext(boolean governorOn, boolean mapModSupported, boolean farPlayerRenderAvailable,
                       boolean nativeTerrain) {
        this(governorOn, mapModSupported, farPlayerRenderAvailable, nativeTerrain, false);
    }

    /** Every fact ON: the default for tests and the tooltip-key enumeration. */
    public static MenuContext all() {
        return new MenuContext(true, true, true);
    }

    /** The live facts: the loaded client config + the loader's mod list +
     *  the loader tree's render fact. Every lookup is contained — a loader-less unit
     *  context reads as "absent"/"off", the direction whose tooltip claims the LEAST. */
    public static MenuContext current() {
        boolean governor;
        try {
            governor = LSSClientConfig.CONFIG.enableAdaptiveTransferRate();
        } catch (Throwable t) {
            governor = false;
        }
        boolean maps;
        try {
            // An installed JourneyMap counts only when its internals resolved (the 1.21.10
            // beta has no snapshot layer: its tooltip must not claim the toggle does anything).
            maps = LoaderServices.get().isModLoaded("xaeroworldmap")
                    || dev.vox.lss.compat.ModCompat.isJourneyMapSupported();
        } catch (Throwable t) {
            maps = false;
        }
        boolean nativeTerrain;
        try {
            // DH terrain is in use only on a live connection that selected it. With Allow DH
            // Server Terrain on by default, selected() alone is also true with no connection
            // (title screen), where the native-only tooltips would claim DH is in use.
            var mc = net.minecraft.client.Minecraft.getInstance();
            nativeTerrain = mc == null || mc.getConnection() == null
                    || !dev.vox.lss.networking.client.DhClientSession.selected();
        }
        catch (Throwable unavailable) { nativeTerrain = true; }
        boolean serverBlocked;
        try {
            // Only a live connection can block (the flag resets at join and disconnect).
            serverBlocked = !dev.vox.lss.networking.client.ClientNetGlue.serverAllowsMapIngestion();
        } catch (Throwable unavailable) {
            serverBlocked = false;
        }
        MapMarkerAnswer markers;
        try {
            // Only a live session answer says anything (the bits reset at join and disconnect).
            var mc = net.minecraft.client.Minecraft.getInstance();
            boolean answered = mc != null && mc.getConnection() != null
                    && dev.vox.lss.networking.client.ClientNetGlue.hasReceivedSessionConfig();
            markers = MapMarkerAnswer.of(answered,
                    dev.vox.lss.common.diagnostics.MapMarkersStatus.refused(answered,
                            dev.vox.lss.networking.client.ClientNetGlue.isServerEnabled(),
                            dev.vox.lss.networking.client.ClientNetGlue.serverOffReason()),
                    dev.vox.lss.networking.client.ClientNetGlue.serverFarPlayerMapBits());
        } catch (Throwable unavailable) {
            markers = MapMarkerAnswer.NONE;
        }
        boolean xaeroMap;
        try {
            var loader = LoaderServices.get();
            xaeroMap = loader.isModLoaded("xaeroworldmap") || loader.isModLoaded("xaerominimap")
                    || loader.isModLoaded("xaerominimapfair");
        } catch (Throwable unavailable) {
            xaeroMap = false;
        }
        return new MenuContext(governor, maps, FarPlayerRenderer.RENDER_AVAILABLE, nativeTerrain,
                serverBlocked, markers, xaeroMap);
    }
}
