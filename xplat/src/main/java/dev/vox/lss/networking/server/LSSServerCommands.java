package dev.vox.lss.networking.server;

import dev.vox.lss.common.Brand;
import dev.vox.lss.common.DiagnosticsFormatter;
import dev.vox.lss.common.LSSConstants;
import dev.vox.lss.config.LSSServerConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;


/** The shared /lsslod tree + handlers (xplat since N-2): each loader registers it
 *  through its own command event — Fabric via CommandRegistrationCallback in
 *  LSSServerNetworking.init(), NeoForge via RegisterCommandsEvent. Handlers read the
 *  per-loader {@code LSSServerNetworking.getRequestService()} holder (same-FQN twin
 *  contract, plan §1.1). */
public class LSSServerCommands {
    private static int reload(CommandSourceStack source) {
        sendSettingsProblems(source);
        var config = LSSServerConfig.CONFIG;
        var service = LSSServerNetworking.getRequestService();
        dev.vox.lss.common.config.SettingsReload.Owner owner = action -> {
            if (service != null) return service.submitSettingsControl(() -> { action.run(); return null; });
            var receipt = new java.util.concurrent.CompletableFuture<Void>();
            source.getServer().execute(() -> {
                if (source.getServer().isStopped()) {
                    receipt.completeExceptionally(new IllegalStateException("Server stopped"));
                    return;
                }
                try { action.run(); receipt.complete(null); }
                catch (Throwable failure) { receipt.completeExceptionally(failure); }
            });
            return receipt;
        };
        source.sendSuccess(() -> Component.literal("Reading " + config.settingsPath() + "…"), false);
        config.reloadOwned(owner, (previous, next, revision) -> service == null
                ? java.util.concurrent.CompletableFuture.completedFuture(null)
                : service.reconcileSettings(previous, next, revision)).whenComplete((result, failure) -> {
            if (failure != null) {
                String message = "Reload failed: " + dev.vox.lss.common.config.SettingsReload.headline(failure);
                // Everything wrong with the file, so it is fixed once (0.23.0 plan §1).
                var problems = dev.vox.lss.common.config.SettingsReload.problemLines(failure);
                dev.vox.lss.common.LSSLogger.warn(message);
                problems.forEach(line -> dev.vox.lss.common.LSSLogger.warn("  " + line));
                source.getServer().execute(() -> {
                    source.sendFailure(Component.literal(message));
                    problems.forEach(line -> source.sendFailure(Component.literal("  " + line)));
                });
            } else {
                var lines = new java.util.ArrayList<>(dev.vox.lss.common.config.ReloadFeedback.lines(config.settingsPath(), result));
                if (service != null && result.status() != dev.vox.lss.common.config.SettingsReload.Status.UNCHANGED) {
                    // Captured on the service owner before reconciliation completed.
                    var feedback = service.settingsFeedback();
                    if (feedback.revision() == result.revision()) {
                        lines.removeIf(line -> line.startsWith("Existing legacy clients may"));
                        if (feedback.legacyReconnects() > 0)
                            lines.add(feedback.legacyReconnects() + " legacy client(s) need to reconnect for the new distance or generation policy.");
                        dev.vox.lss.common.config.ReloadFeedback.applyMapPolicyOutcome(lines,
                                feedback.mapPolicyArmed(), feedback.mapPolicyRevoked());
                        lines.addAll(feedback.draining());
                    }
                }
                lines.forEach(dev.vox.lss.common.LSSLogger::info);
                source.getServer().execute(() -> lines.forEach(line ->
                        source.sendSuccess(() -> Component.literal(line), false)));
            }
        });
        return 1;
    }

    private static int exportDiagnostics(CommandSourceStack source) {
        var service = LSSServerNetworking.getRequestService();
        var config = dev.vox.lss.config.LSSServerConfig.CONFIG;
        var snapshot = new dev.vox.lss.common.diagnostics.ServerStatusSnapshot(1, System.currentTimeMillis(),
                service != null, config.enabled(), config.enabled() && service != null
                        && service.getGenerationService() != null && service.getGenerationService().isAdmissionEnabled(),
                config.generationConfiguredForRestart(), config.lodDistanceChunks(),
                service == null ? 0 : service.getUptimeSeconds(),
                service == null ? 0 : service.getTickDiag().getTotalSectionsSent(),
                service == null ? 0 : service.getTickDiag().getTotalBytesSent(),
                service == null ? 0 : service.getTickDiag().getTotalWireBytesSent(),
                service == null ? 0 : service.getWindowBandwidthRate(),
                dev.vox.lss.platform.LoaderServices.get().diagnosticVersions());
        try {
            var job = dev.vox.lss.common.diagnostics.DiagnosticExport.submitServer(
                    dev.vox.lss.platform.LoaderServices.get().gameDir().resolve(Brand.lowerShortName() + "-diagnostics"), snapshot);
            String queued = "Diagnostics export queued: " + job.target()
                    + "; completion is reported in the server log.";
            source.sendSuccess(() -> Component.literal(queued), false);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            source.sendFailure(Component.literal("Diagnostics exporter busy; retry after the current export."));
        }
        return com.mojang.brigadier.Command.SINGLE_SUCCESS;
    }

