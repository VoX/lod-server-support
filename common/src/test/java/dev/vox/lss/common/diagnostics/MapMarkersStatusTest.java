package dev.vox.lss.common.diagnostics;

import static dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;
import static dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP;
import static dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP;
import static dev.vox.lss.common.diagnostics.MapMarkersStatus.Half.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** The {@code /lss status} "Map markers:" answer (far players on maps plan §3.7): one cause, the
 *  first that applies, never more than the client knows. */
class MapMarkersStatusTest {
    private static final int WM = SESSION_FLAG_FAR_PLAYER_WORLD_MAP;
    private static final int BOTH = SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;

    @Test void eachCauseInOrder() {
        assertEquals(MapMarkersStatus.NO_XAERO, MapMarkersStatus.of(true, ABSENT, ABSENT, true, true, BOTH));
        assertEquals(MapMarkersStatus.UNSUPPORTED, MapMarkersStatus.of(true, FAILED, ABSENT, true, true, BOTH));
        assertEquals(MapMarkersStatus.UNSUPPORTED, MapMarkersStatus.of(true, FAILED, FAILED, true, true, BOTH));
        assertEquals(MapMarkersStatus.OFF_IN_SETTINGS, MapMarkersStatus.of(true, READY, READY, false, true, BOTH));
        assertEquals(MapMarkersStatus.NOT_CONNECTED, MapMarkersStatus.of(false, READY, READY, true, true, 0));
        assertEquals(MapMarkersStatus.NEEDS_LOD, MapMarkersStatus.of(true, READY, READY, true, false, BOTH));
        assertEquals(MapMarkersStatus.NOT_ON_SERVER, MapMarkersStatus.of(true, READY, READY, true, true, 0),
                "a server that left it off, and a server older than 0.26, look the same");
        assertEquals(MapMarkersStatus.SHOWN_BOTH, MapMarkersStatus.of(true, READY, READY, true, true, BOTH));
        assertEquals(MapMarkersStatus.SHOWN_WORLD_MAP, MapMarkersStatus.of(true, READY, READY, true, true, WM),
                "world_map with both installed: the World Map");
        assertEquals(MapMarkersStatus.SHOWN_WORLD_MAP, MapMarkersStatus.of(true, READY, ABSENT, true, true, BOTH));
        assertEquals(MapMarkersStatus.SHOWN_MINIMAP, MapMarkersStatus.of(true, FAILED, READY, true, true, BOTH),
                "the World Map does not bind here; the Minimap shows them");
        assertEquals(MapMarkersStatus.WORLD_MAP_ONLY, MapMarkersStatus.of(true, ABSENT, READY, true, true, WM),
                "only the Minimap is installed and the server allows the World Map only");
        assertEquals(MapMarkersStatus.SHOWN_WORLD_MAP, MapMarkersStatus.of(true, PENDING, ABSENT, true, true, WM),
                "a half that registers on the next tick counts");
        assertEquals(MapMarkersStatus.NOT_ON_SERVER, MapMarkersStatus.of(true, ABSENT, READY, true, true, 0),
                "only the Minimap, nothing allowed");
        assertEquals(MapMarkersStatus.SHOWN_MINIMAP, MapMarkersStatus.of(true, ABSENT, READY, true, true,
                SESSION_FLAG_FAR_PLAYER_MINIMAP), "a server that set the Minimap bit alone (not this mod's)");
    }

    @Test void theLineFollowsTheFarPlayerCountAndIsLeftOutWhenNotAsked() {
        var plain = new ClientStatusSnapshot(ClientStatusSnapshot.SCHEMA_VERSION, 1, 100, true, true, true, true, true,
                true, 20, 512, 128, 0, 0, 0, 0, 0, 0, 0, 0, ClientStatusSnapshot.Discovery.NEGOTIATED,
                ClientStatusSnapshot.Availability.ABSENT, null, DiagnosticVersions.unknown(), null, null,
                ClientStatusSnapshot.Availability.ABSENT, 0, 2, false, 0, ClientStatusSnapshot.Renderer.READY);
        var keys = ClientStatusText.lines(plain, 200).stream().map(ClientStatusText.Message::key).toList();
        assertFalse(keys.contains("lss.status.map_markers"), "not asked: no line");
        for (var status : MapMarkersStatus.values()) {
            var asked = new ClientStatusSnapshot(plain.schemaVersion(), 1, 100, true, true, true, true, true, true, 20, 512,
                    128, 0, 0, 0, 0, 0, 0, 0, 0, ClientStatusSnapshot.Discovery.NEGOTIATED,
                    ClientStatusSnapshot.Availability.ABSENT, null, DiagnosticVersions.unknown(), null, null,
                    ClientStatusSnapshot.Availability.ABSENT, 0, 2, false, 0, ClientStatusSnapshot.Renderer.READY, status);
            var lines = ClientStatusText.lines(asked, 200);
            var askedKeys = lines.stream().map(ClientStatusText.Message::key).toList();
            int line = askedKeys.indexOf("lss.status.map_markers");
            assertEquals(askedKeys.indexOf("lss.status.far_players") + 1, line, "right after the far-player count");
            var argument = (ClientStatusText.Message) lines.get(line).arguments().getFirst();
            assertEquals("lss.status.map_markers." + status.name().toLowerCase(java.util.Locale.ROOT), argument.key());
            assertTrue(asked.lines().contains("Map markers: " + status), asked.lines().toString());
        }
    }
}
