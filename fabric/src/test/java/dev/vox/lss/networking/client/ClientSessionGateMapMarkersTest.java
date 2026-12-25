package dev.vox.lss.networking.client;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.SessionFlags;
import dev.vox.lss.networking.payloads.SessionConfigS2CPayload;
import dev.vox.lss.networking.payloads.V16ClientWire;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The client half of far players on maps (plan §3.4, §3.5): the connection's map-marker bits
 * follow the SessionConfig accept path (whatever {@code enabled} says), absence keeps them, JOIN
 * and disconnect clear them, and a markers-only change takes the flags-only fast path (no
 * request-manager rebuild). Plus the preference rule's truth table.
 */
class ClientSessionGateMapMarkersTest {

    private static final int V = LSSConstants.PROTOCOL_VERSION;
    private static final int CAPS = LSSConstants.CAPABILITY_VOXEL_COLUMNS | LSSConstants.CAPABILITY_MAP_POLICY;
    private static final int WM = LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP;
    private static final int BOTH = LSSConstants.SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;

    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final List<String> events = new ArrayList<>();
    private ClientSessionGate gate;

    @BeforeEach
    void setUp() {
        gate = new ClientSessionGate(new ClientColumnProcessor(), v -> { }, cfg -> {
            events.add("rebuild");
            return new LodRequestManager() {
                @Override
                public void disconnect() {
                    events.add("disconnect");
                }

                @Override
                public void saveCache() {
                    events.add("save");
                }
            };
        });
    }

    @AfterEach
    void resetWire() {
        V16ClientWire.reset();
    }

    private static SessionConfigS2CPayload v20(boolean enabled, String markers) {
        return SessionConfigS2CPayload.forSession(V, enabled, 64, true, 4554, SessionFlags.of(CAPS, false, markers));
    }

    @Test
    void theBitsFollowTheAcceptPathAndAbsenceKeepsThem() {
        gate.onJoin(true, false, true, true);
        assertEquals(0, gate.serverFarPlayerMapBits(), "a new connection starts with none");
        gate.onSessionConfig(v20(true, "world_map"), true, true);
        assertEquals(WM, gate.serverFarPlayerMapBits());
        gate.onSessionConfig(new SessionConfigS2CPayload(V, true, 64, true, 4554), true, true);
        assertEquals(WM, gate.serverFarPlayerMapBits(), "a frame without the field changes nothing");
        gate.onSessionConfig(v20(true, "all"), true, true);
        assertEquals(BOTH, gate.serverFarPlayerMapBits());
        gate.onSessionConfig(v20(true, "off"), true, true);
        assertEquals(0, gate.serverFarPlayerMapBits());
    }

    @Test
    void theBitsAreReadOnADisabledAnswerToo() {
        gate.onJoin(true, false, true, true);
        // A world whose distance is 0: far players keep running, so do the markers.
        var worldOff = v20(false, "all").withOffReason(LSSConstants.SESSION_FLAG_OFF_WORLD);
        gate.onSessionConfig(worldOff, true, true);
        assertEquals(BOTH, gate.serverFarPlayerMapBits());
        assertEquals(LSSConstants.SESSION_FLAG_OFF_WORLD, gate.serverOffReason(), "the reason is still read");
        // A revocation: the server dropped the marker bits with the far players.
        gate.onSessionConfig(v20(false, "all").withOffReason(LSSConstants.SESSION_FLAG_OFF_PERMISSION), true, true);
        assertEquals(0, gate.serverFarPlayerMapBits());
    }

    @Test
    void joinAndDisconnectClearTheBits() {
        gate.onJoin(true, false, true, true);
        gate.onSessionConfig(v20(true, "all"), true, true);
        gate.onJoin(true, false, true, true); // a play->config reconfiguration fires no disconnect
        assertEquals(0, gate.serverFarPlayerMapBits(), "JOIN clears");
        gate.onSessionConfig(v20(true, "all"), true, true);
        gate.onDisconnect();
        assertEquals(0, gate.serverFarPlayerMapBits(), "disconnect clears");
    }

    @Test
    void aMarkersOnlyChangeTakesTheFastPath() {
        gate.onJoin(true, false, true, true);
        gate.onSessionConfig(v20(true, "off"), true, true);
        var manager = gate.getRequestManager();
        assertNotNull(manager);
        events.clear();
        gate.onSessionConfig(v20(true, "world_map"), true, true);
        assertSame(manager, gate.getRequestManager(), "on: same manager");
        gate.onSessionConfig(v20(true, "all"), true, true);
        assertSame(manager, gate.getRequestManager(), "widened: same manager");
        gate.onSessionConfig(v20(true, "off"), true, true);
        assertSame(manager, gate.getRequestManager(), "off: same manager");
        assertEquals(List.of(), events, "no teardown, no rebuild on a markers-only change");
        assertTrue(gate.serverAllowsMapIngestion(), "the deny flag is independent");
    }

    @Test
    void theDenyFlagAndTheMarkerBitsAreIndependent() {
        gate.onJoin(true, false, true, true);
        gate.onSessionConfig(SessionConfigS2CPayload.forSession(V, true, 64, true, 4554,
                SessionFlags.of(CAPS, true, "all")), true, true);
        assertFalse(gate.serverAllowsMapIngestion());
        assertEquals(BOTH, gate.serverFarPlayerMapBits(), "the map-ingestion request does not touch the markers");
        gate.onSessionConfig(v20(true, "all"), true, true);
        assertTrue(gate.serverAllowsMapIngestion());
        assertEquals(BOTH, gate.serverFarPlayerMapBits());
    }

    // ---- the preference rule (plan §3.5) ----

    @Test
    void thePreferenceEnabledTruthTable() {
        for (int mask = 0; mask < 64; mask++) {
            boolean toggle = (mask & 1) != 0, render = (mask & 2) != 0, show = (mask & 4) != 0;
            boolean wmRegistered = (mask & 8) != 0, mmRegistered = (mask & 16) != 0, allBits = (mask & 32) != 0;
            for (int bits : new int[]{0, WM, BOTH}) {
                if (allBits && bits != BOTH) continue;
                boolean expected = (toggle && render)
                        || (show && ((wmRegistered && (bits & WM) != 0)
                                || (mmRegistered && (bits & LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP) != 0)));
                assertEquals(expected, FarPlayerClientSupport.prefsEnabled(toggle, render, show, bits,
                        wmRegistered, mmRegistered), "mask " + mask + " bits " + bits);
            }
        }
        // The cases the plan names.
        assertFalse(FarPlayerClientSupport.prefsEnabled(true, false, false, 0, false, false),
                "NeoForge 26.3 (no renderer) no longer subscribes to frames it cannot draw");
        assertTrue(FarPlayerClientSupport.prefsEnabled(true, false, true, WM, true, false),
                "…unless a map it registered with may show them");
        assertFalse(FarPlayerClientSupport.prefsEnabled(false, true, true, WM, false, true),
                "a Minimap-only client on a world_map server shows nothing");
        assertTrue(FarPlayerClientSupport.prefsEnabled(true, true, false, 0, false, false), "the renderer alone");
    }
}
