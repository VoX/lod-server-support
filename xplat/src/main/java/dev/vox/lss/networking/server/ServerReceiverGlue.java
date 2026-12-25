package dev.vox.lss.networking.server;

import dev.vox.lss.common.Brand;
import dev.vox.lss.common.FaultCounters;
import dev.vox.lss.common.HandshakeGate;
import dev.vox.lss.common.PlayerServiceGate;
import dev.vox.lss.common.ServiceGateState;
import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.config.LSSServerConfig;
import dev.vox.lss.networking.payloads.HandshakeC2SPayload;
import dev.vox.lss.networking.payloads.SessionConfigS2CPayload;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The loader-neutral RECEIVER BODIES behind each loader's networking glue
 * (N-2, neoforge-support-plan.md §1.1): handshake policy dispatch, the dirty
 * save-hook body, the client_info sidecar facts, and the far-player prefs
 * ingress. Extracted VERBATIM from the Fabric {@code LSSServerNetworking}
 * (which keeps delegating statics so every existing test/gametest signature
 * survives) so the NeoForge module reuses this layer instead of drifting a
 * textual twin — {@code HandshakeGate} owns the policy ladder; this class owns
 * the glue AROUND it (logging, service calls, reply construction).
 *
 * <p>Per-loader responsibilities that deliberately stay OUT of this class:
 * event/receiver registration, the static service holder, LAN startup, and the
 * reply transport (the {@link SessionConfigResponder} the loader passes in).
 */
public final class ServerReceiverGlue {

    private ServerReceiverGlue() {
    }

    // Dimension strings for the save hook, cached per ResourceKey: Identifier.toString
    // allocates, and the hook runs on every committed chunk save. Keyed by the
    // lightweight interned ResourceKey (never the ServerLevel — that would pin departed
    // worlds); bounded by the distinct dimensions a JVM ever loads.
    private static final ConcurrentHashMap<ResourceKey<Level>, String> DIMENSION_STRINGS =
            new ConcurrentHashMap<>();

    // lss:client_info sidecar facts (XVER §2.2): the client's MC data version, keyed by
    // UUID, swept at disconnect. Absence = legacy client (no sidecar channel). Consumed
    // as diagnostics + the C5 Via-guard input.
    private static final ConcurrentHashMap<java.util.UUID, Integer> CLIENT_DATA_VERSIONS =
            new ConcurrentHashMap<>();

    /** The client's announced MC data version, or null for a legacy client. */
    public static Integer clientDataVersion(java.util.UUID uuid) {
        return CLIENT_DATA_VERSIONS.get(uuid);
    }

    /** lss:client_info receiver body — recorded at the network level. */
    public static void recordClientInfo(java.util.UUID uuid, int dataVersion) {
        CLIENT_DATA_VERSIONS.put(uuid, dataVersion);
    }

    /** Disconnect sweep: the sidecar fact dies with the connection. */
    public static void sweepClientInfo(java.util.UUID uuid) {
        CLIENT_DATA_VERSIONS.remove(uuid);
    }

    /** Server-stop sweep: sidecar facts die with the server (integrated-server world
     *  cycles would otherwise accrete entries across sessions — review C1-9). */
    public static void clearClientInfo() {
        CLIENT_DATA_VERSIONS.clear();
        clearPendingLoadSeeds();
    }

    /**
     * The dirty-detection hook body (each loader's {@code ChunkSaveDataHook} mixin —
     * the copyOf choke point vanilla's {@code ChunkMap.save} and Moonrise's replacement
     * save pipeline both call; issue #69). Runs on whatever thread legally snapshots
     * the live chunk for saving — the same access domain {@code copyOf} itself needs,
     * so reading section content here is safe wherever the call is legal.
     *
     * <p>Only FULL chunks: a ProtoChunk save during generation has no LOD-servable
     * content yet (re-requesting it reads "not found" and escalates to generation), and
     * the completed chunk reaches clients through the generation serve path. The
     * {@code enabled=false} gate also lives here: the service tick (and so the
     * dirty-broadcast drain) is disabled, so marking would grow the tracker without
     * bound — and the content hash serializes the column on every save for nothing.
     * Vanilla re-saves loaded chunks for metadata alone (inhabitedTime), so a save is
     * not evidence of change — only hash-confirmed content edits mark dirty.
     *
     * <p>Nothing thrown here may reach the caller, because the caller is the save.
     * Vanilla's {@code ChunkMap.save} has already cleared the chunk's unsaved flag
     * ({@code tryMarkSaved}) when it calls {@code copyOf}, and it gives the save up on
     * any exception from there ({@code reportChunkSaveFailure}); Moonrise's
     * {@code saveChunk} catches whatever is thrown, logs it and schedules no write.
     * A save that does not happen leaves the old chunk on disk, and a world that rolls
     * back while a player's inventory does not is how items get duplicated. A failure
     * is counted as {@code save.hook} in diag and the save goes on. Pinned by
     * {@code ChunkHookContainmentTest}.
     */
    public static void onChunkSaveData(ServerLevel level, ChunkAccess chunk,
                                       RequestProcessingService service) {
        try {
            observeChunkSave(level, chunk, service);
        } catch (Throwable failure) {
            forgetBaselineAfterFailure(level, chunk, service);
            surviveHookFailure(FaultCounters.Site.SAVE_HOOK, failure);
        }
    }