    /**
     * The command's gate as the game's own kind of requirement, a permission check, and
     * not a bare predicate. From Minecraft 26.4 a command tree is converted for parsing
     * and for suggestions ({@code CommandBox.convertNodePermissionCheck}), and a node whose
     * requirement is anything but a {@code PermissionProviderCheck} stops the server at
     * start ("Unsupported predicate"). Up to 26.3 this is the same test the lambda made:
     * {@code source.permissions().hasPermission(COMMANDS_GAMEMASTER)}.
     */
    private static final net.minecraft.server.permissions.PermissionProviderCheck<CommandSourceStack> GAMEMASTER =
            Commands.hasPermission(new net.minecraft.server.permissions.PermissionCheck.Require(
                    Permissions.COMMANDS_GAMEMASTER));

    private static boolean permissionLevelAllows(CommandSourceStack source) {
        return GAMEMASTER.test(source);
    }

    /** Whether {@code player} may run this command (the settings-problem chat line's audience). */
    static boolean mayRun(net.minecraft.server.level.ServerPlayer player) {
        return dev.vox.lss.platform.LoaderServices.get().mayRunServerCommand(player,
                permissionLevelAllows(player.createCommandSourceStack()));
    }

    /** The block about a settings file that did not load at startup; nothing when it loaded.
     *  Help, diag and a failed reload open with it (0.23.0 plan §1). */
    private static void sendSettingsProblems(CommandSourceStack source) {
        var config = LSSServerConfig.CONFIG;
        if (config.startupProblems().isEmpty()) return;
        for (String line : dev.vox.lss.common.config.SettingsProblemText.serverBlock(
                config.settingsFileName(), config.startupProblems()))
            source.sendFailure(Component.literal(line));
    }

    public static void register(com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher) {
            dispatcher.register(
                    Commands.literal(Brand.serverCommand())
                            .requires(GAMEMASTER)
                            // Bare root = help (v0.11.0 stage C; a bare /lsslod used to
                            // be a Brigadier parse error). Review-verified safe: the
                            // .requires gate sits on THIS root literal, so a
                            // permissionless parse still consumes zero nodes.
                            .executes(ctx -> showHelp(ctx.getSource()))
                            .then(Commands.literal("help")
                                    .executes(ctx -> showHelp(ctx.getSource()))
                            )
                            .then(Commands.literal("stats")
                                    .executes(ctx -> showStats(ctx.getSource()))
                            )
                            .then(Commands.literal("diagnostics")
                                    .then(Commands.literal("export").executes(ctx -> exportDiagnostics(ctx.getSource()))))
                            .then(Commands.literal("diag")
                                    .executes(ctx -> showDiagnostics(ctx.getSource()))
                            )
                            .then(Commands.literal("reload").executes(ctx -> reload(ctx.getSource())))
                            .then(Commands.literal("store")
                                    .then(Commands.literal("status")
                                            .executes(ctx -> storeStatus(ctx.getSource())))
                                    .then(Commands.literal("invalidate")
                                            .then(Commands.literal("all")
                                                    .executes(ctx -> storeInvalidateAll(ctx.getSource()))))
                                    .then(Commands.literal("backfill")
                                            .then(Commands.literal("start")
                                                    .executes(ctx -> backfill(ctx.getSource(), "start")))
                                            .then(Commands.literal("stop")
                                                    .executes(ctx -> backfill(ctx.getSource(), "stop")))
                                            .then(Commands.literal("status")
                                                    .executes(ctx -> backfill(ctx.getSource(), "status")))
                                    )
                            )
            );
    }

    private static int showHelp(CommandSourceStack source) {
        sendSettingsProblems(source);
        for (var line : dev.vox.lss.common.CommandHelp.lines(Brand.serverCommand(), true)) {
            source.sendSuccess(() -> Component.literal(line), false);
        }
        return 1;
    }

