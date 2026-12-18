package dev.vox.lss.networking.client;

import dev.vox.lss.common.Brand;
import dev.vox.lss.common.DiagnosticsFormatter;
import dev.vox.lss.config.LSSClientConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The /lss client-command BODIES (N-3, neoforge-support-plan.md §1.1 item 5 —
 * the client command source adapter): extracted VERBATIM from the Fabric
 * {@code LSSClientCommands}, source-neutral via a {@code Consumer<Component>}
 * feedback sink. Each loader keeps only its thin brigadier tree against its
 * own source type (Fabric's {@code FabricClientCommandSource.sendFeedback},
 * NeoForge's client command source).
 *
 * <p>ONE subtree is shared rather than mirrored: {@link #resetSubtree} (issue #4). Once
 * {@code reset} grew a second confirm-gated form it became four nodes whose
 * (confirmed, force) pairs must agree across loaders, and a hand-copied tree on each
 * side is a drift waiting to happen — the same reason the gametest entrypoint and
 * plugin.yml carry contract tests. Sharing the builder makes the drift unrepresentable
 * instead of merely detectable.
 */
public final class ClientCommandActions {

    private ClientCommandActions() {
    }

    /**
     * What {@code clearcache} clears right now. It follows the CONNECTION, never the request
     * manager alone: Receive OFF, a map-policy park, a server-side disable and the moment
     * before the session config all leave no manager while the player is on a server, and
     * clearing every server's records from inside one is wider than anyone asked for
     * (docs/planning/2026-11-12-redownload-terrain-button-plan.md, decision 2).
     */
    public enum ClearCacheScope {
        /** An LSS session, or a DH connection that can download, is live: this server's records. */
        CURRENT_SERVER,
        /** On a remote server that cannot send the terrain again right now: nothing is cleared. */
        NOT_RECEIVING,
        /** Singleplayer, or not in a world: every server's records. */
        ALL_SERVERS;

        /** The whole rule. {@code ALL_SERVERS} is never the answer on a remote server. */
        static ClearCacheScope of(boolean lssSession, boolean dhTerrain, boolean connected,
                                  boolean integratedServer) {
            if (lssSession || dhTerrain) return CURRENT_SERVER;
            return connected && !integratedServer ? NOT_RECEIVING : ALL_SERVERS;
        }
    }

    /** The scope {@link #clearCache} would act on now; the Re-download Terrain dialog shows it
     *  before asking and checks it again on confirm. */
    public static ClearCacheScope clearCacheScope() {
        return clearCacheScope(ClientNetGlue.getRequestManager());
    }

    /** {@code manager} is the session gate's request manager (null without an LSS session).
     *  A DH connection counts only while it can download: the server has negotiated DH
     *  ({@code dhServerConnection}, the rule {@code reset} uses) AND {@code canAcquire()} holds.
     *  DH merely being allowed, an unanswered hello, a stopped source, a failed Voxy bridge, a
     *  level or connection in mid-switch, and a server that offers neither sync nor generation
     *  (pushes only) cannot send the terrain again, so the scope never says they will: clearing
     *  there would cost the records and promise a download that does not come. */
    static ClearCacheScope clearCacheScope(LodRequestManager manager) {
        var client = net.minecraft.client.Minecraft.getInstance();
        return ClearCacheScope.of(manager != null,
                DhClientSession.dhServerConnection() && DhClientSession.canAcquire()
                        && client.getCurrentServer() != null,
                client.getConnection() != null, client.hasSingleplayerServer());
    }

    /** /lss fillmap, and the Fill Map button: have the server send again, for the map alone,
     *  the terrain that was downloaded while no map was being written (issue #380). */
    public static void fillMap(Consumer<Component> feedback) {
        fillMap(feedback, ClientNetGlue.getRequestManager());
    }

    /** Package-private: the unit tests pass a manager. */
    static void fillMap(Consumer<Component> feedback, LodRequestManager manager) {
        feedback.accept(fillMapLine(manager == null ? null : manager.requestMapFill()));
    }

    /** /lss fillmap stop: take a fill request back. What the map is missing stays recorded. */
    public static void stopFillMap(Consumer<Component> feedback) {
        stopFillMap(feedback, ClientNetGlue.getRequestManager());
    }

    /** Package-private: the unit tests pass a manager. */
    static void stopFillMap(Consumer<Component> feedback, LodRequestManager manager) {
        feedback.accept(Component.translatable(manager != null && manager.stopMapFill()
                ? "lss.mapfill.stopped" : "lss.mapfill.not_running"));
    }

    private static volatile boolean menuButtons;

    /** The options screen that was built has the page's buttons (Sodium 0.8 or newer). The
     *  older tabs have none, and a player without Sodium has no screen: chat lines then name
     *  the command alone. */
    public static void noteMenuButtons() {
        menuButtons = true;
    }

    public static boolean menuHasButtons() {
        return menuButtons;
    }

    /** Test seam. */
    public static void setMenuButtonsForTest(boolean buttons) {
        menuButtons = buttons;
    }

    /** What a Fill Map request did, as the line the player reads ({@code null}: no session). */
    static Component fillMapLine(LodRequestManager.MapFillRequest request) {
        if (request == null) return Component.translatable("lss.mapfill.unavailable");
        return switch (request.outcome()) {
            case STARTED -> Component.translatable("lss.mapfill.started", request.columns());
            case WAITING_FOR_CACHE -> Component.translatable("lss.mapfill.waiting");
            case RUNNING -> Component.translatable("lss.mapfill.running", request.columns());
            case NOTHING_OWED -> Component.translatable("lss.mapfill.nothing");
            case NOTHING_HERE -> Component.translatable("lss.mapfill.nothing_here");
            case NO_MAP -> Component.translatable("lss.mapfill.no_map");
            case UNAVAILABLE -> Component.translatable("lss.mapfill.unavailable");
        };
    }

    /** /lss clearcache, and the Re-download Terrain button. */
    public static void clearCache(Consumer<Component> feedback) {
        clearCache(feedback, ClientNetGlue.getRequestManager());
    }

    /** One read of the manager decides the scope and is the manager that gets flushed, so the
     *  scope and the clear cannot disagree. Package-private: the unit tests pass a manager. */
    static void clearCache(Consumer<Component> feedback, LodRequestManager manager) {
        ClearCacheScope scope = clearCacheScope(manager);
        if (scope == ClearCacheScope.NOT_RECEIVING) {
            feedback.accept(Component.literal(Brand.shortName()
                    + " is not downloading distant terrain from this server right now. Nothing was cleared."));
            return;
        }
        boolean dhContext=DhClientSession.selected() && net.minecraft.client.Minecraft.getInstance().getConnection()!=null;
        if (dhContext || DhClientSession.ownsWork()) DhClientSession.drainForReset();
        if (scope == ClearCacheScope.ALL_SERVERS) {
            ColumnCacheStore.clearAll();
            feedback.accept(Component.literal(
                    Brand.shortName() + " column cache cleared for all servers."));
        } else {
            // CURRENT_SERVER: an LSS session, or a DH connection the scope found able to download
            // (the drain above cleared its receipts). Either way the terrain is requested again.
            if (manager != null) manager.flushCache();
            feedback.accept(Component.literal(
                    Brand.shortName() + " column cache cleared for current server. Chunks will be re-requested."));
        }
        if (dhContext) DhClientSession.resumeAfterReset();
    }

    /**
     * The /lss reset production wiring (v0.11.0 stage D): the sequence itself lives in
     * {@link ResetCoordinator} (seam-injected, JUnit-pinned ordering); this method only
     * binds the live collaborators. Main client thread (client commands dispatch there —
     * the same thread Voxy's own command and login/disconnect mixins run on, so no
     * concurrent-lifecycle race).
     *
     * @param forceVoxyWipe issue #4's {@code voxy-force} form. It is two-stage like
     *                      {@code confirm}: unconfirmed it only shows the storage roots.
     */
    public static void runReset(Consumer<Component> feedback, boolean confirmed,
                                boolean forceVoxyWipe) {
        var manager = ClientNetGlue.getRequestManager();
        // A DH server connection is a terrain session for reset purposes even when it is
        // not acquiring yet (waiting for config, push-only, stopped): its receipts must be
        // cleared and the session resumed, never left retired. DH merely being allowed on a
        // server without the DH channel is not: that keeps the no-session confirm prompt.
        boolean dhContext=DhClientSession.dhServerConnection();
        ResetCoordinator.run(new ResetCoordinator.Deps(
                manager != null,
                () -> {
                    if (dhContext || DhClientSession.ownsWork()) DhClientSession.drainForReset();
                    if (manager != null) {
                        ClientNetGlue.reportUndispatchedColumns(manager);
                    }
                    // Await even without a manager (review n4): a reset typed right
                    // after a disconnect can race the disconnect drain's final dispatch
                    // into the wipe window.
                    if (!ClientNetGlue.awaitDecodeIdle(2_000)) {
                        dev.vox.lss.common.LSSLogger.warn(
                                "Reset: decode drain still busy after 2s — proceeding "
                                        + "(the wipe is IO-contained regardless)");
                    }
                },
                dev.vox.lss.compat.ModCompat::resetVoxyLods,
                dev.vox.lss.compat.ModCompat::probeVoxyStorage,
                () -> {
                    if (manager != null) manager.flushCache();
                    if (dhContext) DhClientSession.resumeAfterReset();
                },
                () -> {
                    ColumnCacheStore.clearAll();
                    // A drained DH session must never stay retired or keep in-memory receipts.
                    if (DhClientSession.selected()) DhClientSession.resumeAfterReset();
                },
                FarPlayerClientSupport::resetAndResubscribe,
                line -> feedback.accept(Component.literal(line).withStyle(ChatFormatting.GOLD)),
                // The force grant's connection identity: the live ClientPacketListener
                // (null = the no-session sentinel — a no-session grant matches only a
                // still-no-session confirm).
                () -> (Object) net.minecraft.client.Minecraft.getInstance().getConnection(),
                System::nanoTime, dhContext),
                confirmed, forceVoxyWipe);
    }

    /**
     * The whole {@code reset} subtree, built once for every loader:
     *
     * <pre>
     *   reset                        -> plain reset
     *   reset confirm                -> the destructive no-session form
     *   reset voxy-force             -> issue #4 stage 1: show the storage roots only
     *   reset voxy-force confirm     -> issue #4 stage 2: wipe the live root
     * </pre>
     *
     * <p>Generic over the loader's command-source type; the caller supplies its own
     * literal factory (Fabric's {@code ClientCommands::literal}, NeoForge's
     * {@code Commands::literal}) and its own source-to-feedback adapter, and gets back a
     * builder to hang on its own root node.
     */
    public static <S> LiteralArgumentBuilder<S> resetSubtree(
            Function<String, LiteralArgumentBuilder<S>> literal,
            Function<S, Consumer<Component>> feedback) {
        return resetSubtree(literal, feedback, ClientCommandActions::runReset);
    }

    /** The node→(confirmed, force) mapping — a dispatch seam so the contract test can
     *  EXECUTE all four forms against a recorder (executing the production sink would
     *  run a real reset). */
    @FunctionalInterface
    interface ResetDispatch {
        void reset(Consumer<Component> feedback, boolean confirmed, boolean forceVoxyWipe);
    }

    static <S> LiteralArgumentBuilder<S> resetSubtree(
            Function<String, LiteralArgumentBuilder<S>> literal,
            Function<S, Consumer<Component>> feedback,
            ResetDispatch dispatch) {
        return literal.apply("reset")
                .executes(context -> dispatchReset(context, feedback, dispatch, false, false))
                .then(literal.apply("confirm")
                        .executes(context -> dispatchReset(context, feedback, dispatch, true, false)))
                .then(literal.apply("voxy-force")
                        .executes(context -> dispatchReset(context, feedback, dispatch, false, true))
                        .then(literal.apply("confirm")
                                .executes(context ->
                                        dispatchReset(context, feedback, dispatch, true, true))));
    }

    private static <S> int dispatchReset(CommandContext<S> context,
                                         Function<S, Consumer<Component>> feedback,
                                         ResetDispatch dispatch,
                                         boolean confirmed, boolean forceVoxyWipe) {
        dispatch.reset(feedback.apply(context.getSource()), confirmed, forceVoxyWipe);
        return Command.SINGLE_SUCCESS;
    }

    /** /lss trace. */
    public static void toggleTrace(Consumer<Component> feedback) {
        var result = ClientTraceLog.toggle();
        if (result.path() != null) {
            feedback.accept(Component.literal(
                    Brand.shortName() + " trace STARTED: " + result.path()).withStyle(ChatFormatting.GOLD));
        } else if (result.failed()) {
            feedback.accept(Component.literal(
                    Brand.shortName() + " trace FAILED to start — see the log.").withStyle(ChatFormatting.RED));
        } else {
            feedback.accept(Component.literal(
                    Brand.shortName() + " trace stopped.").withStyle(ChatFormatting.GOLD));
        }
    }

    /** Standalone entry, independent of Sodium and request-manager creation. */
    public static void showStatus() {
        ClientStatus.requestOpen();
    }

    public static void exportDiagnostics(Consumer<Component> feedback) {
        var snapshot = ClientStatus.latest();
        if (snapshot == null) {
            feedback.accept(Component.translatable("lss.status.export_waiting"));
            return;
        }
        var ticket = ClientStatus.reserveExportFeedback(snapshot.lifecycle(), feedback);
        if (ticket == null) {
            feedback.accept(Component.translatable("lss.status.export_busy"));
            return;
        }
        try {
            dev.vox.lss.common.diagnostics.DiagnosticExport.write(
                    dev.vox.lss.platform.LoaderServices.get().gameDir().resolve(Brand.lowerShortName() + "-diagnostics"), snapshot)
                    .whenComplete((path, error) -> {
                        // The worker and queued owner task retain only an immutable ticket
                        // and sanitized text, never the source, screen, world or exception.
                        String exportedPath = error == null ? path.toString() : null;
                        net.minecraft.client.Minecraft.getInstance().execute(() ->
                                ClientStatus.completeExportFeedback(ticket, (exportedPath == null
                                        ? Component.translatable("lss.status.export_failed")
                                        : Component.translatable("lss.status.export_success", exportedPath)).getString()));
                    });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            ClientStatus.releaseExportFeedback(ticket);
            feedback.accept(Component.translatable("lss.status.export_busy"));
        } catch (RuntimeException | Error failure) {
            ClientStatus.releaseExportFeedback(ticket);
            throw failure;
        }
    }

    /**
     * The whole client command tree under {@code root} (0.23.0 plan §4): one builder for both
     * loaders and for every name the build answers to. Each name gets its own tree; a
     * Brigadier redirect would skip the root's requirement and has no bare form.
     */
    public static <S> LiteralArgumentBuilder<S> tree(String root,
            Function<String, LiteralArgumentBuilder<S>> literal,
            Function<S, Consumer<Component>> feedback) {
        return literal.apply(root)
                .then(literal.apply("clearcache").executes(context -> {
                    clearCache(feedback.apply(context.getSource()));
                    return Command.SINGLE_SUCCESS;
                }))
                .then(literal.apply("fillmap").executes(context -> {
                    fillMap(feedback.apply(context.getSource()));
                    return Command.SINGLE_SUCCESS;
                }).then(literal.apply("stop").executes(context -> {
                    stopFillMap(feedback.apply(context.getSource()));
                    return Command.SINGLE_SUCCESS;
                })))
                // Issue #4: the reset subtree (incl. `voxy-force`) is built once, here.
                .then(resetSubtree(literal, feedback))
                .then(reloadSubtree(literal, feedback))
                .then(statusSubtree(literal))
                .then(diagnosticsSubtree(literal, feedback))
                .then(literal.apply("diag").executes(context -> {
                    showDiagnostics(feedback.apply(context.getSource()));
                    return Command.SINGLE_SUCCESS;
                }))
                .then(literal.apply("trace").executes(context -> {
                    toggleTrace(feedback.apply(context.getSource()));
                    return Command.SINGLE_SUCCESS;
                }));
    }

    /** Whether the server's command list, as this client holds it now, has a root called
     *  {@code name}. Loaders merge client commands into that list, so the answer is only the
     *  server's own before the merge (see {@code ExtraCommandRootGuard}). */
    public static boolean commandListHas(String name) {
        var connection = net.minecraft.client.Minecraft.getInstance().getConnection();
        if (connection == null) return false;
        // LINE FLAVOR (26.4): the list is a SuggestionBox (getCommands() is gone).
        return rootOf(connection.commandSuggestions(), connection.getSuggestionsProvider())
                .getChild(name) != null;
    }

    /** LINE FLAVOR (26.4): the root of the command tree a SuggestionBox holds. A box keeps
     *  its dispatcher to itself; a parse of nothing consumes no node and hands out the
     *  tree's root ({@code ClientCommandListRootTest} holds that to the game's class). */
    static com.mojang.brigadier.tree.CommandNode<net.minecraft.commands.suggestions.SuggestionContext> rootOf(
            net.minecraft.commands.SuggestionBox box, net.minecraft.commands.suggestions.SuggestionContext context) {
        return box.parse("", context).parseResults().getContext().getRootNode();
    }

    /** The identity of the server's command list this client holds now; null when not connected. */
    public static Object commandList() {
        var connection = net.minecraft.client.Minecraft.getInstance().getConnection();
        // LINE FLAVOR (26.4): the SuggestionBox. The game makes a new one for every
        // command list the server sends (SuggestionBox.fromPacket) and carries the
        // current one across the configuration phase (CommonListenerCookie).
        return connection == null ? null : connection.commandSuggestions();
    }

    public static <S> LiteralArgumentBuilder<S> reloadSubtree(
            Function<String, LiteralArgumentBuilder<S>> literal,
            Function<S, Consumer<Component>> feedback) {
        return literal.apply("reload").executes(context -> {
            LSSClientConfig.CONFIG.reload(feedback.apply(context.getSource()));
            return Command.SINGLE_SUCCESS;
        });
    }

    public static <S> LiteralArgumentBuilder<S> statusSubtree(
            Function<String, LiteralArgumentBuilder<S>> literal) {
        return literal.apply("status").executes(context -> { showStatus(); return Command.SINGLE_SUCCESS; });
    }

    public static <S> LiteralArgumentBuilder<S> diagnosticsSubtree(
            Function<String, LiteralArgumentBuilder<S>> literal,
            Function<S, Consumer<Component>> feedback) {
        return literal.apply("diagnostics").then(literal.apply("export").executes(context -> {
            exportDiagnostics(feedback.apply(context.getSource()));
            return Command.SINGLE_SUCCESS;
        }));
    }

    /** The conditional {@code Light:} diagnostics line, or null when both counters are zero. */
    static String lightLine(long estimated, long failed) {
        if (estimated <= 0 && failed <= 0) return null;
        return "Light: sky_estimated=" + estimated + (failed > 0 ? ", sky_estimate_failed=" + failed : "");
    }

    /** /lss diag. */
    public static void showDiagnostics(Consumer<Component> feedback) {
        var snapshot = ClientStatus.latest();
        ClientStatusComponents.lines(snapshot).forEach(feedback);
        var details = snapshot == null ? null : snapshot.details();
        if (details == null) return;

        feedback.accept(Component.literal("=== " + Brand.shortName() + " Client Diagnostics ===").withStyle(ChatFormatting.GOLD));

        // Connection line
        int serverDist = details.getServerLodDistance();
        int effectiveDist = details.getEffectiveLodDistanceChunks();
        feedback.accept(Component.literal(String.format(
                "Connection: server_lod_dist=%d, effective_dist=%d",
                serverDist, effectiveDist
        )).withStyle(ChatFormatting.GRAY));

        // Throughput line
        long received = details.getColumnsReceived();
        long bytes = details.getBytesReceived();
        long dropped = details.getColumnsDropped();
        long startMs = details.getConnectionStartMs();
        long uptimeSec = startMs > 0 ? (snapshot.capturedAtMillis() - startMs) / 1000 : 0;
        feedback.accept(Component.literal(String.format(
                "Throughput: received=%d (%s), dropped=%d, recv_rate=%s/s, req_rate=%s/s, uptime=%s",
                received, DiagnosticsFormatter.formatBytes(bytes), dropped,
                DiagnosticsFormatter.formatRate(details.getReceiveRate()), DiagnosticsFormatter.formatRate(details.getRequestRate()),
                DiagnosticsFormatter.formatUptime(uptimeSec)
        )).withStyle(ChatFormatting.GRAY));

        // Queue line
        int queued = details.getQueuedColumnCount();
        feedback.accept(Component.literal(String.format(
                "Queue: queued=%d/%d",
                queued, ClientColumnProcessor.MAX_QUEUED_COLUMNS
        )).withStyle(ChatFormatting.GRAY));

        // Columns line
        int receivedCols = details.getReceivedColumnCount();
        int empty = details.getEmptyColumnCount();
        int dirty = details.getDirtyColumnCount();
        feedback.accept(Component.literal(String.format(
                "Columns: received=%d, empty=%d, dirty=%d, ingest_failed=%d, ingest_parked=%d",
                receivedCols, empty, dirty, details.getTotalIngestFailures(),
                details.getIngestParkedCount()
        )).withStyle(ChatFormatting.GRAY));

        // Light line (issue #382, conditional slot): columns that arrived with terrain
        // and no sky light and were lit by the client's estimate. Non-zero means the
        // server holds chunks saved without light (a world upgrade strips it).
        // sky_estimate_failed, only when non-zero: columns whose estimate threw and that
        // were delivered as they arrived (dark); the first one per session is in the log.
        String lightLine = lightLine(details.getSkyEstimatedColumns(), details.getSkyEstimateFailures());
        if (lightLine != null) {
            feedback.accept(Component.literal(lightLine).withStyle(ChatFormatting.GRAY));
        }
        // Voxy light line (conditional): what reached Voxy without sky light, and what the
        // border fill is holding back until its sky light can be read (issue #429). Zero
        // everywhere means the terrain was lit when it was handed over.
        String voxyLight = dev.vox.lss.compat.VoxyLightStats.diagLineOrNull(
                details.getVoxySectionsWithoutSky(), details.getBorderFillSkyHolds(),
                details.getBorderFillSkyWaiting(), details.getBorderFillSkyOldestWaitMs());
        if (voxyLight != null) {
            feedback.accept(Component.literal(voxyLight).withStyle(ChatFormatting.GRAY));
        }

        // Responses line
        feedback.accept(Component.literal(String.format(
                "Responses: columns=%d, up_to_date=%d, not_generated=%d",
                details.getTotalColumnsReceived(), details.getTotalUpToDate(),
                details.getTotalNotGenerated()
        )).withStyle(ChatFormatting.GRAY));

        // Requests line
        feedback.accept(Component.literal(String.format(
                "Requests: send_cycles=%d, total_requested=%d",
                details.getTotalSendCycles(), details.getTotalPositionsRequested()
        )).withStyle(ChatFormatting.GRAY));

        // Scan line
        int confirmedRing = details.getConfirmedRing();
        int scanRing = details.getScanRing();
        int maxRing = details.getEffectiveLodDistanceChunks();
        // ring_skips: rings the leaf fast path confirmed without a per-position walk
        // (the legacy arm's quadtree path, gated by enableQuadtreeScan — AND the
        // hybrid walk's phase-1 skips, which are gate-independent and make this
        // unconditionally large on the hybrid arm: NOT a dirty-dispersion signal
        // there, §7). valve: reopened-ring valve overflows this session (the
        // quadtree plan's phase-0 B1 field measurement — on the LEGACY arm nonzero
        // on a busy server means dirty broadcasts genuinely disperse past 64 rings).
        // near_rings: hybrid phase-1 rings that emitted/observed needy work last
        // walk — the §7/§9 in-band instrument: active during near fill, ~0 at
        // convergence (always 0 on the legacy arm).
        feedback.accept(Component.literal(String.format(
                "Scan: confirmed=%d, reopened=%d, scanning=%d/%d, missing_vanilla=%d, fast=%d, ring_skips=%d, valve=%d, region_span=%d, region_skips=%d, audit_heals=%d, near_rings=%d",
                confirmedRing, details.getReopenedRingCount(), scanRing, maxRing,
                details.getMissingVanillaChunks(), details.getFastScans(),
                details.getQuadRingSkips(), details.getValveTrips(),
                details.getRegionSpan(), details.getRegionSkips(), details.getAuditHeals(),
                details.getNearRings()
        )).withStyle(ChatFormatting.GRAY));

        // Region summaries (§6 attributability): rendered once any summary applied —
        // why the want-set skipped revalidating the clean bulk after this rejoin.
        // Stamps counters included in the gate (final panel): a session whose summary
        // frame was lost but whose stamps flowed would otherwise hide its only
        // instrument for the applied/ignored counts.
        if (details.getSummaryTilesClean() + details.getSummaryTilesStale()
                + details.getSummaryTilesUnknown() + details.getSummaryTilesNoRegion()
                + details.getSummaryStampsApplied() + details.getSummaryStampsIgnored() > 0) {
            feedback.accept(Component.literal(String.format(
                    "Summary: tiles clean=%d stale=%d unknown=%d no_region=%d, columns_validated=%d, stamps applied=%d ignored=%d",
                    details.getSummaryTilesClean(), details.getSummaryTilesStale(),
                    details.getSummaryTilesUnknown(), details.getSummaryTilesNoRegion(),
                    details.getSummaryColumnsValidated(), details.getSummaryStampsApplied(),
                    details.getSummaryStampsIgnored()
            )).withStyle(ChatFormatting.GRAY));
        }

        // Budget line (ingest_backlog: the consumer-reported pending sections driving the
        // #71 taper/halt; -1 = no consumer reports. rate_cap: the manual column-rate cap,
        // 0=off; rate_gated: TICKS the cap's spacing gate held a would-be fast fire back
        // (one delayed fire can count several) — nonzero means the knob is binding, the
        // discriminator for weak-client reports)
        int budget = details.getLastBudget();
        int lastQueued = details.getLastQueued();
        // Far players (E1, conditional slot — rendered once any far-player state
        // exists; inert sessions never see it).
        if (details.farPlayersLine() != null) feedback.accept(Component.literal(details.farPlayersLine()).withStyle(ChatFormatting.GRAY));
        if (details.farRendererLine() != null) feedback.accept(Component.literal(details.farRendererLine()).withStyle(ChatFormatting.GRAY));

        feedback.accept(Component.literal(String.format(
                "Budget: used=%d/%d, ingest_backlog=%d, rate_cap=%d, governed=%s, rate_gated=%d",
                lastQueued, budget, details.getLastIngestBacklog(),
                details.rateCap(),
                details.getGovernedRateLabel(), details.getRateGated()
        )).withStyle(ChatFormatting.GRAY));

        // The two-axis cache key (cache-alias-keying-and-reset-override-plan.md §2.1):
        // both axes and the reason branch.
        var cacheLine = details.describeCacheKey();
        if (cacheLine != null) {
            feedback.accept(Component.literal("Cache: " + cacheLine)
                    .withStyle(ChatFormatting.GRAY));
        }
        // Xaero map bridge (issue #223, conditional slot — present only when Xaero's
        // World Map was detected at init; the Summary-line precedent).
        var xaeroLine = details.xaeroDiagLine();
        if (xaeroLine != null) {
            feedback.accept(Component.literal(xaeroLine).withStyle(ChatFormatting.GRAY));
        }
        // JourneyMap map ingestion (map-ingestion plan §3.8, same conditional slot).
        var journeyMapLine = details.journeyMapDiagLine();
        if (journeyMapLine != null) {
            feedback.accept(Component.literal(journeyMapLine).withStyle(ChatFormatting.GRAY));
        }
        // Map fill (issue #380, conditional): what a map that is being written is owed,
        // and how far a fill has come.
        var mapFillLine = details.mapFillDiagLine();
        if (mapFillLine != null) {
            feedback.accept(Component.literal(mapFillLine).withStyle(ChatFormatting.GRAY));
        }
    }
}