    /** The save hook failed somewhere between reading the chunk and telling anyone. If
     *  that was after the change detector stored the new hash and before the dirty mark,
     *  the edit would now count as already seen and no client would ever be told. So the
     *  chunk's baseline is dropped: its next save reads as changed and marks it. Best
     *  effort, and silent like the count: nothing here may reach the save either.
     *
     *  <p>What this cannot cover is a chunk with no next save before it unloads (the
     *  failing save was its last): its next load seeds whatever it holds then. A failure
     *  of the hash itself no longer comes here for that reason ({@link #observeChunkSave}
     *  marks it at once); what is left is a failure of the mark or of the store's delete,
     *  for which there is nothing more to try. */
    private static void forgetBaselineAfterFailure(ServerLevel level, ChunkAccess chunk,
                                                   RequestProcessingService service) {
        try {
            if (service == null || level == null || chunk == null) return;
            service.getDirtyContentFilter().forget(level.dimension().identifier().toString(),
                    chunk.getPos().x(), chunk.getPos().z());
        } catch (Throwable ignored) {
            // Whatever broke the hook may break this too.
        }
    }

    /** Counts a failure a chunk hook survived. Reporting must not throw either: an
     *  {@code OutOfMemoryError} can strike again while the log line is being built. */
    private static void surviveHookFailure(FaultCounters.Site site, Throwable failure) {
        try {
            FaultCounters.global().record(site, failure);
        } catch (Throwable ignored) {
            // The hook's caller must see nothing; the count is best effort.
        }
    }

    private static void observeChunkSave(ServerLevel level, ChunkAccess chunk,
                                         RequestProcessingService service) {
        if (!(chunk instanceof LevelChunk levelChunk)) return;
        if (service == null || !(service == null ? LSSServerConfig.CONFIG : service.settingsConfig()).enabled()) return;
        // Skip gate (2026-08-05 review P3 + the three-lens follow-up): see skipDirtyHash.
        if (skipDirtyHash(service.hasEverRegisteredPlayer(), service.getLodStore() != null,
                service.timestampCacheBootedEmpty())) return;
        String dimension = DIMENSION_STRINGS.computeIfAbsent(level.dimension(),
                key -> key.identifier().toString());
        DirtyContentFilter.SaveObservation obs;
        try {
            obs = service.getDirtyContentFilter().observeSave(level, levelChunk, dimension);
        } catch (Throwable failure) {
            // A save that could not be judged counts as changed. The change detector says so
            // itself for an exception out of the hash; an Error (a LinkageError from the
            // anti-xray binding, a StackOverflowError) passes it. Leaving that to the hook's
            // catch, which only drops the baseline so that the chunk's NEXT save marks it,
            // loses the edit when there is no next save: a chunk saved because it unloads is
            // seeded with its edited content at its next load, and from then on reads as
            // unchanged, so no client is told and the store keeps the older row.
            surviveHookFailure(FaultCounters.Site.SAVE_HOOK, failure);
            obs = DirtyContentFilter.SaveObservation.FAIL_OPEN;
        }
        if (obs.changed()) {
            service.getDirtyTracker().markDirty(dimension, chunk.getPos().x(), chunk.getPos().z());
            // Save-hook store bridge, DELETE-only (4-agent round R2-M2): the write-
            // through deposit this branch used to make could never survive — the same
            // mark it sets is drained by the broadcaster into the unconditional
            // dirty->store fan-out, whose tombstone strictly postdates the deposit's
            // enqueue, so every hook deposit died within one broadcast interval while
            // costing a compress+insert+delete and real shed pressure on the bounded
            // queue. The PROMPT delete is what carries the value: it closes the
            // up-to-10 s window in which the PRE-edit store row would keep serving hits
            // before the fan-out drain lands. Fresh bytes re-enter the store through
            // the dirty-broadcast re-serve's delivery-path deposit (which is what
            // actually re-warmed edited columns all along). Runs OUTSIDE the filter
            // monitor; tombstone put + control-queue add, safe off-main.
            applySaveObservationToStore(service.getLodStore(), dimension,
                    chunk.getPos().x(), chunk.getPos().z(), obs);
        }
    }

    /**
     * The chunk-LOAD seam body (xaero-scatter-remediation-plan.md WI-1b Option L; each
     * loader's chunk-load event — Fabric {@code ServerChunkEvents.CHUNK_LOAD}, NeoForge
     * {@code ChunkEvent.Load} — both fired from the FULL status task on the main thread,
     * with the light engine already holding the chunk's data). Seeds the dirty content
     * filter's baseline so the chunk's first metadata-only save no longer reads as a
     * content change (the first-observed-save storm). Same gates as the save hook: FULL
     * chunks only, service live + enabled, and the skip predicate below — a seed nobody
     * will ever be broadcast to is wasted serialization. Under a chunk system that never
     * fires the event the filter simply behaves as before (diag {@code seeded_load=}
     * reads 0 on a lively server — that is the live instrument).
     *
     * <p>{@code newlyGenerated} chunks are NOT seeded (panel fold, 2026-09-05): a
     * chunk another player's walk-in just generated must keep marking dirty at its
     * first save — that broadcast is the ONE revival path for a position a
     * gen-disabled server parked as NOT_GENERATED (CLAUDE.md's dirty-tracker contract),
     * and no client holds a never-served column, so the mark costs nothing. The flag
     * is fabric-api 4.x's third callback argument / NeoForge's {@code isNewChunk()};
     * the 2.x lifecycle module has no flag but fires {@code CHUNK_GENERATE} right after
     * {@code CHUNK_LOAD} for generated chunks — {@link #onChunkGenerated} forgets the
     * baseline the load just seeded.
     *
     * <p>Like the save hook, this runs inside the game's own work (the chunk's promotion
     * to FULL) and lets nothing out: a failure is counted as {@code load.hook} and the
     * chunk loads as if LSS were not there.
     */
    public static void onChunkLoaded(ServerLevel level, ChunkAccess chunk,
                                     RequestProcessingService service, boolean newlyGenerated) {
        try {
            seedChunkLoad(level, chunk, service, newlyGenerated);
        } catch (Throwable failure) {
            surviveHookFailure(FaultCounters.Site.LOAD_HOOK, failure);
        }
    }

