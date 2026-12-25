package dev.vox.lss.common;

import org.junit.jupiter.api.Test;
import static dev.vox.lss.common.LSSConstants.*;
import static org.junit.jupiter.api.Assertions.*;

/** The one flags helper (far players on maps, plan §3.2): each setting value × capability × deny,
 *  and the answers that end a session's far players carry no marker bits. */
class SessionFlagsTest {
    private static final int CAPS = CAPABILITY_MAP_POLICY | CAPABILITY_FAR_PLAYERS;

    @Test void eachSettingValueTimesCapabilityTimesDeny() {
        String[] values = {"off", "world_map", "all"};
        int[] markers = {0, SESSION_FLAG_FAR_PLAYER_WORLD_MAP, SESSION_FLAG_FAR_PLAYER_MAP_MARKERS};
        for (int i = 0; i < values.length; i++) {
            for (boolean deny : new boolean[]{false, true}) {
                assertEquals(SESSION_FLAGS_ABSENT, SessionFlags.of(CAPABILITY_FAR_PLAYERS, deny, values[i]),
                        "no capability, no field: " + values[i] + "/" + deny);
                int flags = SessionFlags.of(CAPS, deny, values[i]);
                assertEquals((deny ? SESSION_FLAG_DENY_MAP_INGESTION : 0) | markers[i], flags, values[i] + "/" + deny);
                assertEquals(deny, SessionFlags.denies(flags));
                assertEquals(0, flags & SESSION_FLAG_OFF_REASONS, "never a reason before the answer");
            }
        }
        assertEquals(0, SessionFlags.markerBits("something else"), "an unknown value asks for nothing");
        assertEquals(0, SessionFlags.markerBits(null));
    }

    @Test void markerBitsRideEnabledAndWorldOffAnswersAndNoOther() {
        int flags = SessionFlags.of(CAPS, true, "all");
        assertEquals(flags, SessionFlags.answer(flags, true, 0));
        assertEquals(flags, SessionFlags.answer(flags, true, SESSION_FLAG_OFF_SERVER), "an enabled answer has no reason");
        assertEquals(flags | SESSION_FLAG_OFF_WORLD, SessionFlags.answer(flags, false, SESSION_FLAG_OFF_WORLD),
                "far players keep running in a world whose distance is 0");
        assertEquals(SESSION_FLAG_DENY_MAP_INGESTION | SESSION_FLAG_OFF_SERVER,
                SessionFlags.answer(flags, false, SESSION_FLAG_OFF_SERVER), "the service is off: no far players");
        assertEquals(SESSION_FLAG_DENY_MAP_INGESTION | SESSION_FLAG_OFF_PERMISSION,
                SessionFlags.answer(flags, false, SESSION_FLAG_OFF_PERMISSION), "a revocation: no far players");
        assertEquals(SESSION_FLAG_DENY_MAP_INGESTION, SessionFlags.answer(flags, false, 0),
                "a revocation the operator keeps private: no far players either");
        assertEquals(SESSION_FLAGS_ABSENT, SessionFlags.answer(SESSION_FLAGS_ABSENT, false, SESSION_FLAG_OFF_WORLD),
                "a frame without the field stays without it");
    }

    @Test void withoutReasonsKeepsTheSessionBits() {
        int answered = SessionFlags.answer(SessionFlags.of(CAPS, false, "world_map"), false, SESSION_FLAG_OFF_WORLD);
        assertEquals(SESSION_FLAG_FAR_PLAYER_WORLD_MAP, SessionFlags.withoutReasons(answered));
        assertEquals(SESSION_FLAGS_ABSENT, SessionFlags.withoutReasons(SESSION_FLAGS_ABSENT));
    }

    /** Implementation review fold (item 1): no far players, no markers. */
    @Test void theEffectiveMarkersAreOffWhileFarPlayersAreOff() {
        assertEquals("off", SessionFlags.effectiveMapMarkers("off", "all"));
        assertEquals("all", SessionFlags.effectiveMapMarkers("on", "all"));
        assertEquals("world_map", SessionFlags.effectiveMapMarkers("opt_in", "world_map"));
        assertEquals("world_map", SessionFlags.effectiveMapMarkers("opt-in", "world_map"));
        assertEquals("all", SessionFlags.effectiveMapMarkers("required", "all"));
        assertEquals("off", SessionFlags.effectiveMapMarkers("on", null));
        var values = new java.util.LinkedHashMap<>(dev.vox.lss.common.config.SettingsSchema.server(false).defaults().values());
        values.put("far_players.map_markers", "all");
        values.put("far_players.mode", "off");
        var config = new dev.vox.lss.common.config.ServerConfigBase(
                dev.vox.lss.common.config.ServerSettings.fromValues(values), false);
        assertEquals("all", config.mapMarkers(), "the setting is kept");
        assertEquals("off", config.effectiveMapMarkers(), "what the sessions are told");
    }
}
