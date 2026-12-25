package dev.vox.lss.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.diagnostics.MapMarkersStatus;
import dev.vox.lss.common.farplayers.FarPlayerClientTracker;
import dev.vox.lss.common.farplayers.FarPlayerWire;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xaero.common.HudMod;
import xaero.hud.minimap.player.tracker.system.IRenderedPlayerTracker;
import xaero.hud.minimap.player.tracker.system.RenderedPlayerTrackerManager;
import xaero.map.WorldMap;
import xaero.map.radar.tracker.system.IPlayerTrackerSystem;
import xaero.map.radar.tracker.system.PlayerTrackerSystemManager;

/**
 * The far-player map markers (issue #538, plan §3.6, §7), against the Tier-1 stubs of Xaero's two
 * tracker managers: identity, removal, every gate, every skip on each half, registration and the
 * proxies.
 */
class XaeroPlayerMarkersTest {
    private static final UUID LOCAL = new UUID(0, 99);
    private static final UUID ALICE = new UUID(0, 1);
    private static final UUID BOB = new UUID(0, 2);
    private static final String OVERWORLD = "minecraft:overworld";

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** The test's view of the game: every input the markers read, settable. */
    static class FakeView implements XaeroPlayerMarkers.View {
        boolean showOnMaps = true;
        int serverBits = LSSConstants.SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;
        final FarPlayerClientTracker tracker = new FarPlayerClientTracker();
        Object levelKey = Level.OVERWORLD;
        String levelId = OVERWORLD;
        UUID local = LOCAL;
        final Set<String> teamHidden = new HashSet<>();
        final Set<UUID> entities = new HashSet<>();
        long now = 1_000;

        @Override public boolean showOnMaps() { return showOnMaps; }
        @Override public int serverBits() { return serverBits; }
        @Override public FarPlayerClientTracker tracker() { return tracker; }
        @Override public Object levelDimensionKey() { return levelKey; }
        @Override public String levelDimensionId() { return levelId; }
        @Override public UUID localPlayer() { return local; }
        @Override public boolean hiddenByTeam(String name) { return teamHidden.contains(name); }
        @Override public boolean entityPresent(UUID uuid) { return entities.contains(uuid); }
        @Override public long nowMillis() { return now; }
    }

    private FakeView view;
    private XaeroPlayerMarkers markers;
    private AtomicInteger registrations;

    @BeforeEach
    void fresh() {
        WorldMap.playerTrackerSystemManager = new PlayerTrackerSystemManager();
        HudMod.INSTANCE = new HudMod();
        view = new FakeView();
        registrations = new AtomicInteger();
        markers = new XaeroPlayerMarkers(Class::forName, view, registrations::incrementAndGet);
        markers.installed(XaeroPlayerMarkers.Half.WORLD_MAP);
        markers.installed(XaeroPlayerMarkers.Half.MINIMAP);
        markers.tick();
    }

    private static FarPlayerWire.UpdateEntry entry(int index, double x, byte pose) {
        return new FarPlayerWire.UpdateEntry(index, FarPlayerWire.quantizePos(x), FarPlayerWire.quantizePos(64),
                FarPlayerWire.quantizePos(-x), (byte) 0, (byte) 0, (byte) 0, pose, (short) 0, (short) 0, (short) 0,
                null, null, null, null);
    }

    private void roster(int epoch, boolean full, FarPlayerWire.RosterEntry... added) {
        view.tracker.onRoster(new FarPlayerWire.Roster(epoch, full, List.of(added), new int[0]));
    }

    private void update(int epoch, FarPlayerWire.UpdateEntry... entries) {
        view.tracker.onUpdates(new FarPlayerWire.Updates(epoch, OVERWORLD, 10, List.of(entries)), view.now);
    }

    /** Alice (index 0) and Bob (index 1), both standing, at epoch 1. */
    private void aliceAndBob() {
        roster(1, true, new FarPlayerWire.RosterEntry(0, ALICE, "Alice"), new FarPlayerWire.RosterEntry(1, BOB, "Bob"));
        update(1, entry(0, 1000, (byte) 0), entry(1, -2000, (byte) 0));
    }

    private Set<UUID> ids(XaeroPlayerMarkers.Half half) {
        var out = new HashSet<UUID>();
        for (var m : markers.collect(half)) out.add(m.uuid);
        return out;
    }

    private XaeroPlayerMarkers.Marker marker(XaeroPlayerMarkers.Half half, UUID uuid) {
        return markers.collect(half).stream().filter(m -> m.uuid.equals(uuid)).findFirst().orElse(null);
    }

    // ---- identity and removal ----