    private static void seedChunkLoad(ServerLevel level, ChunkAccess chunk,
                                      RequestProcessingService service, boolean newlyGenerated) {
        if (!(chunk instanceof LevelChunk levelChunk)) return;
        if (newlyGenerated || !(service == null ? LSSServerConfig.CONFIG : service.settingsConfig()).enabled()) return;
        if (service == null || skipDirtyHash(service.hasEverRegisteredPlayer(),
                service.getLodStore() != null, service.timestampCacheBootedEmpty())) {
            // Nobody can seed yet: the persistent spawn set loads in prepareLevels BEFORE
            // SERVER_STARTED creates the service, and a server with no LSS client yet keeps
            // the skip gate shut — both would leave a storm FLOOR (review M1: ~25 spawn
            // chunks by default, unbounded under /forceload). Record the POSITION (no
            // serialization) and seed it when the flush site opens.
            recordPendingLoadSeed(level.dimension(), chunk.getPos().x(), chunk.getPos().z());
            return;
        }
        String dimension = DIMENSION_STRINGS.computeIfAbsent(level.dimension(),
                key -> key.identifier().toString());
        service.getDirtyContentFilter().seedLoaded(level, levelChunk, dimension);
    }

    /**
     * The 2.x-lifecycle-module twin of the {@code newlyGenerated} flag: fabric-api 2.6.x
     * fires {@code CHUNK_GENERATE} right after {@code CHUNK_LOAD} (same injection) for a
     * freshly generated chunk, so the baseline the load seeded a moment ago is forgotten
     * here and the chunk's first save marks dirty as it always did. A pending record is
     * dropped too. The 4.x/NeoForge loaders never call this (they skip the seed up front).
     */
    public static void onChunkGenerated(ServerLevel level, ChunkAccess chunk,
                                        RequestProcessingService service) {
        try {
            forgetGeneratedChunk(level, chunk, service);
        } catch (Throwable failure) {
            surviveHookFailure(FaultCounters.Site.LOAD_HOOK, failure);
        }
    }

    private static void forgetGeneratedChunk(ServerLevel level, ChunkAccess chunk,
                                             RequestProcessingService service) {
        if (!(chunk instanceof LevelChunk)) return;
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        synchronized (PENDING_LOAD_SEEDS) {
            var set = PENDING_LOAD_SEEDS.get(level.dimension());
            if (set != null && set.remove(dev.vox.lss.common.PositionUtil.packPosition(cx, cz))) {
                pendingLoadSeedCount--;
            }
        }
        if (service == null || !(service == null ? LSSServerConfig.CONFIG : service.settingsConfig()).enabled()) return;
        String dimension = DIMENSION_STRINGS.computeIfAbsent(level.dimension(),
                key -> key.identifier().toString());
        service.getDirtyContentFilter().forget(dimension, cx, cz);
    }

    /** Positions loaded while no one could seed them (see {@link #onChunkLoaded}); per
     *  dimension, bounded. Main-thread by both loaders' event contracts, but guarded by
     *  the map's own monitor anyway (review fold: an off-main chunk system must corrupt
     *  nothing, and the cost is nil — these run only while the gate is shut). Cleared
     *  with the server's other sidecar facts. */
    private static final java.util.Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet>
            PENDING_LOAD_SEEDS = new java.util.HashMap<>();
    /** Past this many recorded positions the excess stays unseeded (one spurious mark
     *  each at its first save — today's behavior) rather than growing without bound on
     *  a server that never sees an LSS client. Sized so the one-time flush (a column
     *  serialization each, ~30-60 µs) stays around 100 ms on the tick thread. */
    static final int MAX_PENDING_LOAD_SEEDS = 2048;
    private static int pendingLoadSeedCount; // under PENDING_LOAD_SEEDS

    static void recordPendingLoadSeed(ResourceKey<Level> dimension, int cx, int cz) {
        synchronized (PENDING_LOAD_SEEDS) {
            if (pendingLoadSeedCount >= MAX_PENDING_LOAD_SEEDS) return;
            var set = PENDING_LOAD_SEEDS.computeIfAbsent(dimension,
                    k -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet());
            if (set.add(dev.vox.lss.common.PositionUtil.packPosition(cx, cz))) pendingLoadSeedCount++;
        }
    }

    public static int pendingLoadSeedCount() {
        synchronized (PENDING_LOAD_SEEDS) {
            return pendingLoadSeedCount;
        }
    }

