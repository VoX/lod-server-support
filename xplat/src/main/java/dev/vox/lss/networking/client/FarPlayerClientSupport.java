package dev.vox.lss.networking.client;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.farplayers.FarPlayerClientTracker;
import dev.vox.lss.common.farplayers.FarPlayerWire;
import dev.vox.lss.config.LSSClientConfig;

/**
 * The client half of far players, phase A (E1, FARP §3.3 — tracker + prefs, no
 * rendering at E1; the E2 renderer consumes the tracker). ARMED since E2 (the
 * defaults flip, user decision 2026-08-12): the capability bit composes when the
 * config enables it and the soak/benchmark property gate passes. E1 shipped this
 * compiled false (the v0.10.0 transport-yield default-FALSE pattern).
 *
 * <p>R-5 (decided at E1): the tracker lives HERE, outside the request-manager
 * lifecycle — a mid-session SessionConfig re-push ({@code /lsslod reload})
 * rebuilds the manager while the server's subscription state survives untouched, so
 * rebuild-and-resubscribe would turn one distance reload on an N-player
 * server into N roster floods. Death sites: disconnect + the R-3 reset re-subscribe.
 */
public final class FarPlayerClientSupport {

    // Log-sweep hygiene (2026-08-13): per-column/per-frame failure sites aggregate to
    // one line/min — a persistent condition must not flood the client log.
    private static final dev.vox.lss.common.LogThrottle MALFORMED_FRAME_WARN =
            new dev.vox.lss.common.LogThrottle(60_000);

    /** Flipped true at E2 (the defaults decision — E1 shipped false/inert).
     *  Package-visible for the pin test. */
    static final boolean CLIENT_ARMED = true;

    private static final FarPlayerClientTracker TRACKER = new FarPlayerClientTracker();
    private static final FarPlayerPreferenceDelivery PREFERENCES = new FarPlayerPreferenceDelivery();

    static Object connectionIdentity() {
        var listener = net.minecraft.client.Minecraft.getInstance().getConnection();
        return listener == null ? null : listener.getConnection();
    }

    /**
     * JOIN (0.23.0 plan §2): "do not share my position" goes to the server as soon as its
     * preference channel exists, with or without a session; every other preference waits
     * for the session answer. Not in the player's own world.
     */
    static void onJoin(boolean ownWorld) {
        dev.vox.lss.compat.XaeroPlayerMarkers.clearMarkers();
        PREFERENCES.joined(connectionIdentity(), !ownWorld);
        maybeSendPrefs();
    }

    /** A Xaero map half finished registering, or a registered half failed (far players on maps
     *  plan §3.6): either can change what {@code enabled} asks for, and a registration may land
     *  after the session's prefs send. */
    public static void onMapMarkersRegistered() {
        maybeSendPrefs();
    }

    static void onSessionReady() {
        PREFERENCES.sessionReady(connectionIdentity());
        maybeSendPrefs();
    }

    static void tickPreferenceRetry() {
        PREFERENCES.tick(connectionIdentity(), FarPlayerClientSupport::enqueuePreference);
    }

    /** The translation key of the line that follows a settings save: what the server now
     *  knows about "Share My Position". */
    public static String preferenceMessageKey() {
        return switch (PREFERENCES.report(currentPrefs())) {
            case SENT -> "lss.settings.privacy_sent";
            case OPT_OUT_SENT -> "lss.settings.privacy_opt_out_sent";
            case OPT_OUT_KEPT -> "lss.settings.privacy_opt_out_kept";
            case NOT_SENT -> "lss.settings.privacy_no_channel";
            case RETRYING -> "lss.settings.privacy_pending";
        };
    }

    /** Whether the last prefs frame sent asked for far players (release review 0.26.0). */
    private static volatile boolean framesWanted = true;

    /**
     * A prefs frame was sent (release review 0.26.0). After a "no" the server stops sending
     * without clearing this client's roster, so the tracker is cleared here and frames still in
     * flight are dropped until a "yes"; the server answers every prefs receipt with a full
     * roster, which repopulates (at most one per 5 s, so a quick off-on shows nothing for up to
     * that long). Without this, turning markers (or the renderer) back on showed the frozen old
     * positions until that roster arrived. Only a send that went counts: a failed "no" leaves the
     * server subscribed, and its frames must keep applying (fold read).
     */
    static void notePrefsSent(boolean enabled) {
        framesWanted = enabled;
        if (!enabled) {
            dev.vox.lss.compat.XaeroPlayerMarkers.clearMarkers();
            TRACKER.clear();
        }
    }