    @Test
    void eachPlayerKeepsOneObjectAcrossUpdatesAndAFullRoster() {
        aliceAndBob();
        var first = marker(XaeroPlayerMarkers.Half.WORLD_MAP, ALICE);
        assertNotNull(first);
        assertEquals(1000, first.x, 0.01);
        assertSame(Level.OVERWORLD, first.dimension, "the client's own key object (Xaero compares by reference)");
        view.now += 500;
        update(1, entry(0, 1100, (byte) 0));
        var moved = marker(XaeroPlayerMarkers.Half.WORLD_MAP, ALICE);
        assertSame(first, moved, "an update moves the same object (Xaero rebuilds an element for a new one)");
        assertSame(first, marker(XaeroPlayerMarkers.Half.MINIMAP, ALICE), "both halves share it");
        // A full roster re-binds everyone before their next update: Alice stays on it.
        roster(2, true, new FarPlayerWire.RosterEntry(5, ALICE, "Alice"), new FarPlayerWire.RosterEntry(6, BOB, "Bob"));
        assertEquals(Set.of(), ids(XaeroPlayerMarkers.Half.WORLD_MAP), "no position until the next update");
        update(2, entry(5, 1200, (byte) 0));
        assertSame(first, marker(XaeroPlayerMarkers.Half.WORLD_MAP, ALICE), "the same object after a full roster");
    }

    @Test
    void aPlayerWhoLeavesTheRosterLosesTheirMarker() {
        aliceAndBob();
        var bob = marker(XaeroPlayerMarkers.Half.WORLD_MAP, BOB);
        assertNotNull(bob);
        view.tracker.onRoster(new FarPlayerWire.Roster(1, false, List.of(), new int[]{1}));
        assertEquals(Set.of(ALICE), ids(XaeroPlayerMarkers.Half.WORLD_MAP));
        roster(1, false, new FarPlayerWire.RosterEntry(1, BOB, "Bob"));
        update(1, entry(1, -2000, (byte) 0));
        assertNotSame(bob, marker(XaeroPlayerMarkers.Half.WORLD_MAP, BOB), "a new object once they were gone");
    }

    private static void assertNotSame(Object a, Object b, String why) {
        assertTrue(a != b, why);
    }

    @Test
    void joinAndSessionEndClearTheMarkers() {
        aliceAndBob();
        var alice = marker(XaeroPlayerMarkers.Half.WORLD_MAP, ALICE);
        markers.clear();
        assertNotSame(alice, marker(XaeroPlayerMarkers.Half.WORLD_MAP, ALICE), "cleared: a fresh object");
    }

    // ---- the gates (empty) ----

    @Test
    void theIteratorIsEmptyUnlessEveryGateHolds() {
        aliceAndBob();
        for (var half : XaeroPlayerMarkers.Half.values()) {
            assertEquals(Set.of(ALICE, BOB), ids(half), "premise: " + half);
        }
        view.showOnMaps = false;
        for (var half : XaeroPlayerMarkers.Half.values()) assertEquals(Set.of(), ids(half), "Show on Maps off");
        view.showOnMaps = true;

        view.serverBits = 0;
        for (var half : XaeroPlayerMarkers.Half.values()) assertEquals(Set.of(), ids(half), "the server allows none");
        view.serverBits = LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP;
        assertEquals(Set.of(ALICE, BOB), ids(XaeroPlayerMarkers.Half.WORLD_MAP), "world_map: the World Map");
        assertEquals(Set.of(), ids(XaeroPlayerMarkers.Half.MINIMAP), "world_map: not the Minimap");
        view.serverBits = LSSConstants.SESSION_FLAG_FAR_PLAYER_MAP_MARKERS;

        view.levelKey = Level.NETHER;
        view.levelId = "minecraft:the_nether";
        for (var half : XaeroPlayerMarkers.Half.values()) assertEquals(Set.of(), ids(half), "another dimension");
        view.levelKey = null;
        view.levelId = null;
        for (var half : XaeroPlayerMarkers.Half.values()) assertEquals(Set.of(), ids(half), "no level");
        view.levelKey = Level.OVERWORLD;
        view.levelId = OVERWORLD;

        view.tracker.clear();
        for (var half : XaeroPlayerMarkers.Half.values()) assertEquals(Set.of(), ids(half), "no roster on this connection");
    }

    @Test
    void aHalfThatIsNotRegisteredShowsNothing() {
        var unregistered = new XaeroPlayerMarkers(Class::forName, view, () -> { });
        aliceAndBob();
        assertEquals(List.of(), unregistered.collect(XaeroPlayerMarkers.Half.WORLD_MAP));
    }