    public static void clearPendingLoadSeeds() {
        synchronized (PENDING_LOAD_SEEDS) {
            PENDING_LOAD_SEEDS.clear();
            pendingLoadSeedCount = 0;
        }
    }

    /**
     * Seed every recorded position that is STILL loaded (resolved through the public
     * {@code getChunkNow} — chunk-system-proof, no holder enumeration) and forget the
     * rest. Called where seeding becomes possible: right after the loaders construct the
     * service (SERVER_STARTED / the LAN publish) and when the first registration opens
     * the skip gate. Main thread. While the gate is still shut nothing is flushed — the
     * set keeps recording. @return how many chunks were seeded.
     */
    public static int flushPendingLoadSeeds(net.minecraft.server.MinecraftServer server,
                                            RequestProcessingService service) {
        if (service == null || !(service == null ? LSSServerConfig.CONFIG : service.settingsConfig()).enabled()) return 0;
        if (skipDirtyHash(service.hasEverRegisteredPlayer(), service.getLodStore() != null,
                service.timestampCacheBootedEmpty())) return 0;
        java.util.Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet> pending;
        synchronized (PENDING_LOAD_SEEDS) {
            if (pendingLoadSeedCount == 0) return 0;
            pending = new java.util.HashMap<>(PENDING_LOAD_SEEDS); // snapshot; seed outside the monitor
            PENDING_LOAD_SEEDS.clear();
            pendingLoadSeedCount = 0;
        }
        int seeded = 0;
        var filter = service.getDirtyContentFilter();
        for (var e : pending.entrySet()) {
            ServerLevel level = server.getLevel(e.getKey());
            if (level == null) continue;
            String dimension = DIMENSION_STRINGS.computeIfAbsent(e.getKey(),
                    key -> key.identifier().toString());
            var it = e.getValue().iterator();
            while (it.hasNext()) {
                long packed = it.nextLong();
                LevelChunk chunk = level.getChunkSource().getChunkNow(
                        dev.vox.lss.common.PositionUtil.unpackX(packed),
                        dev.vox.lss.common.PositionUtil.unpackZ(packed));
                if (chunk == null) continue; // unloaded since: its reload records again
                filter.seedLoaded(level, chunk, dimension);
                seeded++;
            }
        }
        if (seeded > 0) {
            LSSLogger.info("Dirty content filter: seeded " + seeded + " already-loaded chunk(s)");
        }
        return seeded;
    }

    /**
     * The review-P3 skip-gate predicate, pure so the truth table is pinnable (three-lens
     * review, test-adequacy MAJOR). Skip the dirty-content serialize+hash only while ALL
     * three hold:
     * <ul>
     *   <li>no LSS client has EVER registered this session (one-way latch — session
     *       state like held columns outlives its player, so the hash must resume forever
     *       after the first join);</li>
     *   <li>the store is inert (with a store, a skipped online edit would leave a
     *       pre-edit store row serving hits all session — Fabric sweeps at boot only);</li>
     *   <li>the persisted timestamp cache BOOTED EMPTY (correctness MAJOR:
     *       {@code <world>/data/lss-timestamps.bin} survives restarts, so a server that
     *       served clients last session boots with stamps a pre-first-join edit must
     *       invalidate — else a warm rejoin draws up_to_date for pre-edit terrain).</li>
     * </ul>
     * Under the full conjunction nothing the hash maintains is observable: no cache
     * stamps on any boot, no client-held columns, no store rows, and dirty marks with no
     * audience. A server running LSS with no LSS-playing users otherwise paid a
     * serialize+hash per chunk save forever (~30-60 µs each; 10-40 ms per save-all).
     * Accepted cost once a client DOES join: skip-era positions have no stored hash, so
     * their first post-join save reads absent-hash → changed → one spurious dirty
     * mark+broadcast each (bounded by loaded chunks, drained per interval).
     */
    public static boolean skipDirtyHash(boolean everRegistered, boolean storePresent,
                                        boolean timestampCacheBootedEmpty) {
        return !everRegistered && !storePresent && timestampCacheBootedEmpty;
    }

    /** The save-hook -> store bridge, extracted for direct testing: a content-changing
     *  save DELETES the position's store row (see onChunkSaveData — the old write-
     *  through deposit was provably always dead on arrival; delete-only keeps the
     *  stale-row-closure without the doomed work). Covers the serializer fail-open
     *  case by construction: changed-but-undepositable also just deletes. */
    public static void applySaveObservationToStore(dev.vox.lss.common.store.LodStoreService store,
                                                   String dimension, int cx, int cz,
                                                   DirtyContentFilter.SaveObservation obs) {
        if (store == null || !obs.changed()) return;
        store.delete(dimension, dev.vox.lss.common.PositionUtil.packPosition(cx, cz));
    }

    /** Reply hook for {@link #handleHandshake}; each loader wires its payload send. */
    @FunctionalInterface
    public interface SessionConfigResponder {
        void send(SessionConfigS2CPayload reply);
    }