    private static FarPlayerPreferenceDelivery.Outcome enqueuePreference(FarPlayerWire.Prefs prefs) {
        return sendPrefs(prefs, p -> FarPlayerPreferenceDelivery.Outcome.valueOf(dev.vox.lss.platform.LoaderServices.get()
                .enqueueToServer(new dev.vox.lss.networking.payloads.FarPlayerPrefsC2SPayload(FarPlayerWire.encodePrefs(p))).name()));
    }

    /** The send, then {@link #notePrefsSent} only when it went (client thread; frames hop to it,
     *  so none lands in between). */
    static FarPlayerPreferenceDelivery.Outcome sendPrefs(FarPlayerWire.Prefs prefs,
            java.util.function.Function<FarPlayerWire.Prefs, FarPlayerPreferenceDelivery.Outcome> enqueue) {
        var outcome = enqueue.apply(prefs);
        if (outcome == FarPlayerPreferenceDelivery.Outcome.SENT) notePrefsSent(prefs.enabled());
        return outcome;
    }

    /** The handshake-composition term. The soak/benchmark property gate (FARP §3.3):
     *  those clients are full Loom clients distinguished only by the system
     *  properties — without the explicit check they would subscribe and shift soak
     *  baselines. DELIBERATELY independent of {@code farPlayersEnabled} (E2 review
     *  M2, both reviewers): the subscription is the PREFS CARRIER — a client whose
     *  master toggle is off but whose shareSelf opt-out is set must still deliver
     *  that opt-out, and the server already skips serving disabled subscribers
     *  before any frame work. Coupling the bit to `enabled` made "turn everything
     *  off" strand the opt-out: MORE visible, not less. */
    public static int capabilityBit() {
        return capabilityBitFor(CLIENT_ARMED,
                Boolean.getBoolean("lss.soak"), Boolean.getBoolean("lss.benchmark"));
    }

    /** Pure form for the Tier 1 property-gate pin. */
    static int capabilityBitFor(boolean armed, boolean soakJvm, boolean benchmarkJvm) {
        if (!armed || soakJvm || benchmarkJvm) return 0;
        return LSSConstants.CAPABILITY_FAR_PLAYERS;
    }

    /** Explicit reload attempts privacy delivery before retiring acquisition. */
    public static void onClientConfigChanged() {
        maybeSendPrefs();
    }

    /** Monotonic millis for motion state (E2 review m6): wall clock steps freeze or
     *  teleport every proxy; nanoTime is the monotonic source. All motion writers
     *  and samplers must use THIS. */
    public static long monotonicMillis() {
        return System.nanoTime() / 1_000_000L;
    }

    /** Local visibility is an explicit setting, independent of sharing consent. */
    public static boolean effectiveFarPlayersEnabled() {
        return LSSClientConfig.CONFIG.farPlayersEnabled();
    }

    /**
     * Prefs send, once per session unless changed (the {@code lss:client_info} sidecar
     * guard doctrine per R-7: a v0.11.0 client reaches PRE-v0.11.0 servers that never
     * registered the channel — containment, and the send must never take the session
     * down). Call sites: session-config receipt (post-handshake) and the R-3 reset
     * re-subscribe. No-op while the capability bit is not composed.
     */
    static void maybeSendPrefs() {
        if (capabilityBit() == 0) return;
        PREFERENCES.accept(connectionIdentity(), currentPrefs(), FarPlayerClientSupport::enqueuePreference);
    }

    /** The preference frame the settings now ask for. A settings file that failed to load
     *  reads as "do not share" (the inactive settings), which is the safe side. */
    private static FarPlayerWire.Prefs currentPrefs() {
        var config = LSSClientConfig.CONFIG.snapshot().farPlayers();
        boolean enabled = prefsEnabled(config.enabled(), FarPlayerRenderer.RENDER_AVAILABLE,
                config.showOnMaps(), ClientNetGlue.serverFarPlayerMapBits(),
                dev.vox.lss.compat.XaeroPlayerMarkers.isRegistered(dev.vox.lss.compat.XaeroPlayerMarkers.Half.WORLD_MAP),
                dev.vox.lss.compat.XaeroPlayerMarkers.isRegistered(dev.vox.lss.compat.XaeroPlayerMarkers.Half.MINIMAP));
        return new FarPlayerWire.Prefs(enabled,
                config.distance().maxBlocks(), config.distance().minBlocks(),
                config.sharing().enabled(), config.sharing().maxDistanceBlocks());
    }