    /** Phase 5 ops: one-line store health for "are LODs stale?" triage. */
    private static int storeStatus(CommandSourceStack source) {
        var service = LSSServerNetworking.getRequestService();
        if (service == null) {
            source.sendFailure(Component.literal(Brand.shortName() + " LOD request processing is not active"));
            return 0;
        }
        var store = service.getLodStore();
        if (store == null) {
            source.sendSuccess(() -> Component.literal("LOD store: off/unavailable"), false);
            return 1;
        }
        String line = "LOD store: " + store.diagnostics().formatToken(store.mode())
                // Review B1: a latched store must LOOK dead in the triage tool —
                // "latched" / "sweeping" / "ok", never a healthy token with frozen
                // counters.
                + " state=" + store.stateToken()
                    + (store instanceof dev.vox.lss.common.store.SqliteLodStore
                       ? " driver=private/" + dev.vox.lss.common.store.SqliteDriverRuntime.VERSION : "")
                + " db=" + (store.diagnostics().getDbBytes() >> 20) + "MB wal="
                + (store.diagnostics().getWalBytes() >> 20) + "MB sweep_drops="
                + store.diagnostics().getSweepDrops()
                // The one-shot cap log (§2) points here — the ongoing capped
                // steady-state must stay diagnosable without any log line.
                + " evicted=" + store.diagnostics().getSqlEvictions()
                // C4: background-migration progress (empty once every row is v20).
                + store.migrationStatusToken();
        var backfill = service.getStoreBackfill();
        String bf = backfill == null ? "" : " | backfill: " + backfill.statusLine();
        source.sendSuccess(() -> Component.literal(line + bf), false);
        return 1;
    }

    /** Phase 5 ops: the admin remediation lever for "LODs look stale" — tombstones and
     *  deletes every stored row in every dimension the service knows (backfill
     *  done-marks reset with them); the store re-warms from serves (and the backfill,
     *  if enabled). The timestamp cache is deliberately NOT touched — its stamps
     *  describe REGION truth, not store contents (see
     *  RequestProcessingService.invalidateStoreAllDimensions). */
    private static int storeInvalidateAll(CommandSourceStack source) {
        var service = LSSServerNetworking.getRequestService();
        if (service == null || service.getLodStore() == null) {
            source.sendFailure(Component.literal("LOD store not active"));
            return 0;
        }
        if (!service.invalidateStoreAllDimensions()) {
            // Unreachable since the in-memory tier's deletion (a non-null store is always
            // SQLite); kept as defensive armor with an honest message.
            source.sendFailure(Component.literal(
                    "Invalidate-all requires the persistent SQLite store engine"));
            return 0;
        }
        source.sendSuccess(() -> Component.literal(
                "LOD store: dropping all rows (background) — re-warms from serves"), true);
        return 1;
    }

    /** The Phase 4 backfill verbs. Requires lodStore=full with a live SQLite store
     *  (the backfill's only target — a memory store's work would evaporate at restart). */
    private static int backfill(CommandSourceStack source, String verb) {
        var service = LSSServerNetworking.getRequestService();
        if (service == null) {
            source.sendFailure(Component.literal(Brand.shortName() + " LOD request processing is not active"));
            return 0;
        }
        var backfill = service.getStoreBackfill();
        if (backfill == null) {
            source.sendFailure(Component.literal(
                    "Store backfill unavailable — requires storage.lod_store.enabled with a running SQLite store"));
            return 0;
        }
        switch (verb) {
            case "start" -> {
                if (!LSSServerConfig.CONFIG.lodStoreBackfill()) {
                    source.sendFailure(Component.literal("Backfill is disabled; edit storage.lod_store.backfill.enabled and reload."));
                    return 0;
                }
                boolean started = backfill.start();
                if (!started && !backfill.isRunning()) {
                    source.sendFailure(Component.literal("Store backfill could not start; check store status and try again"));
                    return 0;
                }
                source.sendSuccess(() -> Component.literal(started
                        ? "Store backfill started (background, yields to players)"
                        : "Store backfill already running"), true);
            }
            case "stop" -> {
                boolean stopped = backfill.stop();
                source.sendSuccess(() -> Component.literal(stopped
                        ? "Store backfill stop requested (finishes the current column)"
                        : "Store backfill is not running"), true);
            }
            default -> source.sendSuccess(() -> Component.literal(
                    "Store backfill: " + backfill.statusLine()), false);
        }
        return 1;
    }