    /**
     * The handshake receiver body, extracted so gametests can drive crafted frames through
     * the real call-site policy — gate evaluation, reply field wiring, registration — against
     * an explicit service and a recording responder (a caps=0 frame must reply without
     * registering, a foreign-version frame must produce zero reply frames). Production
     * behavior is unchanged: each loader's registered receiver calls this with the live
     * service and a real network sender.
     */
    public static void handleHandshake(HandshakeC2SPayload payload, ServerPlayer player,
                                       RequestProcessingService service,
                                       SessionConfigResponder responder) {
        // XVER §7: consult Via for the client's REAL protocol (a legacy LSS handshake
        // carries no MC version). Captured once so the log line and the gate see the
        // same number; the ternary keeps a disabled guard from ever triggering
        // resolution. Deliberately consulted for v20 handshakes too (the gate discards
        // it there) — the answer is future diagnostics, and the probe is one cached
        // MethodHandle invoke per join (review m12, kept with rationale).
        var config = service == null ? LSSServerConfig.CONFIG : service.settingsConfig();
        int viaProtocol = config.enableViaMismatchGuard()
                ? dev.vox.lss.common.compat.ViaProbe.playerProtocol(player.getUUID())
                : dev.vox.lss.common.compat.ViaProbe.NO_SIGNAL;
        handleHandshake(payload, player, service, responder,
                viaProtocol, SharedConstants.getProtocolVersion(),
                serviceGateFor(player, service));
    }

    /**
     * The grant sweep's re-offer entry (service-permission-gate-plan.md §2.3): the SAME
     * production ladder and real gate as the receivers' 4-arg entry, except that a
     * map-policy refusal on a replay never sends the chat line (map-policy plan A3.3 —
     * the line belongs to the handshake refusal and the arm sweep only).
     */
    public static void replayHandshake(HandshakeC2SPayload payload, ServerPlayer player,
                                       RequestProcessingService service,
                                       SessionConfigResponder responder) {
        var config = service == null ? LSSServerConfig.CONFIG : service.settingsConfig();
        int viaProtocol = config.enableViaMismatchGuard()
                ? dev.vox.lss.common.compat.ViaProbe.playerProtocol(player.getUUID())
                : dev.vox.lss.common.compat.ViaProbe.NO_SIGNAL;
        handleHandshake(payload, player, service, responder,
                viaProtocol, SharedConstants.getProtocolVersion(),
                serviceGateFor(player, service, true));
    }

    /**
     * The production {@link PlayerServiceGate} for the shared receivers
     * (service-permission-gate-plan.md §2.2): the permission read goes through the
     * {@code LoaderServices.checkPermission} seam (Fabric's reflective
     * fabric-permissions-api bridge / NeoForge's native nodes — every failure shape
     * answers the passed default TRUE: fail-open, serve), the log latch and the
     * denied-handshake memo live on the service's {@link ServiceGateState}, and a
     * denied re-handshake of an already-REGISTERED player unregisters inline (this
     * runs on the server thread — the same thread registerPlayer runs on).
     * Extracted static so it is source-pinnable — a hard-coded {@code true} here
     * would make the whole feature inert on two loaders with every core test green.
     */
    static PlayerServiceGate serviceGateFor(ServerPlayer player,
                                            RequestProcessingService service) {
        return serviceGateFor(player, service, false);
    }

    /** @param replay the grant sweep's re-offer: a map-policy refusal sends the chat line
     *                only when it is a MAP_POLICY transition (review fold A6 — a player
     *                permission-denied first and granted while the policy is armed lands
     *                here and has never seen the line; the per-connection latch prevents
     *                repeats) */
    static PlayerServiceGate serviceGateFor(ServerPlayer player,
                                            RequestProcessingService service,
                                            boolean replay) {
        return new PlayerServiceGate() {
            @Override
            public boolean hasPermission(String node) {
                return dev.vox.lss.platform.LoaderServices.get()
                        .checkPermission(player, node, true);
            }

            @Override
            public boolean claimDenialLog() {
                return service != null
                        && service.getServiceGateState().claimDenialLog(player.getUUID());
            }

            @Override
            public void onServiceDenied(int protocolVersion, int capabilities) {
                if (service == null) return; // unreachable: the conjunction requires servicePresent
                service.getServiceGateState().rememberDenied(player.getUUID(),
                        player.getName().getString(), protocolVersion, capabilities);
                // A live registration does not survive a permission denial (an ADMIN
                // fact, unlike the protocol facts the keeps-registration rungs cover):
                // the enabled=false reply just sent is the client's disarm, and the
                // composite here is the same trio the departed-player sweep runs.
                service.unregisterForServiceGate(player.getUUID());
            }

            @Override
            public boolean onMapPolicyRefused(int protocolVersion, int capabilities) {
                if (service == null) return false; // no service: nothing to remember
                // Map-policy plan A3.2: the memo deposit (reason MAP_POLICY — a disarm
                // re-offers through the grant sweep), the once-per-connection chat line
                // (from a replay only on a MAP_POLICY transition), then the unregistration
                // composite for a live session re-handshaking while the policy is armed
                // (no-op otherwise).
                boolean transition = service.getServiceGateState().rememberDenied(
                        player.getUUID(), player.getName().getString(), protocolVersion,
                        capabilities, dev.vox.lss.common.ServiceGateState.REASON_MAP_POLICY);
                if (!replay || transition) service.noticeMapPolicyRefusal(player);
                service.unregisterForServiceGate(player.getUUID());
                return transition;
            }

            @Override
            public boolean mapIngestionExempt() {
                // Map-ingestion permission plan §3.1: FAIL-CLOSED, and the service's own
                // read (one seam for the handshake, the replay and the sweeps).
                return service != null ? service.mapIngestionExempt(player)
                        : RequestProcessingService.mapIngestionExemptViaLoader(player);
            }
        };
    }

