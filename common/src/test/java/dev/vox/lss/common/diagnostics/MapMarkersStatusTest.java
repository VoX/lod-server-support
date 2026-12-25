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

    private static MapMarkersStatus of(boolean connected, MapMarkersStatus.Half wm, MapMarkersStatus.Half mm,
                                       boolean show, boolean lod, int bits) {
        return MapMarkersStatus.of(connected, wm, mm, show, lod, false, bits);
    }

    @Test void eachCauseInOrder() {
        assertEquals(MapMarkersStatus.NO_XAERO, of(true, ABSENT, ABSENT, true, true, BOTH));
        assertEquals(MapMarkersStatus.UNSUPPORTED, of(true, FAILED, ABSENT, true, true, BOTH));
        assertEquals(MapMarkersStatus.UNSUPPORTED, of(true, FAILED, FAILED, true, true, BOTH));
        assertEquals(MapMarkersStatus.OFF_IN_SETTINGS, of(true, READY, READY, false, true, BOTH));
        assertEquals(MapMarkersStatus.NOT_CONNECTED, of(false, READY, READY, true, true, 0));
        assertEquals(MapMarkersStatus.NEEDS_LOD, of(true, READY, READY, true, false, BOTH));
        assertEquals(MapMarkersStatus.NOT_ON_SERVER, of(true, READY, READY, true, true, 0),
                "a server that left it off, and a server older than 0.26, look the same");
        assertEquals(MapMarkersStatus.ON_BOTH, of(true, READY, READY, true, true, BOTH));
        assertEquals(MapMarkersStatus.ON_WORLD_MAP, of(true, READY, READY, true, true, WM),
                "world_map with both installed: the World Map");
        assertEquals(MapMarkersStatus.ON_WORLD_MAP, of(true, READY, ABSENT, true, true, BOTH));
        assertEquals(MapMarkersStatus.ON_MINIMAP, of(true, FAILED, READY, true, true, BOTH),
                "the World Map does not bind here; the Minimap shows them");
        assertEquals(MapMarkersStatus.WORLD_MAP_ONLY, of(true, ABSENT, READY, true, true, WM),
                "only the Minimap is installed and the server allows the World Map only");
        assertEquals(MapMarkersStatus.NOT_ON_SERVER, of(true, ABSENT, READY, true, true, 0),
                "only the Minimap, nothing allowed");
        assertEquals(MapMarkersStatus.ON_MINIMAP, of(true, ABSENT, READY, true, true,
                SESSION_FLAG_FAR_PLAYER_MINIMAP), "a server that set the Minimap bit alone (not this mod's)");
    }

    /** Release review (0.26.0): turning Receive Server LODs off mid-session keeps the session and
     *  its far-player feed, so markers keep showing; the status must not say "needs an LOD
     *  connection" then. Before an answer, the local settings decide. */
    @Test void aSessionTheServerAnsweredCountsAsAnLodSession() {
        assertTrue(MapMarkersStatus.lodSession(true, false, false),
                "answered, then reception turned off: the feed continues");
        assertTrue(MapMarkersStatus.lodSession(false, true, true), "not answered yet, receiving with a consumer");
        assertFalse(MapMarkersStatus.lodSession(false, false, true), "reception off at join: no handshake");
        assertFalse(MapMarkersStatus.lodSession(false, true, false), "nothing takes the terrain: no handshake");
    }

    /** Implementation review fold (item 6a): a half that has not registered is not "on"; with no
     *  half registered yet the answer is "waiting". */
    @Test void aPendingHalfIsNotOnAndOnlyPendingHalvesAreWaiting() {
        assertEquals(MapMarkersStatus.WAITING, of(true, PENDING, ABSENT, true, true, WM));
        assertEquals(MapMarkersStatus.WAITING, of(true, PENDING, PENDING, true, true, BOTH));
        assertEquals(MapMarkersStatus.WAITING, of(true, FAILED, PENDING, true, true, BOTH),
                "one failed, one still starting: wait for it");
        assertEquals(MapMarkersStatus.ON_WORLD_MAP, of(true, READY, PENDING, true, true, BOTH),
                "the Minimap is not counted until it registers");
        // Fold read F-R4: the player's own switch and the connection outrank a starting map.
        assertEquals(MapMarkersStatus.OFF_IN_SETTINGS, of(true, PENDING, PENDING, false, true, BOTH));
        assertEquals(MapMarkersStatus.NOT_CONNECTED, of(false, PENDING, ABSENT, true, true, 0));
        assertEquals(MapMarkersStatus.WAITING, of(true, PENDING, ABSENT, true, false, 0),
                "waiting outranks the LOD-session cause");
    }

    /** Implementation review fold (item 6b): a refused or revoked session is "not available on
     *  this connection", never "not turned on by this server"; a world-off answer is not a refusal. */
    @Test void aRefusedSessionIsNotAvailableAndAWorldOffAnswerIsNot() {
        assertEquals(MapMarkersStatus.NOT_AVAILABLE, MapMarkersStatus.of(true, READY, READY, true, true, true, 0));
        assertTrue(MapMarkersStatus.refused(true, false, dev.vox.lss.common.LSSConstants.SESSION_FLAG_OFF_PERMISSION));
        assertTrue(MapMarkersStatus.refused(true, false, dev.vox.lss.common.LSSConstants.SESSION_FLAG_OFF_SERVER));
        assertTrue(MapMarkersStatus.refused(true, false, 0), "a revocation the operator keeps private");
        assertFalse(MapMarkersStatus.refused(true, false, dev.vox.lss.common.LSSConstants.SESSION_FLAG_OFF_WORLD),
                "far players keep running in a world whose distance is 0");
        assertFalse(MapMarkersStatus.refused(true, true, 0));
        assertFalse(MapMarkersStatus.refused(false, false, 0), "no answer yet is not a refusal");
        assertEquals(MapMarkersStatus.ON_BOTH, MapMarkersStatus.of(true, READY, READY, true, true,
                MapMarkersStatus.refused(true, false, dev.vox.lss.common.LSSConstants.SESSION_FLAG_OFF_WORLD), BOTH));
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