    // ---- the skips ----

    @Test
    void bothHalvesSkipTheLocalPlayerSneakingPlayersAndTeamHiddenPlayers() {
        roster(1, true, new FarPlayerWire.RosterEntry(0, ALICE, "Alice"), new FarPlayerWire.RosterEntry(1, BOB, "Bob"),
                new FarPlayerWire.RosterEntry(2, LOCAL, "Me"));
        update(1, entry(0, 1000, FarPlayerWire.POSE_SNEAK), entry(1, -2000, (byte) 0), entry(2, 5, (byte) 0));
        for (var half : XaeroPlayerMarkers.Half.values()) {
            assertEquals(Set.of(BOB), ids(half), half + ": the local player and sneaking Alice are skipped");
        }
        view.teamHidden.add("Bob");
        for (var half : XaeroPlayerMarkers.Half.values()) {
            assertEquals(Set.of(), ids(half), half + ": the team name-tag rule hides Bob");
        }
        view.teamHidden.clear();
        update(1, entry(0, 1000, (byte) 0));
        for (var half : XaeroPlayerMarkers.Half.values()) {
            assertEquals(Set.of(ALICE, BOB), ids(half), half + ": Alice stood up");
        }
    }

    @Test
    void anEntityPresentPlayerIsSkippedOnTheMinimapOnlyAndKeptOnTheWorldMap() {
        aliceAndBob();
        view.entities.add(ALICE);
        assertEquals(Set.of(BOB), ids(XaeroPlayerMarkers.Half.MINIMAP),
                "the radar shows Alice; reporting her would make her \"tracked\" (and an in-world head)");
        assertEquals(Set.of(ALICE, BOB), ids(XaeroPlayerMarkers.Half.WORLD_MAP),
                "the World Map keeps her (it hides a marker its radar drew)");
    }

    // ---- registration and the proxies ----

    @Test
    void registrationRegistersOneProxyPerHalfOnceAndReSendsPreferences() {
        assertTrue(markers.registered(XaeroPlayerMarkers.Half.WORLD_MAP));
        assertTrue(markers.registered(XaeroPlayerMarkers.Half.MINIMAP));
        assertEquals(1, registrations.get(), "one re-send for the tick that registered");
        var wm = WorldMap.playerTrackerSystemManager;
        var mm = HudMod.INSTANCE.manager;
        assertEquals(1, wm.registerCalls);
        assertEquals(1, mm.registerCalls);
        assertSame(markers.system(XaeroPlayerMarkers.Half.WORLD_MAP), wm.systems.get(XaeroPlayerMarkers.SYSTEM_ID));
        assertSame(markers.system(XaeroPlayerMarkers.Half.MINIMAP), mm.systems.get(XaeroPlayerMarkers.SYSTEM_ID));
        markers.tick();
        markers.tick();
        assertEquals(1, wm.registerCalls, "once per JVM");
        assertEquals(1, mm.registerCalls);
        assertEquals(1, registrations.get());
    }