    private static int showStats(CommandSourceStack source) {
        var service = LSSServerNetworking.getRequestService();
        if (service == null) {
            source.sendFailure(Component.literal(Brand.shortName() + " LOD request processing is not active"));
            return 0;
        }

        var players = service.getPlayers();
        if (players.isEmpty()) {
            source.sendSuccess(() -> Component.literal("No players connected with " + Brand.shortName()), false);
            return 1;
        }

        source.sendSuccess(() -> Component.literal("=== " + Brand.shortName() + " LOD Request Stats ==="), false);
        for (var state : players.values()) {
            String line = DiagnosticsFormatter.formatStatsLine(state);
            source.sendSuccess(() -> Component.literal(line), false);
        }
        return 1;
    }

    private static int showDiagnostics(CommandSourceStack source) {
        sendSettingsProblems(source);
        var service = LSSServerNetworking.getRequestService();
        if (service == null) {
            source.sendFailure(Component.literal(Brand.shortName() + " LOD request processing is not active"));
            return 0;
        }

        var config = LSSServerConfig.CONFIG;
        var genService = service.getGenerationService();
        var data = DiagnosticsFormatter.collectDiagData(
                config.enabled(), config.lodDistanceChunks(),
                config.bytesPerSecondPerPlayer(), config.bytesPerSecondGlobal(),
                config.sendQueueLimitPerPlayer(),
                service.getUptimeSeconds(), service.getTickDiagnostics(), service.getWindowBandwidthRate(),
                service.getTickDiag().getTotalSectionsSent(), service.getTickDiag().getTotalBytesSent(),
                service.getTickDiag().getTotalWireBytesSent(),
                service.getOffThreadProcessor().getDiagnostics(), service.getDiskReader(),
                service.getBandwidthLimiter(),
                config.enableChunkGeneration() && genService != null
                        ? genService.getDiagnostics() + service.getOffThreadProcessor().generationBoundsDiag() : null,
                // LIVE store mode, not the config's ask (review MINOR-3): a codec-probe
                // degrade renders store=unavailable, never a lying store=memory h=0.
                // enabled=false is an OFF store, not a degraded one — without that term
                // a disabled server rendered store=unavailable, which reads as the
                // degraded-boot state (codec or SQLite-init failure), sending admins
                // after a problem that does not exist (v0.9.0 final review).
                !config.enabled()
                        || dev.vox.lss.common.store.LodStoreMode.normalize(config.lodStore())
                                == dev.vox.lss.common.store.LodStoreMode.OFF
                        ? dev.vox.lss.common.store.LodStoreMode.OFF
                        : (service.getLodStore() != null ? service.getLodStore().mode() : null),
                service.getOffThreadProcessor().getStoreDiagnostics(),
                service.getPlayers().values()
        ).withV16Line(service.getV16CompatManager().diagLineOrNull())
                .withV18Line(service.getDialectTracker().diagLine())
                .withFarPlayersLine(farPlayersDiagLineOrNull(service))
                .withSummaryLine(summaryDiagLineOrNull(service))
                .withXrayLine(xrayDiagLine())
                .withMoveTraceLine(moveTraceDiagLineOrNull())
                .withYieldLine(DiagnosticsFormatter.yieldDiagLineOrNull(
                        config.lodYieldsToVanillaTransport(), service.getTickDiag()))
                .withGateLine(serviceGateDiagLineOrNull(config, service))
                // exempt= is the sweep's cached count (no permission read here); the provider
                // token says whether a permission backend can grant the exemption at all
                // (map-ingestion permission plan §3.5 — "none" = nobody is exempt).
                .withMapPolicyLine(!config.requestNoMapIngestion() ? null
                        : dev.vox.lss.common.MapPolicy.diagLineOrNull(true,
                                service.getServiceGateState().deniedCount(
                                        dev.vox.lss.common.ServiceGateState.REASON_MAP_POLICY),
                                service.getServiceGateState().mapPolicyExemptCount(),
                                dev.vox.lss.platform.LoaderServices.get().permissionProviderToken()))
                .withDirtyLine(dirtyDiagLine(service));

        for (var line : DiagnosticsFormatter.formatDiagnostics(data)) {
            source.sendSuccess(() -> Component.literal(line), false);
        }
        String offLine = config.unservedWorldsDiagLineOrNull();
        if (offLine != null) source.sendSuccess(() -> Component.literal(offLine), false);
        // The time limit on serving loaded chunks from memory. Absent until it has acted.
        String loadedServes = service.probeDiagLineOrNull();
        if (loadedServes != null) source.sendSuccess(() -> Component.literal(loadedServes), false);
        // Loaded chunks serialized for a request, and requests that reused one. Absent until there was one.
        String sharedServes = service.sharedServesDiagLineOrNull();
        if (sharedServes != null) source.sendSuccess(() -> Component.literal(sharedServes), false);
        // Column packets that skipped Minecraft's own compression. Absent until one did.
        String passthrough = ColumnPacketPassthrough.diagLineOrNull();
        if (passthrough != null) source.sendSuccess(() -> Component.literal(passthrough), false);
        // Failures the mod survived and counted. Absent when there were none.
        String recovered = dev.vox.lss.common.FaultCounters.global().diagLine();
        if (!recovered.isEmpty()) source.sendSuccess(() -> Component.literal(recovered), false);
        return 1;
    }