    /**
     * Whether this client asks the server for far-player frames (far players on maps plan §3.5):
     * something here shows them — the renderer, where this loader has one and its toggle is on,
     * or a registered Xaero map the server allows markers on, while Show on Maps is on. The first
     * term also keeps a client without a renderer (NeoForge 26.3) from subscribing to frames it
     * cannot draw. Sharing is separate: the prefs frame carries it whatever this says.
     */
    static boolean prefsEnabled(boolean rendererToggle, boolean renderAvailable, boolean showOnMaps,
                                int serverMapBits, boolean worldMapRegistered, boolean minimapRegistered) {
        boolean worldMap = worldMapRegistered
                && (serverMapBits & dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_WORLD_MAP) != 0;
        boolean minimap = minimapRegistered
                && (serverMapBits & dev.vox.lss.common.LSSConstants.SESSION_FLAG_FAR_PLAYER_MINIMAP) != 0;
        return (rendererToggle && renderAvailable) || (showOnMaps && (worldMap || minimap));
    }

    /** Roster frame, main client thread (the receiver hops before calling). */
    static void onRosterFrame(byte[] body) {
        if (!framesWanted) return; // unsubscribed: a frame still in flight (notePrefsSent)
        try {
            TRACKER.onRoster(FarPlayerWire.decodeRoster(body));
        } catch (Exception e) {
            long n = MALFORMED_FRAME_WARN.recordAndTryAcquire(System.nanoTime() / 1_000_000);
            if (n > 0) {
                LSSLogger.warn("Malformed far-player roster frame — ignored (" + e + "; " + n
                        + " malformed frame(s) since the last report)");
            }
        }
    }

    /** Updates frame, main client thread. */
    static void onUpdatesFrame(byte[] body) {
        if (!framesWanted) return; // unsubscribed: a frame still in flight (notePrefsSent)
        try {
            TRACKER.onUpdates(FarPlayerWire.decodeUpdates(body), monotonicMillis());
        } catch (Exception e) {
            long n = MALFORMED_FRAME_WARN.recordAndTryAcquire(System.nanoTime() / 1_000_000);
            if (n > 0) {
                LSSLogger.warn("Malformed far-player updates frame — ignored (" + e + "; " + n
                        + " malformed frame(s) since the last report)");
            }
        }
    }

    /**
     * Called at every handshake SEND (review M3): a re-handshake — the v16 discovery
     * re-announce, a /reload re-attach, a LAN promote — starts a fresh server-side
     * session whose subscription state is new, so a surviving latch would suppress the
     * prefs send that triggers the first roster. Clearing here keeps maybeSendPrefs's
     * once-unless-changed guard scoped to ONE server session, which is its contract.
     */
    static void onHandshakeSent() {
        PREFERENCES.handshake();
    }

    /** Disconnect: the tracker + the prefs-sent latch + the renderer's proxy set die
     *  with the connection.
     *
     *  <p>FORWARD CONSTRAINT (N-1b review): {@code FarPlayerRenderer} is a PER-LOADER
     *  class this xplat file compiles against — a coupling XplatLoaderPurityTest cannot
     *  see (it scans loader-API packages, not module homes). Every loader module that
     *  compiles xplat must ship a same-FQN {@code FarPlayerRenderer} exposing
     *  {@code clearInstance()} (both the Fabric and — since v0.14.0 — the live NeoForge
     *  renderer satisfy this; a render-path-cut no-op variant would too). */
    static void onSessionEnd() {
        dev.vox.lss.compat.XaeroPlayerMarkers.clearMarkers();
        TRACKER.clear();
        PREFERENCES.clear();
        framesWanted = true;
        FarPlayerRenderer.clearInstance();
    }

    /**
     * The R-3 reset re-subscribe (fills stage D's marked seam in ResetCoordinator):
     * clear the tracker + seen-epoch state AND re-send prefs — the server answers ANY
     * prefs receipt with a bumped-epoch full roster, which repopulates. A bare tracker
     * clear without the prefs re-send would strand the client (the reason R-3 rejected
     * it). Inert while unsubscribed (the send no-ops).
     */
    public static void resetAndResubscribe() {
        TRACKER.clear();
        PREFERENCES.invalidateSent();
        maybeSendPrefs();
    }

    static FarPlayerClientTracker tracker() {
        return TRACKER;
    }

    /** The tracker, for the Xaero map markers (main client thread, read-only use). */
    public static FarPlayerClientTracker trackerForMaps() {
        return TRACKER;
    }

    private FarPlayerClientSupport() {}
}
