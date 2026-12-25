package dev.vox.lss.compat;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.diagnostics.MapMarkersStatus;
import dev.vox.lss.common.farplayers.FarPlayerClientTracker;
import dev.vox.lss.common.farplayers.FarPlayerWire;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Far players on Xaero's maps (issue #538, plan §3.6): one LSS tracker system registered with
 * Xaero's World Map and one with its Minimap, so the players LSS already sends as far players
 * show as Xaero's own player markers. Reflection plus {@link Proxy} for Xaero's two interfaces
 * ({@link XaeroMarkerBindings}); no Xaero code in the tree, nothing compiled against it.
 *
 * <p>Rules (plan §3.6, each pinned by {@code XaeroPlayerMarkersTest}):
 * <ul>
 *   <li>Registration is lazy, on the client thread (the client tick), once per JVM, under
 *       {@value #SYSTEM_ID}; the Minimap half retries while {@code HudMod.INSTANCE} is not built.
 *       A failure turns that half off with one INFO line; nothing throws into Xaero or the game.
 *       Each system proxy is created once (the Minimap compares {@code getSystem()} by identity)
 *       and answers {@code equals}, {@code hashCode} and {@code toString} itself. A registration,
 *       and a registered half that fails later, re-send the far-player preferences: the
 *       preference's {@code enabled} reads the registered halves.</li>
 *   <li>One stable {@link Marker} per player (Xaero rebuilds an element when the player object
 *       changes), kept while the player is on the roster, also across a full roster; cleared at
 *       JOIN and at session end.</li>
 *   <li>The iterator is empty unless Show on Maps is on, the server allows this half, a roster
 *       was applied on this connection and the far players' dimension is the client's.</li>
 *   <li>Both halves skip the local player, sneaking players and players the team name-tag rule
 *       hides; the Minimap half also skips players the client has an entity for (Xaero's radar
 *       shows them, and reporting them would make every nearby player "tracked"). The World Map
 *       half keeps them: it hides a marker its radar already drew.</li>
 * </ul>
 */
public final class XaeroPlayerMarkers {
    static final String SYSTEM_ID = "lss_far_players";

    /** The two Xaero maps, with the session bit that allows each. */
    public enum Half {
        WORLD_MAP(LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP, "Xaero's World Map"),
        MINIMAP(LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP, "Xaero's Minimap");

        final int serverBit;
        final String label;

        Half(int serverBit, String label) {
            this.serverBit = serverBit;
            this.label = label;
        }
    }

    /** One far player as Xaero sees it: the same object for as long as the player stays on the
     *  roster (Xaero compares the player object by reference). */
    static final class Marker {
        final UUID uuid;
        double x;
        double y;
        double z;
        Object dimension;

        Marker(UUID uuid) {
            this.uuid = uuid;
        }
    }

    /** What one map update reads (a seam: production reads the game, tests a fixed view). */
    interface View {
        boolean showOnMaps();
        /** The connection's {@code SESSION_FLAG_FAR_PLAYER_*} bits. */
        int serverBits();
        FarPlayerClientTracker tracker();
        /** The client level's dimension key (Xaero compares it by reference), or null. */
        Object levelDimensionKey();
        /** The same dimension as the wire names it ({@code minecraft:overworld}), or null. */
        String levelDimensionId();
        UUID localPlayer();
        boolean hiddenByTeam(String name);
        boolean entityPresent(UUID uuid);
        long nowMillis();
    }

    private final Map<UUID, Marker> markers = new HashMap<>();
    private final EnumMap<Half, MapMarkersStatus.Half> states = new EnumMap<>(Half.class);
    private final EnumMap<Half, Object> systems = new EnumMap<>(Half.class);
    /** Resolved once per half: the Minimap's retries while its instance is not built only read
     *  a static field. */
    private final EnumMap<Half, XaeroMarkerBindings> bindings = new EnumMap<>(Half.class);
    private final XaeroSession.ClassResolver resolver;
    private final View view;
    /** Runs when a half becomes READY or stops being READY: the far-player preference's
     *  {@code enabled} reads the registered halves, so the prefs are re-sent. */
    private final Runnable onChanged;

    XaeroPlayerMarkers(XaeroSession.ClassResolver resolver, View view, Runnable onChanged) {
        this.resolver = resolver;
        this.view = view;
        this.onChanged = onChanged;
        for (Half half : Half.values()) this.states.put(half, MapMarkersStatus.Half.ABSENT);
    }

    // ---- lifecycle ----

    /** The mod is installed: its half registers on a coming client tick. */
    void installed(Half half) {
        if (this.states.get(half) == MapMarkersStatus.Half.ABSENT) this.states.put(half, MapMarkersStatus.Half.PENDING);
    }

    MapMarkersStatus.Half state(Half half) {
        return this.states.get(half);
    }

    boolean registered(Half half) {
        return this.states.get(half) == MapMarkersStatus.Half.READY;
    }

    /** Client tick: registers every pending half (once per JVM; the Minimap retries until its
     *  instance exists). Never throws. */
    void tick() {
        boolean any = false;
        for (Half half : Half.values()) {
            if (this.states.get(half) != MapMarkersStatus.Half.PENDING) continue;
            try {
                any |= tryRegister(half);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
                disable(half, "could not register with it (" + t + ")");
            }
        }
        if (any) notifyChanged();
    }

    private void notifyChanged() {
        try {
            this.onChanged.run();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            LSSLogger.debug("far-player preference re-send after a map marker change failed: " + t);
        }
    }

    private boolean tryRegister(Half half) throws Throwable {
        XaeroMarkerBindings bindings = this.bindings.get(half);
        if (bindings == null) {
            try {
                bindings = XaeroMarkerBindings.resolve(half, this.resolver);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                disable(half, "this version has a different player-tracker surface (" + e + ")");
                return false;
            }
            this.bindings.put(half, bindings);
        }
        Object manager = bindings.manager();
        if (manager == null) return false; // not built yet: retry next tick
        Object system = this.systems.get(half);
        if (system == null) {
            Object reader = Proxy.newProxyInstance(bindings.readerInterface.getClassLoader(),
                    new Class<?>[]{bindings.readerInterface}, new ReaderHandler(this, half));
            system = Proxy.newProxyInstance(bindings.systemInterface.getClassLoader(),
                    new Class<?>[]{bindings.systemInterface}, new SystemHandler(this, half, reader));
            this.systems.put(half, system);
        }
        bindings.register.invoke(manager, SYSTEM_ID, system);
        this.states.put(half, MapMarkersStatus.Half.READY);
        LSSLogger.info("Far players on maps: registered with " + half.label
                + " (markers show where the server allows them)");
        return true;
    }

    /** Turns one half off for the rest of the run, with one INFO line. */
    private void disable(Half half, String why) {
        if (this.states.get(half) == MapMarkersStatus.Half.FAILED) return;
        this.states.put(half, MapMarkersStatus.Half.FAILED);
        LSSLogger.info("Far players on maps: " + half.label + " markers are off: " + why);
    }

    /** JOIN and session end: no marker outlives its connection. */
    void clear() {
        this.markers.clear();
    }

    /** The system proxy of a half (tests: created once). */
    Object system(Half half) {
        return this.systems.get(half);
    }

    // ---- one map update ----

    /** The markers a half shows now (positions sampled at {@code view.nowMillis()}). */
    List<Marker> collect(Half half) {
        View v = this.view;
        if (this.states.get(half) != MapMarkersStatus.Half.READY) return List.of();
        if (!v.showOnMaps() || (v.serverBits() & half.serverBit) == 0) return List.of();
        FarPlayerClientTracker tracker = v.tracker();
        if (tracker == null || tracker.currentEpoch() == -1) return List.of(); // no roster on this connection
        Object key = v.levelDimensionKey();
        String dimension = tracker.dimension();
        if (key == null || dimension == null || !dimension.equals(v.levelDimensionId())) return List.of();
        // A player who left the roster loses their marker; one still on it keeps the same object,
        // also across a full roster (re-bound before their next update).
        this.markers.keySet().removeIf(uuid -> !tracker.onRoster(uuid));
        Collection<FarPlayerClientTracker.TrackedFarPlayer> tracked = tracker.trackedView();
        UUID local = v.localPlayer();
        long now = v.nowMillis();
        var out = new ArrayList<Marker>(tracked.size());
        for (var player : tracked) {
            UUID uuid = player.uuid();
            if (uuid == null || uuid.equals(local)) continue;
            if (player.latest() == null || (player.latest().poseFlags() & FarPlayerWire.POSE_SNEAK) != 0) continue;
            if (v.hiddenByTeam(player.name())) continue;
            if (half == Half.MINIMAP && v.entityPresent(uuid)) continue;
            var sample = player.motion().sample(now);
            Marker marker = this.markers.computeIfAbsent(uuid, Marker::new);
            marker.x = sample.x();
            marker.y = sample.y();
            marker.z = sample.z();
            marker.dimension = key;
            out.add(marker);
        }
        return out;
    }

    /** What a handler returns when it cannot answer: never null where Xaero would dereference. */
    static Object fallback(Class<?> type) {
        if (type == double.class) return 0.0;
        if (type == float.class) return 0.0f;
        if (type == long.class) return 0L;
        if (type == int.class) return 0;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        if (type == boolean.class) return false;
        if (type == Iterator.class) return Collections.emptyIterator();
        return null;
    }

    private Object objectMethod(Object proxy, Method method, Object[] args, String label) {
        return switch (method.getName()) {
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> args != null && args.length == 1 && proxy == args[0];
            case "toString" -> label;
            default -> fallback(method.getReturnType());
        };
    }

    /** A failure inside a handler: that half goes dark (empty from now on), one INFO line. */
    private Object failed(Half half, Method method, Throwable t) {
        if (t instanceof VirtualMachineError vme) throw vme;
        boolean wasReady = registered(half);
        disable(half, "an update failed (" + t + ")");
        // The subscription may rest on this half alone: re-send the prefs so it drops.
        if (wasReady) notifyChanged();
        return fallback(method.getReturnType());
    }

    private static final class SystemHandler implements InvocationHandler {
        private final XaeroPlayerMarkers owner;
        private final Half half;
        private final Object reader;

        SystemHandler(XaeroPlayerMarkers owner, Half half, Object reader) {
            this.owner = owner;
            this.half = half;
            this.reader = reader;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            try {
                return switch (method.getName()) {
                    case "getReader" -> this.reader;
                    case "getTrackedPlayerIterator" -> List.<Object>copyOf(this.owner.collect(this.half)).iterator();
                    default -> this.owner.objectMethod(proxy, method, args, "LSS far players (" + this.half.label + ")");
                };
            } catch (Throwable t) {
                return this.owner.failed(this.half, method, t);
            }
        }
    }

    private static final class ReaderHandler implements InvocationHandler {
        private final XaeroPlayerMarkers owner;
        private final Half half;

        ReaderHandler(XaeroPlayerMarkers owner, Half half) {
            this.owner = owner;
            this.half = half;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            try {
                if (args != null && args.length == 1 && args[0] instanceof Marker marker) {
                    switch (method.getName()) {
                        case "getId": return marker.uuid;
                        case "getX": return marker.x;
                        case "getY": return marker.y;
                        case "getZ": return marker.z;
                        case "getDimension": return marker.dimension;
                        default: break;
                    }
                }
                return this.owner.objectMethod(proxy, method, args, "LSS far-player reader (" + this.half.label + ")");
            } catch (Throwable t) {
                return this.owner.failed(this.half, method, t);
            }
        }
    }

    // ---- production facade (ModCompat and the far-player glue call these) ----

    private static volatile XaeroPlayerMarkers instance;

    /** Client init: which halves are installed (the mod ids; the fair-play Minimap too). */
    static void init(boolean worldMapInstalled, boolean minimapInstalled) {
        if (!worldMapInstalled && !minimapInstalled) return;
        var markers = new XaeroPlayerMarkers(
                name -> Class.forName(name, false, XaeroPlayerMarkers.class.getClassLoader()),
                ProductionView.INSTANCE,
                dev.vox.lss.networking.client.FarPlayerClientSupport::onMapMarkersRegistered);
        if (worldMapInstalled) markers.installed(Half.WORLD_MAP);
        if (minimapInstalled) markers.installed(Half.MINIMAP);
        instance = markers;
    }

    /** Client tick (main thread). */
    static void clientTick() {
        var markers = instance;
        if (markers != null) markers.tick();
    }

    /** JOIN and session end (main thread). */
    public static void clearMarkers() {
        var markers = instance;
        if (markers != null) markers.clear();
    }

    /** Whether a half is registered with its map (the far-player preference rule, plan §3.5). */
    public static boolean isRegistered(Half half) {
        var markers = instance;
        return markers != null && markers.registered(half);
    }

    /** A half's state for {@code /lss status}. */
    public static MapMarkersStatus.Half status(Half half) {
        var markers = instance;
        return markers == null ? MapMarkersStatus.Half.ABSENT : markers.state(half);
    }

    /** The game's answers, read on the client thread at each map update. */
    private enum ProductionView implements View {
        INSTANCE;

        @Override
        public boolean showOnMaps() {
            return dev.vox.lss.config.LSSClientConfig.CONFIG.farPlayersShowOnMaps();
        }

        @Override
        public int serverBits() {
            return dev.vox.lss.networking.client.ClientNetGlue.serverFarPlayerMapBits();
        }

        @Override
        public FarPlayerClientTracker tracker() {
            return dev.vox.lss.networking.client.FarPlayerClientSupport.trackerForMaps();
        }

        @Override
        public Object levelDimensionKey() {
            var level = net.minecraft.client.Minecraft.getInstance().level;
            return level == null ? null : level.dimension();
        }

        @Override
        public String levelDimensionId() {
            var level = net.minecraft.client.Minecraft.getInstance().level;
            // 1.21.1 line: ResourceKey.location() (identifier() from 1.21.11).
            return level == null ? null : level.dimension().location().toString();
        }

        @Override
        public UUID localPlayer() {
            var player = net.minecraft.client.Minecraft.getInstance().player;
            return player == null ? null : player.getUUID();
        }

        @Override
        public boolean hiddenByTeam(String name) {
            var mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.level == null) return false;
            var own = mc.player == null ? null : mc.player.getTeam();
            return dev.vox.lss.networking.client.FarPlayerNameTagRule.hiddenByTeam(mc.level.getScoreboard(), name, own);
        }

        @Override
        public boolean entityPresent(UUID uuid) {
            var level = net.minecraft.client.Minecraft.getInstance().level;
            return level != null && level.getPlayerByUUID(uuid) != null;
        }

        @Override
        public long nowMillis() {
            return dev.vox.lss.networking.client.FarPlayerClientSupport.monotonicMillis();
        }
    }
}