    /** The dirty-broadcast one-liner (xaero-scatter-remediation-plan.md WI-1a): saves that
     *  marked vs saves the content filter suppressed, chunk-LOAD baselines (0 on a lively
     *  server = this chunk system never fires the load event — the WI-1b live instrument),
     *  and the live baseline count. Fabric/NeoForge only: Paper's dirty detection is
     *  event-driven and has no content filter. */
    static String dirtyDiagLine(RequestProcessingService service) {
        var filter = service.getDirtyContentFilter();
        return String.format("Dirty: marked=%d, suppressed=%d, seeded_load=%d, entries=%d",
                service.getDirtyTracker().getTotalMarked(), filter.getTotalSuppressed(),
                filter.getTotalSeededLoads(), filter.entryCount());
    }

    /** The service-gate one-liner (plan §2.5): present only while the key is armed;
     *  the provider token is the LOADER's fact (the LoaderServices seam — "none" when
     *  no backend resolved, the armed-gate-serves-everyone shape an admin must see). */
    private static String serviceGateDiagLineOrNull(LSSServerConfig config,
                                                    RequestProcessingService service) {
        if (!config.requireServicePermission()) return null;
        // denied= counts PERMISSION memo entries only: the memo also holds map-policy
        // refusals, which the separate MapPolicy: line reports (map-policy plan A3.5).
        return "Gate: requireServicePermission=on denied="
                + service.getServiceGateState().deniedCount(
                        dev.vox.lss.common.ServiceGateState.REASON_PERMISSION)
                + " provider=" + dev.vox.lss.platform.LoaderServices.get().permissionProviderToken();
    }

    private static String xrayDiagLine() {
        var manager = XrayMaskManager.current();
        return manager != null ? manager.diagLine() : "Xray: active=off, masked_sections=0";
    }

    /** Present ONLY while the tracer is active (move-desync-tracer-plan.md §2) — it is the
     *  post-deploy rung verification and the silent-rejection rate in one RCON call. */
    private static String moveTraceDiagLineOrNull() {
        var tracer = dev.vox.lss.trace.MoveDesyncTracer.active();
        return tracer != null ? tracer.diagLine() : null;
    }

    /** Present once far players have been touched (a subscriber exists or frames were ever
     *  sent), and whenever {@code far_players.map_markers} is not "off" (far players on maps,
     *  implementation review fold: an operator checks the setting on an empty server too).
     *  Inert servers at the default render nothing, so soak/benchmark diag output is
     *  byte-unchanged (E1 baseline neutrality). */
    private static String farPlayersDiagLineOrNull(
            RequestProcessingService service) {
        var fp = service.getFarPlayerService();
        if (fp == null) return null; // partial rigs (mocked service seams)
        var config = service.settingsConfig();
        String markers = config == null ? null : mapMarkersDiag(config.mapMarkers(), config.effectiveMapMarkers());
        boolean markersOn = config != null && !"off".equals(config.mapMarkers());
        if (!(fp.subscriberCount() > 0 || fp.rosterFramesSent() > 0 || fp.optedOut() > 0 || markersOn)) return null;
        return fp.diagLine(markers);
    }

    /** {@code map_markers=}'s value: the setting, and when far_players.mode switches it off, that
     *  it is not in effect. */
    static String mapMarkersDiag(String configured, String effective) {
        return configured.equals(effective) ? configured : configured + " (inactive: far_players.mode is off)";
    }

    /** Region summaries (P2 §6 attributability): present only once a request arrived. */
    private static String summaryDiagLineOrNull(RequestProcessingService service) {
        var rs = service.getRegionSummaries();
        return rs == null ? null : rs.diagnostics().diagLineOrNull();
    }
}