    /** The Via-signal seam (review MAJOR-2, mirroring the Paper overload pair): the
     *  probe read happens in the caller above, so a gametest can force a mismatch
     *  through the PRODUCTION ladder — without this seam no test JVM can produce a
     *  VIA_MISMATCH at all (no real Via in any tier). */
    public static void handleHandshake(HandshakeC2SPayload payload, ServerPlayer player,
                                       RequestProcessingService service,
                                       SessionConfigResponder responder,
                                       int viaProtocol, int nativeProtocol) {
        handleHandshake(payload, player, service, responder, viaProtocol, nativeProtocol,
                PlayerServiceGate.OPEN);
    }

    /** The full core: Via seam + the per-player service gate seam
     *  (service-permission-gate-plan.md §2.2 — mirroring the Paper core's widest
     *  overload). The 6-arg overload above rides {@link PlayerServiceGate#OPEN},
     *  i.e. pre-gate behavior, for the existing crafted-frame tests; production
     *  receivers reach this through the 4-arg entry, which builds the real gate. */
    public static void handleHandshake(HandshakeC2SPayload payload, ServerPlayer player,
                                       RequestProcessingService service,
                                       SessionConfigResponder responder,
                                       int viaProtocol, int nativeProtocol,
                                       PlayerServiceGate serviceGate) {
        LSSLogger.info(Brand.shortName() + " handshake received from " + player.getName().getString()
                + " (protocol v" + payload.protocolVersion()
                + ", capabilities=" + payload.capabilities() + ")");

        var config = service == null ? LSSServerConfig.CONFIG : service.settingsConfig();
        // Per-player service gate (plan §2.2): rides the SAME input the server-wide
        // kill switch uses, so a denied player takes the already-pinned DISABLED path
        // verbatim — a SessionConfig advertising enabled=false in the client's OWN
        // dialect, no registration, never silence (silence is the version-skew signal
        // and sends the discovery ladder into its retry rungs). Short-circuit order is
        // load-bearing: at the shipped default the permission probe is never consulted.
        boolean serviceDenied = config.requireServicePermission()
                && !PlayerServiceGate.holdsService(serviceGate);
        // Map-policy plan A3.2: decided once, so the rung and the reply's flags agree. Per
        // player (map-ingestion permission plan §3.2): the request applies unless this
        // player holds the exemption — an exempt older client is served, not refused.
        var mapPolicy = dev.vox.lss.common.MapPolicy.decide(config.requestNoMapIngestion(),
                serviceGate::mapIngestionExempt);
        boolean denyMapIngestion = mapPolicy.deny();
        var decision = HandshakeGate.evaluate(payload.protocolVersion(),
                payload.capabilities(), config.enabled() && !serviceDenied, service != null,
                config.enableV16Compat(), config.enableV18Compat(), config.enableV19Compat(),
                dev.vox.lss.common.compat.ViaProbe.isMismatch(viaProtocol, nativeProtocol),
                denyMapIngestion);

        if (decision.outcome() == HandshakeGate.Outcome.VIA_MISMATCH) {
            // Silent deny; "Minecraft protocol" because the handshake INFO one line up
            // prints an LSS protocol number and the two spaces must not be conflated
            // (review m5). Like VERSION_MISMATCH's early return below, an EXISTING
            // registration deliberately survives (review m1): the reachable window is
            // a no-signal FIRST handshake (Via mid-init) that registered legacy, then
            // a later re-handshake denying — bounded to that race, healed by rejoin;
            // shedding here would add remove-path surface for a corner Via itself
            // closes seconds later.
            LSSLogger.info(dev.vox.lss.common.compat.ViaProbe.legacyAnnounceRefusedLine(
                    Brand.shortName(), player.getName().getString(),
                    payload.protocolVersion(), viaProtocol, nativeProtocol));
            return;
        }
        if (!decision.sendSessionConfig()) {
            // See HandshakeGate.Outcome.VERSION_MISMATCH: replying would kick the player.
            // An EXISTING registration deliberately survives this rung (and NO_CONSUMER
            // below): only a hostile/buggy client re-handshakes cross-capability on a
            // live connection, and a stray duplicate frame must not kill a working
            // stream. The NO_CONSUMER keeps-registration shape is pinned by
            // ServiceLifecycleGameTests; the mismatch-survives shape follows from the
            // same early return but its gametest starts unregistered, so it is argued,
            // not pinned. Accepted residual: such a client keeps receiving columns it
            // just disclaimed, bounded to its own consenting connection.
            LSSLogger.warn("Player " + player.getName().getString()
                    + " has incompatible " + Brand.shortName() + " protocol version " + payload.protocolVersion()
                    + " (server: " + LSSConstants.PROTOCOL_VERSION + "), skipping LOD distribution");
            return;
        }

        // Anchored on the DECISION, not merely on serviceDenied (the Paper core's
        // twin carries the full rationale): outcome DISABLED — not NO_CONSUMER, whose
        // rung outranks the enabled check, so logging there would double up AND burn
        // the session's one line on a handshake the gate never decided; config.enabled()
        // + servicePresent — with LSS dark regardless, naming a permission would send
        // the admin hunting a grant that changes nothing.
        boolean deniedByServiceGate = serviceDenied && config.enabled() && service != null
                && decision.outcome() == HandshakeGate.Outcome.DISABLED;
        if (deniedByServiceGate && serviceGate.claimDenialLog()) {
            LSSLogger.info("LOD unavailable for " + player.getName().getString()
                    + ": requireServicePermission is on and this player does not hold both "
                    + dev.vox.lss.common.LSSPermissions.SERVICE_LSS + " and "
                    + dev.vox.lss.common.LSSPermissions.SERVICE_VSS
                    + " (a negative grant on either spelling denies) — the client was told"
                    + " " + Brand.shortName() + " is disabled and will stop asking. Restore"
                    + " both nodes to serve this player.");
        }

        boolean v16 = decision.dialect() == HandshakeGate.WireDialect.V16;
        boolean v18 = decision.dialect() == HandshakeGate.WireDialect.V18;
        boolean v19 = decision.dialect() == HandshakeGate.WireDialect.V19;
        // The player's current world decides the advertised distance (the ONE xplat
        // extraction helper — static, so this works even when service == null below).
        // 0 = no LOD service in this world: a CURRENT session is told enabled=false (and
        // re-told on every dimension change). Legacy dialects get no mid-session pushes, so
        // they keep a serving distance and the request filter enforces the off world.
        int worldLod = ServerWorldLod.distance(config, player);
        boolean legacyDialect = decision.dialect() != HandshakeGate.WireDialect.CURRENT;
        int lod = legacyDialect ? config.legacyAdvertisedDistance(worldLod) : worldLod;
        boolean enabledHere = decision.effectiveEnabled()
                && (legacyDialect || dev.vox.lss.common.config.ServerConfigBase.servesWorld(worldLod));
        if (service != null) {
            if (!v16) {
                // A cross-dialect re-handshake must shed the stale v16 ingress-shim
                // session (the dialect TRACKER shed is automatic on REGISTER — the
                // onHandshake overwrite — but the manager's synthetic want-set session
                // is separate state).
                service.getV16CompatManager().onNonV16Handshake(player.getUUID());
            }
            // A QUIET map-policy refusal (a legacy rung WITH the bit — a 0.19 client's
            // raced discovery rung) must not shed the live CURRENT mark (review fold A8):
            // its downgrade guard re-announces v20, and until then the session keeps
            // serving in the CURRENT dialect.
            boolean quietMapPolicyRefusal = decision.outcome() == HandshakeGate.Outcome.MAP_POLICY_REFUSED
                    && (payload.capabilities() & LSSConstants.CAPABILITY_MAP_POLICY) != 0;
            if (!decision.registerPlayer() && !quietMapPolicyRefusal) {
                // Non-register outcomes still shed a stale CROSS-dialect membership.
                service.getDialectTracker().onNonRegisterHandshake(
                        player.getUUID(), decision.dialect());
            }
        }
        int sessionFlags = dev.vox.lss.common.SessionFlags.of(payload.capabilities(), denyMapIngestion,
                config.effectiveMapMarkers());
        var reply = v16
                ? SessionConfigS2CPayload.v16Legacy(
                        enabledHere,
                        lod,
                        // The caps ARE the old client's pacing — advertise the server's real
                        // admission values (see the v16 compat design §4.1).
                        LSSConstants.SYNC_ON_LOAD_SLOT_CAP,
                        config.generationLimits().perPlayer(),
                        service == null ? config.enableChunkGeneration() : service.generationEnabledForSession())
                : SessionConfigS2CPayload.forSession(
                        // v18/v19 compat: the CURRENT 4-field layout, echoing the legacy
                        // client's own version — its gate hard-requires it (v18-compat
                        // §2.4; the v19 rung is the same echo trick).
                        v18 ? LSSConstants.V18_COMPAT_PROTOCOL_VERSION
                            : v19 ? LSSConstants.V19_COMPAT_PROTOCOL_VERSION
                                  : LSSConstants.PROTOCOL_VERSION,
                        enabledHere,
                        lod,
                        service == null ? config.enableChunkGeneration() : service.generationEnabledForSession(),
                        // v20-only append (the encoder omits it for the echo versions).
                        net.minecraft.SharedConstants.getCurrentVersion()
                                .dataVersion().version(),
                        // Map-policy plan A2: the flags ride only a v20 frame to a session
                        // that declared the bit (the encoder's guard); far players on maps
                        // plan §3.2: the one flags int, deny and map-marker bits.
                        sessionFlags)
                        // 0.23.0 plan §3: which "not here" this is. The world reason only when
                        // the world alone took the answer away (the gate passed); any other
                        // disabled answer has no far players and drops the marker bits.
                        .withOffReason(dev.vox.lss.common.SessionOffReason.of(config.enabled(),
                                deniedByServiceGate, config.showPermissionRefusal(),
                                decision.effectiveEnabled() && !enabledHere));
        responder.send(reply);
        if (service != null) {
            // Map-ingestion permission plan §3.3: the last flags this session was sent (a
            // no-op unless the frame carries the field) — the sweep pushes only on a change.
            service.getServiceGateState().noteMapFlagsSent(player.getUUID(),
                    reply.protocolVersion(), reply.sessionFlags());
        }

        if (deniedByServiceGate) {
            // AFTER the reply: the enabled=false config is the client's disarm, and the
            // hook's unregister composite must follow the push (plan §2.3's order). The
            // memo deposit inside makes this session re-offerable on a later grant.
            serviceGate.onServiceDenied(payload.protocolVersion(), payload.capabilities());
        }

        if (decision.outcome() == HandshakeGate.Outcome.MAP_POLICY_REFUSED) {
            // Map-policy plan A3.2, AFTER the reply (the enabled=false config in the
            // client's own dialect is its disarm). REAL refusal — the capability bit is
            // absent: memo (MAP_POLICY), chat line, the live-session unregistration, and
            // one INFO line per transition. QUIET refusal — a legacy dialect WITH the bit,
            // i.e. a 0.19 client's raced discovery rung: the reply only; its downgrade
            // guard re-announces v20 and the v20 echo then carries its flags.
            boolean realRefusal = (payload.capabilities()
                    & LSSConstants.CAPABILITY_MAP_POLICY) == 0;
            if (realRefusal && serviceGate.onMapPolicyRefused(
                    payload.protocolVersion(), payload.capabilities())) {
                LSSLogger.info(dev.vox.lss.common.MapPolicy.refusalLogLine(player.getName().getString(),
                        payload.protocolVersion(), payload.capabilities()));
            }
            return;
        }

        if (decision.outcome() == HandshakeGate.Outcome.NO_CONSUMER) {
            // A re-handshake that no longer carries a consumer sheds any prior
            // far-player subscription too (review: same-session downgrade). Null
            // guard (pre-G review): HandshakeGate returns NO_CONSUMER on caps 0
            // regardless of servicePresent, so a v16-era caps-0 client hitting the
            // LAN-construction gap or the SERVER_STOPPING race lands here with no
            // service — the sibling branches carry the same guard.
            if (service != null) {
                service.getFarPlayerService().removeViewer(player.getUUID());
            }
            // Visible to admins via this log.
            LSSLogger.info("Player " + player.getName().getString()
                    + " has no LOD consumer (caps=" + payload.capabilities()
                    + "), skipping LOD registration");
            return;
        }

        if (decision.registerPlayer()) {
            if (v16) {
                // Session identity first, so drip batches merge from the first frame.
                service.getV16CompatManager().onHandshake(player.getUUID());
            }
            // Dialect mark first: registerPlayer derives wantsCompressedColumns from it
            // (v18-compat §2.4 — the main-thread mark-before-register contract; one map,
            // so this is also the cross-dialect shed for the tracker).
            service.getDialectTracker().onHandshake(player.getUUID(), decision.dialect());
            service.registerPlayer(player, payload.capabilities());
            // Service gate: a successful HANDSHAKE registration ends the denied episode
            // (memo gone, log latch re-armed). Deliberately here and not inside
            // registerPlayer — that is also the dimension-change reuse path (R3).
            service.getServiceGateState().onRegistered(player.getUUID());
            // Map-ingestion permission plan §3.4: an older client (no capability bit)
            // served because it is exempt is decided HERE — the sweep never revokes it
            // mid-session; a grant or revoke applies at its next join.
            service.getServiceGateState().setMapPolicyExemptAdmission(player.getUUID(),
                    mapPolicy.exempt()
                            && (payload.capabilities() & LSSConstants.CAPABILITY_MAP_POLICY) == 0);
            // Far players (E1): subscription identity lands at handshake, next to the
            // dialect mark — a CURRENT-dialect session only (legacy layouts predate the
            // bit, so a legacy handshake setting it is noise, not a subscription).
            if ((payload.capabilities() & LSSConstants.CAPABILITY_FAR_PLAYERS) != 0
                    && decision.dialect() == HandshakeGate.WireDialect.CURRENT) {
                service.getFarPlayerService().subscribeViewer(player.getUUID());
            } else {
                // Bit absent or a legacy dialect on a RE-handshake: shed any stale
                // subscription rather than keep streaming frames the decoder no
                // longer expects (review; twin of the Paper Register-drain else).
                service.getFarPlayerService().removeViewer(player.getUUID());
            }
            LSSLogger.info("Player " + player.getName().getString()
                    + " registered for " + Brand.shortName() + " LOD request processing (caps="
                    + payload.capabilities()
                    + (v16 ? ", v16-compat" : "") + (v18 ? ", v18-compat" : "")
                    + (v19 ? ", v19-compat" : "") + ")");
        }
    }

    private static volatile long lastPrefsWarnMillis;

    /**
     * Far players (E1): prefs ingress body. Receivers on both loaders run on the server
     * thread — the broadcast core's single-threaded contract holds without marshaling. A
     * malformed frame is contained to a warn (the sidecar-guard doctrine): prefs are
     * additive, and a bad frame must never cost the session.
     */
    public static void onFarPlayerPrefs(RequestProcessingService service, ServerPlayer player,
                                        byte[] body) {
        if (service == null) return;
        try {
            var prefs = dev.vox.lss.common.farplayers.FarPlayerWire.decodePrefs(body);
            service.getFarPlayerService().onPrefs(player.getUUID(), prefs);
        } catch (Exception e) {
            // Throttled (review m5b): a hostile sender must not turn a
            // contained decode failure into log spam.
            long now = System.currentTimeMillis();
            if (now - lastPrefsWarnMillis > 60_000) {
                lastPrefsWarnMillis = now;
                LSSLogger.warn("Malformed far-player prefs from "
                        + player.getName().getString() + " — ignored ("
                        + e + ")");
            }
        }
    }
}