    @Test
    void theSystemProxyIsCreatedOnceAndAnswersObjectMethodsItself() {
        Object system = markers.system(XaeroPlayerMarkers.Half.MINIMAP);
        assertNotNull(system);
        assertTrue(system.equals(system));
        assertFalse(system.equals(new Object()));
        assertEquals(System.identityHashCode(system), system.hashCode());
        assertTrue(system.toString().contains("LSS"));
        var tracker = (IRenderedPlayerTracker<?>) system;
        assertSame(tracker.getReader(), tracker.getReader(), "one reader");
        // A retry after a failed half never builds a second proxy: the field is kept.
        assertSame(system, markers.system(XaeroPlayerMarkers.Half.MINIMAP));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void xaeroReadsTheMarkersThroughTheRegisteredProxies() {
        aliceAndBob();
        var wm = (IPlayerTrackerSystem) WorldMap.playerTrackerSystemManager.systems.get(XaeroPlayerMarkers.SYSTEM_ID);
        var reader = wm.getReader();
        var seen = new ArrayList<UUID>();
        for (Iterator<?> it = wm.getTrackedPlayerIterator(); it.hasNext(); ) {
            Object p = it.next();
            UUID id = reader.getId(p);
            seen.add(id);
            if (id.equals(ALICE)) {
                assertEquals(1000, reader.getX(p), 0.01);
                assertEquals(64, reader.getY(p), 0.01);
                assertEquals(-1000, reader.getZ(p), 0.01);
                assertSame(Level.OVERWORLD, reader.getDimension(p));
            }
        }
        assertEquals(Set.of(ALICE, BOB), new HashSet<>(seen));
        var mm = (IRenderedPlayerTracker) HudMod.INSTANCE.manager.systems.get(XaeroPlayerMarkers.SYSTEM_ID);
        Object first = mm.getTrackedPlayerIterator().next();
        Object again = mm.getTrackedPlayerIterator().next();
        assertSame(first, again, "the same player object on the next update");
        // Never null where Xaero dereferences: a foreign argument gets the defaults.
        assertEquals(0.0, mm.getReader().getX(new Object()));
        assertNull(mm.getReader().getId(new Object()));
    }

    @Test
    void theMinimapRetriesWhileItsInstanceIsNotBuilt() {
        WorldMap.playerTrackerSystemManager = new PlayerTrackerSystemManager();
        HudMod.INSTANCE = null;
        var late = new XaeroPlayerMarkers(Class::forName, view, registrations::incrementAndGet);
        late.installed(XaeroPlayerMarkers.Half.MINIMAP);
        late.tick();
        late.tick();
        assertEquals(MapMarkersStatus.Half.PENDING, late.state(XaeroPlayerMarkers.Half.MINIMAP), "waits, never fails");
        HudMod.INSTANCE = new HudMod();
        late.tick();
        assertTrue(late.registered(XaeroPlayerMarkers.Half.MINIMAP));
        assertEquals(1, HudMod.INSTANCE.manager.registerCalls);
    }

    @Test
    void aMissingSurfaceTurnsThatHalfOffWithoutThrowing() {
        var broken = new XaeroPlayerMarkers(name -> {
            if (name.startsWith("xaero.hud")) throw new ClassNotFoundException(name);
            return Class.forName(name);
        }, view, registrations::incrementAndGet);
        broken.installed(XaeroPlayerMarkers.Half.WORLD_MAP);
        broken.installed(XaeroPlayerMarkers.Half.MINIMAP);
        broken.tick();
        assertEquals(MapMarkersStatus.Half.FAILED, broken.state(XaeroPlayerMarkers.Half.MINIMAP));
        assertTrue(broken.registered(XaeroPlayerMarkers.Half.WORLD_MAP), "the other half is unaffected");
        broken.tick();
        assertEquals(MapMarkersStatus.Half.FAILED, broken.state(XaeroPlayerMarkers.Half.MINIMAP), "no retry after a failure");
    }

    @Test
    @SuppressWarnings("rawtypes")
    void aFailureInsideAnUpdateDarkensThatHalfAndHandsXaeroAnEmptyIterator() {
        aliceAndBob();
        var throwing = new FakeView() {
            @Override public FarPlayerClientTracker tracker() { throw new IllegalStateException("boom"); }
        };
        WorldMap.playerTrackerSystemManager = new PlayerTrackerSystemManager();
        HudMod.INSTANCE = new HudMod();
        var changes = new AtomicInteger();
        var failing = new XaeroPlayerMarkers(Class::forName, throwing, changes::incrementAndGet);
        failing.installed(XaeroPlayerMarkers.Half.WORLD_MAP);
        failing.tick();
        assertEquals(1, changes.get(), "the registration re-sent the preferences");
        var wm = (IPlayerTrackerSystem) WorldMap.playerTrackerSystemManager.systems.get(XaeroPlayerMarkers.SYSTEM_ID);
        Iterator<?> it = wm.getTrackedPlayerIterator();
        assertNotNull(it, "never null into Xaero");
        assertFalse(it.hasNext());
        assertEquals(MapMarkersStatus.Half.FAILED, failing.state(XaeroPlayerMarkers.Half.WORLD_MAP));
        assertEquals(2, changes.get(), "the failure re-sends them too, so a subscription resting on it drops");
        wm.getTrackedPlayerIterator();
        assertEquals(2, changes.get(), "once");
    }

    @Test
    void anAbsentModStaysAbsent() {
        var none = new XaeroPlayerMarkers(Class::forName, view, registrations::incrementAndGet);
        none.tick();
        assertEquals(MapMarkersStatus.Half.ABSENT, none.state(XaeroPlayerMarkers.Half.WORLD_MAP));
        assertEquals(MapMarkersStatus.Half.ABSENT, none.state(XaeroPlayerMarkers.Half.MINIMAP));
        assertEquals(0, registrations.get() - 1, "only the rig's own registration re-sent");
    }

    @Test
    void anInternedKeyIsTheOneXaeroCompares() {
        // Xaero compares a marker's dimension with the client's by reference; the markers hand
        // over the client level's own key, which ResourceKey.create interns.
        assertSame(Level.OVERWORLD, ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(OVERWORLD)));
        assertNotEquals(null, view.levelDimensionKey());
    }
}
