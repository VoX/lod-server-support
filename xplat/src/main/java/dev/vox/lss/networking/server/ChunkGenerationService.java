package dev.vox.lss.networking.server;

import dev.vox.lss.common.processing.RequestRegistration;

import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.processing.LoadedColumnData;
import dev.vox.lss.common.processing.TickSnapshot;
import dev.vox.lss.config.LSSServerConfig;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class ChunkGenerationService {
    // FLAG_LOADING makes the chunk load/generate; NO_TIMEOUT means we manage lifetime
    // ourselves (the purge iterates every ticket but its predicate never selects a
    // no-timeout one). Vanilla's named constants,
    // not literals (V-2/S3 replacement): the record ctor is positional (long, int), and a
    // signature reorder in a future MC bump reds this line at compile instead of silently
    // swapping timeout and flags.
    private static final TicketType<ChunkPos> LSS_GEN_TICKET =
            // 1.21.1 line: the create(name, comparator) family (no timeout by construction
            // — the generation ticket must never expire under it); the 26.x flag ctor does
            // not exist here. The 1.20.1-family recorded form.
            TicketType.create("lss_gen", java.util.Comparator.comparingLong(ChunkPos::toLong));

    record GenerationCallback(UUID playerUuid, RequestRegistration registration, long submissionOrder) {}

    private record PendingGenerationKey(ResourceKey<Level> dimension, int cx, int cz) {}

    static class PendingGeneration {
        final ChunkPos pos;
        final ServerLevel level;
        final List<GenerationCallback> callbacks = new ArrayList<>();
        int ticksWaiting = 0;
        int timeoutTicks;

        PendingGeneration(ChunkPos pos, ServerLevel level) {
            this.pos = pos;
            this.level = level;
        }
    }

    /** Serializes a completed chunk into wire-format column data. Test seam (D9): injectable
     *  so a Throwable mid-serialization can be exercised against the release-in-finally
     *  contract without corrupting a real chunk; production always wires
     *  {@link SectionSerializer#serializeColumn}. */
    @FunctionalInterface
    public interface ColumnSerializer {
        LoadedColumnData serialize(ServerLevel level, LevelChunk chunk, int cx, int cz);
    }

    private final LinkedHashMap<PendingGenerationKey, PendingGeneration> active = new LinkedHashMap<>();
    private final Map<RequestRegistration, Integer> perPlayerActiveCount = new HashMap<>();
    // Departing-player ticket releases, staggered a few per tick — a one-call bulk sweep
    // of corridor-scattered tickets froze a C2ME server for 60 s inside the consolidated
    // distance-graph fixpoint (see DeferredTicketReleases).
    private final DeferredTicketReleases deferredReleases = new DeferredTicketReleases();

    // Reload policy updates and submit/tick are main-thread-only, so plain
    // fields suffice (unlike the per-player genSlotCap,
    // which the PROCESSING thread reads and must be volatile).
    private int maxConcurrent;
    private int maxPerPlayerActive;
    private int timeoutTicks;
    private boolean admissionEnabled;
    private long policyRevision;

    public void updatePolicy(boolean enabled, int global, int perPlayer, int timeoutTicks, long revision) {
        if (revision < this.policyRevision) return;
        this.admissionEnabled = enabled;
        this.timeoutTicks = timeoutTicks;
        this.policyRevision = revision;
        updateCaps(global, perPlayer);
    }
    private final ColumnSerializer columnSerializer;
    private DirtyContentFilter dirtyContentFilter;

    // Volatile is sufficient — only written from the main tick thread, read by /stats commands.
    private volatile long totalSubmitted = 0;
    private volatile long totalCompleted = 0;
    private volatile long totalTimeouts = 0;
    /** Ticks in which a chunk that was ready was left for the server thread's time allowance
     *  (written on the server thread, read by diag). */
    private volatile long waitedForTime = 0;
    private volatile long totalRemovedInFlight = 0;

    public ChunkGenerationService(LSSServerConfig config) {
        this(config, SectionSerializer::serializeColumn);
    }

    /** Test seam constructor (see {@link ColumnSerializer}); zero behavior change when
     *  default-wired through the production constructor above. */
    public ChunkGenerationService(LSSServerConfig config, ColumnSerializer columnSerializer) {
        var generationLimits = config.generationLimits();
        this.maxConcurrent = generationLimits.global();
        this.maxPerPlayerActive = generationLimits.perPlayer();
        this.timeoutTicks = config.generationTimeoutTicks();
        this.admissionEnabled = config.enableChunkGeneration();
        this.columnSerializer = columnSerializer;
    }

    /** Wired by RequestProcessingService after construction (it owns the filter). */
    public void setDirtyContentFilter(DirtyContentFilter filter) {
        this.dirtyContentFilter = filter;
    }

    /** The server thread's time for serializing loaded chunks, shared with the loaded-chunk
     *  probe (#455). Null, as in tests that build this service alone, is no limit. */
    private dev.vox.lss.common.processing.ProbeBudget probeBudget;

    /** Wired by RequestProcessingService after construction (it owns the budget). */
    public void setProbeBudget(dev.vox.lss.common.processing.ProbeBudget budget) {
        this.probeBudget = budget;
    }

    /** Runtime cap change (v0.11.0 stage C — the tick-poll pattern): called from the
     *  owning tick thread before admission. Lowering never cancels in-flight
     *  generations — it only gates NEW admissions. */
    public void updateCaps(int global, int perPlayer) {
        this.maxConcurrent = global;
        this.maxPerPlayerActive = perPlayer;
    }

    /**
     * Submit a generation request. Returns true if accepted (piggyback or new active slot),
     * false if at capacity (caller should feed back a rejection result).
     */
    public boolean submitGeneration(UUID playerUuid, RequestRegistration registration, ServerLevel level, int cx, int cz, long submissionOrder) {
        if (!this.admissionEnabled || registration.isRetired()) return false;
        var key = new PendingGenerationKey(level.dimension(), cx, cz);

        // Already active — piggyback on existing entry
        var existing = this.active.get(key);
        if (existing != null) {
            existing.callbacks.add(new GenerationCallback(playerUuid, registration, submissionOrder));
            incrementCount(this.perPlayerActiveCount, registration);
            return true;
        }

        // Try to add directly to active
        int playerActive = this.perPlayerActiveCount.getOrDefault(registration, 0);
        if (this.active.size() < this.maxConcurrent && playerActive < this.maxPerPlayerActive) {
            var pos = new ChunkPos(cx, cz);
            // A pending deferred release for this key means the ticket is STILL HELD —
            // cancel the release and reuse it instead of add+remove churn through the
            // distance graph (the completion path's removal keeps the books 1:1).
            if (!this.deferredReleases.cancel(key)) {
                level.getChunkSource().addRegionTicket(LSS_GEN_TICKET, pos, 0, pos);
            }

            var gen = new PendingGeneration(pos, level);
            gen.timeoutTicks = this.timeoutTicks;
            gen.callbacks.add(new GenerationCallback(playerUuid, registration, submissionOrder));
            this.active.put(key, gen);
            incrementCount(this.perPlayerActiveCount, registration);
            this.totalSubmitted++;
            return true;
        }

        // At capacity — reject. Client's retry loop will re-request later.
        return false;
    }

    /**
     * Tick the generation service. Extracts primitives for completed chunks (main thread safe),
     * returns one GenerationReadyData per callback for the processing thread — successes carry
     * column data; timeouts and extraction errors carry {@code columnData == null}.
     */
    public List<TickSnapshot.GenerationReadyData> tick() {
        // Drain a few departing-player ticket releases even when nothing is active —
        // deferral must never strand a force-load ticket.
        this.deferredReleases.drain(DeferredTicketReleases.MAX_RELEASES_PER_TICK);
        if (this.active.isEmpty()) return List.of();
        List<TickSnapshot.GenerationReadyData> ready = null;
        var iter = this.active.entrySet().iterator();
        while (iter.hasNext()) {
            var entry = iter.next();
            var gen = entry.getValue();
            gen.ticksWaiting++;

            LevelChunk chunk = gen.level.getChunkSource().getChunkNow(gen.pos.x, gen.pos.z);
            var budget = this.probeBudget;
            if (chunk != null && budget != null && !budget.hasRemaining()) {
                // The chunk is there. Serializing it is the same work on the same thread
                // as a loaded serve, and with x-ray masking it costs most of a
                // millisecond, so it waits for the thread's allowance like one: up to
                // generation.concurrency.global of these could become ready in one tick.
                // The entry keeps its ticket and its place (this map is in admission
                // order, and this method runs before the probe pass, so generation comes
                // first), and a chunk that is ready is not a timeout however long it waits.
                this.waitedForTime++;
                continue;
            }

            if (chunk == null && gen.ticksWaiting > gen.timeoutTicks) {
                LSSLogger.debug("Generation timeout for chunk " + gen.pos.x + "," + gen.pos.z
                        + " after " + gen.ticksWaiting + " ticks (" + gen.callbacks.size() + " callbacks)");
                if (ready == null) ready = new ArrayList<>();
                // Timeout is TRANSIENT: the outcome drops silently server-side and the client's
                // re-declaration retries — never NOT_GENERATED, which is session-permanent.
                addFailures(ready, gen, true);
                // Ticket release is DEFERRED, mirroring removePlayer: a stall that outlasts
                // the timeout replays the bunched admission histogram as bunched timeouts —
                // many corridor-scattered tickets crossing timeoutTicks within a few ticks —
                // and releasing them inline is the mass-removal shape DeferredTicketReleases
                // exists to stagger (C2ME's consolidateSchedules froze 60 s on it). A
                // re-declared miss that re-admits before the drain cancels the release and
                // reuses the still-held ticket. (The completion path's release stays inline:
                // one ticket per completed chunk, event-paced.)
                var level = gen.level;
                var pos = gen.pos;
                this.deferredReleases.defer(entry.getKey(),
                        () -> level.getChunkSource().removeRegionTicket(LSS_GEN_TICKET, pos, 0, pos));
                iter.remove();
                this.totalTimeouts++;
                continue;
            }


            if (chunk != null) {
                if (ready == null) ready = new ArrayList<>();
                long started = budget == null ? 0 : budget.now();
                try {
                    long columnTimestamp = LSSConstants.epochSeconds();
                    LoadedColumnData columnData = this.columnSerializer.serialize(
                            gen.level, chunk, gen.pos.x, gen.pos.z);
                    String dimension = gen.level.dimension().location().toString();

                    // Seed the dirty filter with the content just served: the chunk's imminent
                    // unload-save would otherwise count as "first observed save" and
                    // trigger a pointless second send of the identical column. Same
                    // server-thread task as the serve above, so the chunk cannot have
                    // changed in between.
                    if (this.dirtyContentFilter != null) {
                        this.dirtyContentFilter.seedServed(gen.level, chunk, dimension);
                    }

                    // One GenerationReadyData per callback — processing thread will voxelize
                    for (var cb : gen.callbacks) {
                        ready.add(new TickSnapshot.GenerationReadyData(
                                cb.playerUuid, cb.registration, gen.pos.x, gen.pos.z, dimension,
                                columnData, columnTimestamp, cb.submissionOrder));
                        decrementCount(this.perPlayerActiveCount, cb.registration);
                    }
                    this.totalCompleted++;
                } catch (Throwable t) {
                    LSSLogger.error("Failed to extract primitives for generated chunk at " + gen.pos.x + ", " + gen.pos.z, t);
                    // Extraction failure is PERMANENT (a corrupt chunk must not be hammered):
                    // the client gets NOT_GENERATED and only a dirty broadcast revives it.
                    addFailures(ready, gen, false);
                    // Failed extraction is a terminal removal that is neither completed nor a
                    // timeout — count it as removed-in-flight so the generation books
                    // (submitted == completed + timeouts + removed) still balance (soak law A4).
                    this.totalRemovedInFlight++;
                } finally {
                    if (budget != null) budget.charge(budget.now() - started);
                    // Always release the force-load ticket and drop the active entry — even on an
                    // Error during serialization — or the chunk stays force-loaded forever and the
                    // entry is retried (and re-throws) every server tick.
                    gen.level.getChunkSource().removeRegionTicket(LSS_GEN_TICKET, gen.pos, 0, gen.pos);
                    iter.remove();
                }
            }
        }
        return ready != null ? ready : List.of();
    }

    /** Add a failure outcome (columnData == null) for every callback of the entry.
     *  {@code transientFailure} picks the wire disposition downstream: true = silent
     *  drop + superseded (timeout), false = ColumnNotGenerated (permanent extraction
     *  failure). The generation books count the entry the same either way. */
    private void addFailures(List<TickSnapshot.GenerationReadyData> ready, PendingGeneration gen,
                             boolean transientFailure) {
        String dimension = gen.level.dimension().location().toString();
        for (var cb : gen.callbacks) {
            ready.add(new TickSnapshot.GenerationReadyData(
                    cb.playerUuid, cb.registration, gen.pos.x, gen.pos.z, dimension,
                    null, 0L, cb.submissionOrder, transientFailure));
            decrementCount(this.perPlayerActiveCount, cb.registration);
        }
    }

    public void removePlayer(UUID playerUuid, RequestRegistration registration) {
        this.perPlayerActiveCount.remove(registration);

        // Clean up active entries. Ticket releases are DEFERRED, not executed here: this
        // sweep can hold the per-player cap's worth of corridor-scattered tickets, and
        // releasing them in one call is the disconnect freeze (see DeferredTicketReleases).
        var iter = this.active.entrySet().iterator();
        while (iter.hasNext()) {
            var entry = iter.next();
            var gen = entry.getValue();
            gen.callbacks.removeIf(cb -> cb.playerUuid.equals(playerUuid) && cb.registration == registration);
            if (gen.callbacks.isEmpty()) {
                var level = gen.level;
                var pos = gen.pos;
                this.deferredReleases.defer(entry.getKey(),
                        () -> level.getChunkSource().removeRegionTicket(LSS_GEN_TICKET, pos, 0, pos));
                iter.remove();
                // Submitted but neither completed nor timed out — without this counter the
                // submitted/completed books can never re-balance after a kick or dimension change
                this.totalRemovedInFlight++;
            }
        }
    }

    public void shutdown() {
        this.deferredReleases.flush(); // correctness over smoothness — never strand a ticket
        for (var gen : this.active.values()) {
            gen.level.getChunkSource().removeRegionTicket(LSS_GEN_TICKET, gen.pos, 0, gen.pos);
        }
        this.active.clear();
        this.perPlayerActiveCount.clear();
    }

    /** Capture on the service owner; admitted work may still be draining when false. */
    public boolean isAdmissionEnabled() { return admissionEnabled; }

    public String getDiagnostics() {
        return String.format("submitted=%d, completed=%d, active=%d, timeouts=%d, removed=%d",
                totalSubmitted, totalCompleted, active.size(), totalTimeouts, totalRemovedInFlight);
    }

    public long getTotalSubmitted() { return totalSubmitted; }
    public long getTotalCompleted() { return totalCompleted; }
    public long getTotalTimeouts() { return totalTimeouts; }
    public long getWaitedForTime() { return waitedForTime; }
    public long getTotalRemovedInFlight() { return totalRemovedInFlight; }
    public int getActiveCount() { return active.size(); }

    private static void incrementCount(Map<RequestRegistration, Integer> map, RequestRegistration uuid) {
        map.merge(uuid, 1, Integer::sum);
    }

    private static void decrementCount(Map<RequestRegistration, Integer> map, RequestRegistration uuid) {
        var count = map.get(uuid);
        if (count != null) {
            if (count <= 1) map.remove(uuid);
            else map.put(uuid, count - 1);
        }
    }
}
