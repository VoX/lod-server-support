package dev.vox.lss.networking.client;

import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.farplayers.FarPlayerClientTracker;
import dev.vox.lss.common.farplayers.FarPlayerDepthOrder;
import dev.vox.lss.common.farplayers.FarPlayerWire;
import dev.vox.lss.config.LSSClientConfig;
import dev.vox.lss.mixin.AccessorEntityRenderDispatcher;
import dev.vox.lss.mixin.AccessorLivingEntity;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh;
import net.fabricmc.fabric.api.client.renderer.v1.render.ChunkSectionLayerHelper;
import net.fabricmc.fabric.api.client.rendering.v1.SubmitRenderPhase;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelSubmitContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.object.equipment.ElytraModel;
import net.minecraft.client.model.object.skull.SkullModelBase;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.EquipmentAssetManager;
import net.minecraft.client.resources.model.EquipmentClientInfo;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityAttachment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.scores.Team;
import org.joml.Quaternionf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntSupplier;

/**
 * Far-player RemotePlayer proxies submitted through LevelRenderContext.
 * Renderer decisions are review-pinned in the far-player plan.
 *
 * <ul>
 *   <li><b>No glow, ever, by default</b> — {@code setGlowingTag(true)} is a
 *       through-wall outline that contradicts the privacy stance.</li>
 *   <li><b>No fog mixin</b> — a proxy beyond fog-end fades like terrain would;
 *       {@code farPlayersMaxRenderDistanceBlocks} is the alignment knob.</li>
 *   <li><b>Handoff = vanilla's own cull test</b> (E2 review M3 — this REPLACES the
 *       planned Euclidean ±16 band, decisions log entry 16): the proxy renders
 *       exactly when the REAL entity would not — {@code real == null || !chunkLoaded
 *       || !real.shouldRenderAtSqrDistance(camDistSq)}. A distance band measured
 *       Euclidean against square chunk geometry both double-rendered at the render
 *       square's diagonal AND left an invisibility annulus at high render distance
 *       (entity cull ~256 blocks sits far inside a 32-chunk circle). Keying on the
 *       same predicate both directions self-synchronizes the swap with vanilla's
 *       entity pop (the exact crossfade), so no hysteresis band is needed;
 *       {@code ClientEntityEvents.ENTITY_LOAD} stays as the same-frame kill when a
 *       real entity spawns in.</li>
 *   <li><b>Mounts (E3, R-10 v1.3)</b>: the rider renders at its OWN wire position
 *       (the server-side seated position already encodes the seat offset); the mount
 *       renders once per vehicle UUID at its own wire position driven by the RIDER's
 *       velocity hint; an edge-triggered persistent ride link (never per-frame
 *       eject/re-seat) makes isPassenger() true at extraction — vanilla's one path
 *       to seated legs. Degrade ladder in {@link FarPlayerMountLadder}: unknown/
 *       uncreatable types render the rider unmounted, ride-link failure renders
 *       standing at the mounted position — never a crash, never a floating sit.</li>
 *   <li><b>Containment</b>: the whole pass is latch-guarded — a renderer bug degrades
 *       to "no proxies" for the session, never a render-thread crash loop.</li>
 *   <li><b>Light, culling, tags, lift (2026-09-04, far-player-render-hardening-plan.md; ported
 *       to this line's render-state pipeline)</b>: proxies are lit with a sky-15 FLOOR (or
 *       full-bright, {@code farPlayersFullBright}) written into the extracted render state —
 *       never from the client's stored light data, which reads zero in the C2ME no-tick ring;
 *       the SUBMIT calls (only) are frustum-culled; LSS draws its own depth-tested,
 *       sneak-hidden, sqrt-scaled name tags through {@code submitText} (vanilla gates tags at
 *       its name-tag distance on every line); armor/held items are depth-lifted through a
 *       wrapping {@link LiftedSubmitCollector}; the model-parts byte is set so the overlay
 *       skin layers render. See {@code packedLightFor}/{@code isInFrustum}/{@code submitFarNameTag}.
 *       There is no batch to end on this line: the submit storage drains the frame's
 *       geometry itself (the 1.21.1 twins' {@code endLastBatch()} has no analogue here).</li>
 * </ul>
 *
 * <p>Threading: every touchpoint runs on the client MAIN thread, which IS the render
 * thread (network receivers hop via execute(), ENTITY_LOAD fires from addEntity,
 * COLLECT_SUBMITS is the main-thread extract/submit phase). snapshot() is a shallow
 * copy sharing mutable FarPlayerMotion — it is defense-in-depth, NOT a thread
 * boundary; do not move this pass off-thread trusting it (E2 review n9).
 */
public final class FarPlayerRenderer {

    /** Whether THIS loader's tree renders far players (the options catalog hides the
     *  renderer-only options where it does not — sodium-options-page-generations-plan.md
     *  implementation review). The NeoForge twin's render path is a no-op stub.
     *
     *
     *  <p><b>LINE STATE (26.4): on, and UNSEEN.</b> The renderer is ported to 26.4 and
     *  registered at a phase verified against the game's bytecode ({@link #initRenderer}
     *  has the facts). Nobody has looked at it yet: the far-player visual rows and a
     *  real-GPU look are its acceptance (26.4 line plan 3.3), and until they pass the
     *  rule there holds, "far players ship off on 26.4 with a note, never broken". Off
     *  is this constant set to false: {@link #initRenderer} then registers nothing, the
     *  renderer-only options are hidden, and, as on the NeoForge twin, the tracker, the
     *  wire channels and the capability bit stay as they are (the bit carries the
     *  player's sharing preference). */
    public static final boolean RENDER_AVAILABLE = true;

    /** Proxy entity-id base: far above vanilla's server-assigned counter AND disjoint
     *  from common mod-assigned blocks. Each id is
     *  additionally probed against the live level before use. */
    private static final int PROXY_ID_BASE = 1_900_000_000;

    private static final float WALK_ANIMATION_SCALE = 0.4f;
    /** Fold (e): the skin OVERLAY layers (jacket/sleeves/pants 1/64 block, hat 1/32 above the
     *  body) share the body's render type, so they cannot be depth-lifted like armor; past
     *  ~80 blocks their gap is under two depth steps and they z-fight the body — beyond this
     *  the proxy shows the base skin only (the cape bit still rides with an elytra). Only where
     *  the depth buffer needs the lift at all ({@link #liftNeeded}): where it does not, nothing
     *  fights, and the overlay layers are drawn at every distance. */
    private static final double OVERLAY_MAX_DISTANCE_BLOCKS = 80.0;
    private static final EquipmentSlot[] ARMOR_EQUIPMENT_SLOTS = {EquipmentSlot.HEAD, EquipmentSlot.CHEST,
            EquipmentSlot.LEGS, EquipmentSlot.FEET};

    private static volatile FarPlayerRenderer instance;

    private final Map<UUID, Proxy> proxies = new HashMap<>();
    /** Render-only mount instances by vehicle UUID (R-10): rider-velocity motion,
     *  evicted when no rider references the UUID in the current frame. Two riders
     *  sharing a vehicle render it ONCE (multi-passenger dedup = render dedup). */
    private final Map<UUID, MountInstance> vehicles = new HashMap<>();
    private final Set<UUID> activeVehicles = new HashSet<>();
    private final Set<UUID> submittedVehicles = new HashSet<>();
    private final FarPlayerMountLadder mountLadder = FarPlayerMountLadder.production();
    /** Small identity→Item cache (equipment strings repeat every frame). */
    /** Identity-string → Item memo. CAPPED (review-wave C-M2): every sibling
     *  structure carries explicit hostile-input armor (the tracker's 4096-identity
     *  cap, the mount ladder's 256-type cap) and this map was the one unbounded
     *  one — a hostile server feeding unique equipment identities grew client heap
     *  for the JVM's life. Past the cap, identities resolve uncached (correct,
     *  just unmemoized); the cache also empties with the proxies in clear(). */
    private static final int ITEM_CACHE_CAP = 1024;
    private final Map<String, Item> itemCache = new ConcurrentHashMap<>();
    private int nextProxyId = PROXY_ID_BASE;
    private boolean crashLatched;
    /** The pass's sentinel pose (review fold D1) — see markPose/unwindPose. */
    private PoseStack.Pose passMark;
    /** Last pass's counters for the /lss diag line ({@link #diagLine()}). */
    private int lastDrawn, lastCulled, lastMounts, lastTags;

    private static final class MountInstance {
        final net.minecraft.world.entity.Entity entity;
        final String typeIdentity;
        final dev.vox.lss.common.farplayers.FarPlayerMotion motion;
        long appliedStamp;
        Vec3 lastWalkPosition;

        MountInstance(net.minecraft.world.entity.Entity entity, String typeIdentity,
                      dev.vox.lss.common.farplayers.FarPlayerMotion motion) {
            this.entity = entity;
            this.typeIdentity = typeIdentity;
            this.motion = motion;
        }
    }

    /** Installed by {@link #initRenderer()} (called from
     *  {@code LSSClient}); static so the session-end path can clear it. */
    static void install(FarPlayerRenderer renderer) {
        instance = renderer;
    }

    /** Session end: proxies die AND the crash latch resets (E2 review m5 — one
     *  contained throw next session beats a per-JVM dead feature). */
    static void clearInstance() {
        var r = instance;
        if (r != null) {
            r.clear();
            r.crashLatched = false;
            r.mountLadder.reset(); // m7: type latches are per-session, as documented
        }
    }

    /** The ENTITY_LOAD edge trigger: a REAL player entity appearing kills its proxy
     *  the same frame (crossfade guard — never render both). Main client thread.
     *  CONTAINED (issue-#160 review MAJOR-1): this fires from ClientLevel's entity-add
     *  path during PACKET HANDLING with no latch above it, and stopRiding dispatches
     *  virtually into the modded vehicle class (Create's removePassenger reads
     *  contraption state a bare client-created instance does not have) — an escaping
     *  throw here crashed the client on the COMMON approach-a-mounted-far-player path.
     *  The proxy is already removed either way; a stuck link dies with it. */
    static void onRealPlayerLoad(UUID uuid) {
        var r = instance;
        if (r != null) {
            var removed = r.proxies.remove(uuid);
            if (removed != null && removed.isPassenger()) {
                try {
                    removed.stopRiding(); // m2: never leave the link on the live mount
                } catch (Throwable t) {
                    // Modded removePassenger threw on half-initialized state — the
                    // proxy is dropped regardless; nothing renders it again.
                }
            }
        }
    }

    void clear() {
        // Break ride links before dropping the maps. Per-mount containment (E3
        // review m5): eject runs virtual methods on possibly-modded entities, and
        // clear() is called from the crash-latch CATCH and from session end — a
        // throwing override must neither escape those paths nor strand the other
        // mounts' links.
        for (var mount : vehicles.values()) {
            try {
                mount.entity.ejectPassengers();
            } catch (Throwable ignored) {
                // Throwable, not Exception (issue-#160 review MINOR-3): clear() runs
                // INSIDE the whole-pass catch, so a LinkageError from a modded
                // removePassenger here would escape render() entirely — the one
                // remaining render-thread crash window. The maps drop either way; a
                // stuck link dies with the instance.
            }
        }
        proxies.clear();
        vehicles.clear();
        activeVehicles.clear();
        submittedVehicles.clear();
        itemCache.clear(); // C-M2: the memo empties with the session's proxies
    }

    /** The COLLECT_SUBMITS pass. */
    public void render(LevelSubmitContext context) {
        if (crashLatched) return;
        // Review fold (D1): run above a sentinel pose that is ALWAYS unwound — see markPose.
        PoseStack poseStack = context.poseStack();
        passMark = poseStack == null ? null : markPose(poseStack);
        try {
            renderContained(context);
        } catch (Throwable t) {
            crashLatched = true;
            clear();
            LSSLogger.error("Far-player renderer failed — proxies disabled for this session"
                    + " (a renderer bug must never take the render thread down)", t);
        } finally {
            if (passMark != null) unwindPose(poseStack, passMark);
            passMark = null;
        }
    }

    private void renderContained(LevelSubmitContext context) {
        var config = LSSClientConfig.CONFIG.snapshot().farPlayers();
        // The bit gate covers arm + the soak/benchmark properties; the EFFECTIVE
        // enabled term (explicit client visibility) is checked HERE because
        // the bit deliberately no longer carries it (the subscription is the prefs
        // carrier — E2 review M2): a disabled viewer still delivers its shareSelf
        // opt-out, it just renders nothing.
        if (FarPlayerClientSupport.capabilityBit() == 0
                || !config.enabled()) {
            if (!proxies.isEmpty() || !vehicles.isEmpty()) clear();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        var localPlayer = minecraft.player;
        var poseStack = context.poseStack();
        SubmitNodeCollector collector = context.submitNodeCollector();
        if (level == null || localPlayer == null || poseStack == null || collector == null) {
            clear();
            return;
        }
        CameraRenderState cameraState = context.levelState().cameraRenderState;
        // WI-3: the frame frustum — this line's context carries no accessor for it; the
        // extracted camera state does (public, non-null-initialised, so gate on initialized:
        // an uninitialised state = draw everything).
        Frustum frustum = cameraState.initialized ? cameraState.cullFrustum : null;

        FarPlayerClientTracker tracker = FarPlayerClientSupport.tracker();
        String trackerDimension = tracker.dimension();
        if (trackerDimension == null
                || !trackerDimension.equals(level.dimension().identifier().toString())) {
            clear();
            return;
        }

        Vec3 cameraPosition = minecraft.gameRenderer.mainCamera().position();
        var dispatcher = minecraft.getEntityRenderDispatcher();
        float partialTick = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        int animationTick = localPlayer.tickCount;
        long now = FarPlayerClientSupport.monotonicMillis();
        int maxRender = config.renderDistanceBlocks();
        int minRender = config.distance().minBlocks();
        boolean fullBright = config.fullBright();
        // F1/hide-GUI hides every tag (fold D3) — this line's hide-GUI flag lives on the HUD.
        boolean nameTags = config.nameTags() && !minecraft.gui.hud.isHidden();
        // Fold (e2): the equipment assets behind the armor layer's render-type identities
        // (private on the dispatcher — the accessor mixin; null = no tiering, uniform lift).
        EquipmentAssetManager equipmentAssets = ((AccessorEntityRenderDispatcher) dispatcher).lss$getEquipmentAssets();
        int drawn = 0, culled = 0, mounts = 0;
        List<PendingTag> pendingTags = new ArrayList<>();
        // The far plane this frame actually used (#364): a missing or overridden hook WARNs once.
        FarPlaneExtension.rendererPass(cameraState.depthFar);

        Set<UUID> active = new HashSet<>();
        for (var tracked : tracker.snapshot().values()) {
            var sample = tracked.motion().sample(now);
            Vec3 position = new Vec3(sample.x(), sample.y(), sample.z());
            double distance = position.distanceTo(localPlayer.position());
            if (distance < minRender || (maxRender > 0 && distance > maxRender)) {
                continue;
            }
            // The CAMERA distance drives the depth-resolution terms (the armor lift and the
            // overlay gate — freecam/replay, like the tag math); the render/animation caps
            // above stay on the player distance.
            double cameraDistance = position.distanceTo(cameraPosition);

            // Handoff = vanilla's own draw decision (M3 — see the class javadoc):
            // the proxy renders exactly when the real entity would not. Same
            // predicate both directions, so the swap is frame-synchronized with
            // vanilla's entity pop — no band, no flicker, no diagonal double-render,
            // no high-render-distance invisibility annulus.
            // NOTE (2026-09-04, far-player-render-hardening-plan.md F1/F3): ClientLevel
            // .hasChunk is unconditionally true on this MC too, so the chunkLoaded conjunct
            // below is inert — the live handoff is `real == null ||
            // !real.shouldRenderAtSqrDistance(...)`, and RemotePlayer culls at ~640 blocks,
            // so every TRACKED real player is vanilla's to draw. Kept for line parity.
            var real = level.getPlayerByUUID(tracked.uuid());
            if (real != null
                    && level.hasChunk(Mth.floor(position.x) >> 4,
                            Mth.floor(position.z) >> 4)
                    && real.shouldRenderAtSqrDistance(
                            cameraPosition.distanceToSqr(real.position()))) {
                continue;
            }
            // Far-plane extension (#364): every proxy this pass would draw, before the frustum
            // test (a proxy past the far plane is outside the frustum by construction).
            FarPlaneExtension.report(cameraDistance);

            Proxy proxy = proxies.compute(tracked.uuid(), (uuid, current) ->
                    current == null || current.level() != level
                            ? new Proxy(level, uuid, tracked.name(), nextEntityId(level))
                            : current);
            boolean allowWalk = config.animationDistanceBlocks() > 0
                    && distance <= config.animationDistanceBlocks();
            // Rider-while-seated attribution (issue-#160 review MINOR-1): from frame 2
            // of a ride the proxy IS a passenger, and apply's snapTo/setPose reach
            // makeBoundingBox — which Create-class mixins wrap with vehicle-state
            // reads (getSeatPos on a bare client-created contraption is the literal
            // issue-#160 NPE). Seated, that throw must latch the VEHICLE's type and
            // re-apply unmounted — not fall through to the whole-pass latch and kill
            // the feature for the session.
            if (proxy.isPassenger()) {
                try {
                    proxy.apply(tracked, sample, position, cameraDistance,
                            maxRender > 0 ? maxRender : 16384, allowWalk, animationTick,
                            itemCache, equipmentAssets);
                } catch (Throwable t) {
                    latchSeatedFailure(tracked, proxy, t);
                    // Unmounted, the vehicle-state mixin path is inert — one retry.
                    // Guarded: if even the link-break threw (latchSeatedFailure dropped
                    // the proxy), a still-seated retry would re-throw into the
                    // whole-pass latch — skip this rider this frame instead.
                    if (!proxy.isPassenger()) {
                        proxy.apply(tracked, sample, position, cameraDistance,
                                maxRender > 0 ? maxRender : 16384, allowWalk,
                                animationTick, itemCache, equipmentAssets);
                    }
                }
            } else {
                proxy.apply(tracked, sample, position, cameraDistance,
                        maxRender > 0 ? maxRender : 16384, allowWalk, animationTick,
                        itemCache, equipmentAssets);
            }
            active.add(tracked.uuid());

            // R-10 v1.3 mounts: the rider renders at its OWN wire position (the
            // server-side seated position already encodes the seat offset); the ride
            // link exists ONLY to make isPassenger() true at render-state extraction
            // (the one vanilla path to seated legs). Edge-triggered — no per-frame eject/re-seat.
            var wireVehicle = tracked.latest().vehicle();
            if (wireVehicle != null) {
                // Per-type render containment (E3 review m6, symmetric with rung 2):
                // a modded mount whose link/extract/submit THROWS latches ITS type and
                // this rider falls through to unmounted — never the global crash latch
                // (which would take the whole feature down for one bad mount type).
                try {
                    int mountResult = renderMount(wireVehicle, tracked, proxy, level, now, animationTick,
                            dispatcher, partialTick, cameraPosition, poseStack, collector, cameraState,
                            frustum, fullBright);
                    if (mountResult > 0) mounts++; else if (mountResult < 0) culled++;
                } catch (Throwable e) {
                    // Throwable, not Exception (MINOR-3): a LinkageError from a modded
                    // entity class init must latch the TYPE, not the whole feature.
                    mountLadder.latchRenderFailure(wireVehicle.typeIdentity(), e);
                    restorePose(poseStack, passMark);
                    vehicles.remove(wireVehicle.uuid());
                    stopRidingContained(proxy); // MINOR-2: a throwing removePassenger
                    // here escaped this catch to the whole-pass latch — same frame,
                    // whole feature off where the type was already latched.
                }
            } else if (proxy.isPassenger()) {
                // Dismount edge (MINOR-2): the wire says unmounted, the local link may
                // sit on a broken modded vehicle. A throwing dismount drops the proxy
                // wholesale (fresh unmounted proxy next frame) instead of feature-off.
                if (!stopRidingContained(proxy)) {
                    proxies.remove(tracked.uuid());
                    active.remove(tracked.uuid());
                    continue;
                }
            }

            // Rider extraction while seated runs extraction mixins against the vehicle
            // (MINOR-1's second half): attribute a seated throw to the vehicle type and
            // skip this rider this frame — it renders unmounted next frame.
            // The light is read only on the surviving path (submitted body, or a tag that passed
            // its own gates) — a culled proxy costs no light-engine lookup.
            if (proxy.isPassenger()) {
                try {
                    final int light = submitProxy(dispatcher, proxy, position, cameraDistance, partialTick,
                            cameraPosition, poseStack, collector, cameraState, frustum, fullBright);
                    if (light != CULLED) drawn++; else culled++;
                    queueProxyTag(pendingTags, frustum, nameTags, tracked, proxy, localPlayer, position,
                            () -> light != CULLED ? light : packedLightFor(dispatcher, proxy, partialTick, fullBright));
                } catch (Throwable t) {
                    restorePose(poseStack, passMark);
                    latchSeatedFailure(tracked, proxy, t);
                }
            } else {
                final int light = submitProxy(dispatcher, proxy, position, cameraDistance, partialTick,
                        cameraPosition, poseStack, collector, cameraState, frustum, fullBright);
                if (light != CULLED) drawn++; else culled++;
                queueProxyTag(pendingTags, frustum, nameTags, tracked, proxy, localPlayer, position,
                        () -> light != CULLED ? light : packedLightFor(dispatcher, proxy, partialTick, fullBright));
            }
        }
        // Prune with the ride link BROKEN (E3 review m2): a proxy dropped while
        // riding otherwise stays in the mount's passenger list — no ghost render
        // (no 26.2 renderer reads passengers), but each anchored-mount flicker
        // cycle would strand another RemotePlayer reachable from the live mount.
        var proxyIt = proxies.entrySet().iterator();
        while (proxyIt.hasNext()) {
            var entry = proxyIt.next();
            if (!active.contains(entry.getKey())) {
                if (entry.getValue().isPassenger()) stopRidingContained(entry.getValue());
                proxyIt.remove(); // dropped either way — a stuck link dies with it
            }
        }
        // Vehicle lifecycle (R-10): evict instances no rider referenced this frame
        // (level-change/type-change recreation happens in mountFor).
        vehicles.keySet().removeIf(uuid -> !activeVehicles.contains(uuid));
        activeVehicles.clear();
        submittedVehicles.clear();
        // WI-6 gap fill (live rig 2026-09-04): between vanilla's own name-tag cap and the
        // entity-tracking radius the REAL player entity is vanilla's to draw (the handoff
        // above), yet vanilla draws no tag that far out — so the tag vanished in a band just
        // inside the loaded chunks. Tag those players here under vanilla's own visibility
        // ladder minus its distance clause; proxies never appear in level.players(), and a
        // tracked far player whose proxy drew this frame is skipped via the active set.
        // 26.2 line: vanilla's cap is the NAME_TAG_DISTANCE attribute (default 64) read per
        // entity in LivingEntityRenderer.extractNameTags — honoured both ways here, so a
        // server-raised range defers to vanilla's own tag and a shortened one hides sooner.
        // Accepted residuals (review F8): a nameplate-range-extending mod, and one frame at
        // exactly the cap (LSS lerps, vanilla compares the unlerped position). The
        // camera/vehicle/hide-GUI clauses run BEFORE the team ladder here, where vanilla's
        // team switch returns first — stricter only (F5).
        if (nameTags) {
            // LINE FLAVOR (26.3): the section gate takes vanilla's fade-in time (LevelExtractor
            // passes Util.toMillis(options.chunkSectionFadeInTime()) to isEntityVisible).
            long sectionFadeMillis = Util.toMillis(minecraft.options.chunkSectionFadeInTime().get());
            for (var realPlayer : level.players()) {
                if (realPlayer == localPlayer || realPlayer == minecraft.getCameraEntity()) continue;
                if (active.contains(realPlayer.getUUID())) continue;
                if (realPlayer.isDiscrete() || realPlayer.isVehicle()) continue; // LSS sneak policy; vanilla's mount rule
                Vec3 realPosition = new Vec3(Mth.lerp(partialTick, realPlayer.xOld, realPlayer.getX()),
                        Mth.lerp(partialTick, realPlayer.yOld, realPlayer.getY()),
                        Mth.lerp(partialTick, realPlayer.zOld, realPlayer.getZ()));
                BlockPos realBlock = realPlayer.blockPosition();
                // Vanilla draws no body there (F4) — this line's extraction gate, verbatim.
                if (!level.isOutsideBuildHeight(realBlock.getY())
                        && !minecraft.levelRenderer.isSectionCompiledAndVisible(realBlock, sectionFadeMillis)) continue;
                double cameraDistanceSq = cameraPosition.distanceToSqr(realPosition);
                double range = realPlayer.getAttributeValue(Attributes.NAME_TAG_DISTANCE); // vanilla's own tag range (camera-based, as its cap is)
                if (cameraDistanceSq < range * range) continue;
                double realDistance = realPosition.distanceTo(localPlayer.position());
                if (realDistance < minRender || (maxRender > 0 && realDistance > maxRender)) continue;
                if (!vanillaNameVisibleIgnoringDistance(realPlayer, localPlayer)) continue;
                queueNameTag(pendingTags, frustum, realPlayer, realPlayer.getDisplayName(), realPosition,
                        () -> packedLightFor(dispatcher, realPlayer, partialTick, fullBright));
            }
        }
        // WI-6: the tags, submitted AFTER every model, all first draws then all second draws
        // (one render-type switch per frame per lane, not one per tag; on 26.3 the second,
        // glyph-only draws render in the earlier solid phase — see submitFarNameTag).
        int tagsDrawn = 0;
        for (var tag : pendingTags) {
            submitFarNameTag(collector, cameraState, tag, cameraPosition, poseStack,
                    Font.DisplayMode.NORMAL, true);
            tagsDrawn++;
        }
        for (var tag : pendingTags) {
            submitFarNameTag(collector, cameraState, tag, cameraPosition, poseStack,
                    Font.DisplayMode.POLYGON_OFFSET, false);
        }
        this.lastDrawn = drawn;
        this.lastCulled = culled;
        this.lastMounts = mounts;
        this.lastTags = tagsDrawn;
    }

    /** Sentinel from {@link #submitProxy}: the body was frustum-culled and nothing was extracted. */
    private static final int CULLED = -1;

    /** The proxy's submit: WI-3 FIRST — an off-screen proxy is never extracted (the mount path
     *  tests before its extract too); then extraction, the floored light (WI-1/WI-2) written INTO
     *  the state ({@code LivingEntityRenderer.submit} reads {@code state.lightCoords} for the body
     *  and every layer, so set-after-extract takes effect), vanilla's own tag path suppressed, and
     *  the submit through the lifting collector. Returns the light used, or {@link #CULLED}. */
    private int submitProxy(EntityRenderDispatcher dispatcher, Proxy proxy, Vec3 position, double cameraDistance,
                            float partialTick, Vec3 cameraPosition, PoseStack poseStack,
                            SubmitNodeCollector collector, CameraRenderState cameraState, Frustum frustum,
                            boolean fullBright) {
        if (!isInFrustum(frustum, proxy)) return CULLED;
        var renderState = dispatcher.extractEntity(proxy, partialTick);
        int light = packedLightFor(dispatcher, proxy, partialTick, fullBright);
        renderState.lightCoords = light;
        // Port review fold: with an entity-tracking radius under 64 blocks (view-distance <= 4)
        // a proxy can sit INSIDE vanilla's tag range, where extractNameTags fills nameTag
        // (Player.shouldShowName() is a constant true) and the avatar's score plate — both
        // would draw on top of LSS's own tag. LSS owns the proxy's tag; clear both.
        renderState.nameTag = null;
        if (renderState instanceof AvatarRenderState avatar) avatar.scoreText = null;
        dispatcher.submit(
                renderState,
                cameraState,
                position.x - cameraPosition.x,
                position.y - cameraPosition.y,
                position.z - cameraPosition.z,
                poseStack,
                new LiftedSubmitCollector(collector, skinModel(dispatcher, proxy), skinRenderType(dispatcher, proxy),
                        armorLiftBlocks(cameraDistance), cameraDistance, proxy.liftTiers, proxy.culledShells,
                        position.x - cameraPosition.x, position.y - cameraPosition.y, position.z - cameraPosition.z,
                        proxy.bodyAxis()));
        return light;
    }

    /** Contained dismount: modded removePassenger overrides can throw on the same
     *  half-initialized state that motivated the type latch (issue-#160 review
     *  MINOR-2). Returns false when the link could not be cleanly broken — the caller
     *  drops the proxy so a broken link never persists. */
    private static boolean stopRidingContained(Proxy proxy) {
        try {
            proxy.stopRiding();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Attributes a rider-while-seated throw (apply/extract reaching vehicle-state
     *  mixins — the literal issue-#160 stack) to the VEHICLE's type: latch it, drop
     *  the mount instance, break the link (contained), so the rider continues
     *  unmounted and the feature keeps working for every other type (MINOR-1). */
    private void latchSeatedFailure(FarPlayerClientTracker.TrackedFarPlayer tracked,
                                    Proxy proxy, Throwable t) {
        var wireVehicle = tracked.latest().vehicle();
        // The fallback key must use the same minecraft:x identity format as every
        // other latch site, or the entry can never suppress a future creation of
        // the type (round-3 review NIT — EntityType#toString is a different shape).
        String type = wireVehicle != null ? wireVehicle.typeIdentity()
                : proxy.getVehicle() == null ? "null"
                        : BuiltInRegistries.ENTITY_TYPE.getKey(
                                proxy.getVehicle().getType()).toString();
        mountLadder.latchRenderFailure(type, t);
        if (wireVehicle != null) vehicles.remove(wireVehicle.uuid());
        if (!stopRidingContained(proxy)) {
            proxies.remove(tracked.uuid());
        }
    }

    /** The per-rider mount pass: resolve/create/link/submit. Returns 1 = submitted, -1 = the
     *  mount was frustum-culled (its link/bookkeeping still ran), 0 = ladder-degraded or
     *  not this rider's turn. Throws propagate to the per-type containment at the call
     *  site. */
    private int renderMount(dev.vox.lss.common.farplayers.FarPlayerWire.Vehicle wireVehicle,
                             FarPlayerClientTracker.TrackedFarPlayer tracked, Proxy proxy,
                             ClientLevel level, long now, int animationTick,
                             EntityRenderDispatcher dispatcher,
                             float partialTick, Vec3 cameraPosition,
                             PoseStack poseStack, SubmitNodeCollector collector,
                             CameraRenderState cameraState, Frustum frustum, boolean fullBright) {
        var mount = mountFor(wireVehicle, tracked, level, now);
        if (mount == null) {
            if (proxy.isPassenger()) {
                proxy.stopRiding(); // ladder-degraded: render unmounted
            }
            return 0;
        }
        activeVehicles.add(wireVehicle.uuid());
        if (proxy.getVehicle() != mount.entity) {
            proxy.stopRiding();
            // 26.2's 3-arg overload: the 1-arg form delegates to (entity, false,
            // true) — bytecode-checked (the third arg emits a GameEvent, a client
            // no-op) — so this passes force=TRUE (render-only instances can fail
            // vanilla's canRide/distance checks) and keeps the third at its vanilla
            // default. A false return is rung 3 of the ladder — mounted-position
            // standing pose, never a floating sit.
            proxy.startRiding(mount.entity, true, true);
        }
        if (!submittedVehicles.add(wireVehicle.uuid())) {
            seatInBoat(proxy, mount.entity); // a second rider: the first one's pass turned the boat
            return 0;
        }
        var vSample = mount.motion.sample(now);
        applyMountState(mount, vSample, animationTick);
        seatInBoat(proxy, mount.entity);
        // WI-3: frustum-test the MOUNT itself right before its submit (after applyMountState);
        // the ride link / activeVehicles / submittedVehicles bookkeeping above ran regardless,
        // so a culled mount is never re-created or re-seated next frame.
        if (!isInFrustum(frustum, mount.entity)) return -1;
        var vState = dispatcher.extractEntity(mount.entity, partialTick);
        vState.lightCoords = packedLightFor(dispatcher, mount.entity, partialTick, fullBright); // WI-1: mounts too
        double mx = vSample.x() - cameraPosition.x, my = vSample.y() - cameraPosition.y, mz = vSample.z() - cameraPosition.z;
        double mountDistance = Math.sqrt(mx * mx + my * my + mz * mz);
        // The mount's own layers are not separated from each other (a uniform lift cannot, and
        // their shells are thicker). The whole mount is lifted with its rider's armor, so that
        // a boat's side still hides the legs in it (LiftedSubmitCollector's comment).
        float mountPull = mountLiftBlocks(armorLiftBlocks(mountDistance), wireVehicle.typeIdentity(), mount.entity, proxy);
        dispatcher.submit(vState, cameraState, mx, my, mz, poseStack,
                mountPull > 0.0f ? LiftedSubmitCollector.uniform(collector, mountPull, mountDistance) : collector);
        return 1;
    }

    /** Resolves/creates/updates the render-only mount instance for one rider's wire
     *  vehicle block. Null = ladder-degraded (render the rider unmounted). */
    private MountInstance mountFor(dev.vox.lss.common.farplayers.FarPlayerWire.Vehicle wire,
                                   FarPlayerClientTracker.TrackedFarPlayer rider,
                                   ClientLevel level, long now) {
        MountInstance mount = vehicles.get(wire.uuid());
        if (mount != null
                && (mount.entity.level() != level || !mount.typeIdentity.equals(wire.typeIdentity()))) {
            mount = null; // level change pins the old ClientLevel; same-UUID new type recreates
        }
        if (mount == null) {
            var entity = mountLadder.createMount(wire.typeIdentity(), level);
            if (entity == null) return null;
            entity.setId(nextEntityId(level));
            entity.noPhysics = true;
            entity.setNoGravity(true);
            entity.setInvisible(false);
            var seedEntry = rider.latest();
            mount = new MountInstance(entity, wire.typeIdentity(),
                    new dev.vox.lss.common.farplayers.FarPlayerMotion(
                            FarPlayerWire.dequantizePos(wire.quantX()),
                            FarPlayerWire.dequantizePos(wire.quantY()),
                            FarPlayerWire.dequantizePos(wire.quantZ()),
                            FarPlayerWire.byteToAngle(wire.yaw()),
                            FarPlayerWire.byteToAngle(wire.pitch()),
                            // The RIDER's velocity from creation (E3 review m3): a
                            // zero-velocity seed held the mount still for one full
                            // window while the rider dead-reckoned ahead — exactly
                            // the shear the rider-velocity design exists to prevent.
                            FarPlayerWire.shortToVelocity(seedEntry.velX()),
                            FarPlayerWire.shortToVelocity(seedEntry.velY()),
                            FarPlayerWire.shortToVelocity(seedEntry.velZ()),
                            rider.cadenceTicks(), now));
            mount.appliedStamp = rider.receivedAtMillis();
            vehicles.put(wire.uuid(), mount);
        } else if (rider.receivedAtMillis() > mount.appliedStamp) {
            // STRICTLY newer (E3 review m4): with two riders whose stamps diverge
            // (delta suppression), != alternated newer/older every frame, rewinding
            // the lerp origin — > makes the mount follow the freshest frame only.
            // A new updates frame for this rider: feed the mount's wire position with
            // the RIDER's velocity hint (R-10 v1.3 — they share a velocity by
            // definition; separate hints shear visibly at horse/boat speeds).
            var e = rider.latest();
            mount.motion.applyRaw(
                    FarPlayerWire.dequantizePos(wire.quantX()),
                    FarPlayerWire.dequantizePos(wire.quantY()),
                    FarPlayerWire.dequantizePos(wire.quantZ()),
                    FarPlayerWire.byteToAngle(wire.yaw()),
                    FarPlayerWire.byteToAngle(wire.yaw()),
                    FarPlayerWire.byteToAngle(wire.pitch()),
                    FarPlayerWire.shortToVelocity(e.velX()),
                    FarPlayerWire.shortToVelocity(e.velY()),
                    FarPlayerWire.shortToVelocity(e.velZ()),
                    rider.cadenceTicks(), rider.receivedAtMillis());
            mount.appliedStamp = rider.receivedAtMillis();
        }
        return mount;
    }

    private static void applyMountState(MountInstance mount,
                                        dev.vox.lss.common.farplayers.FarPlayerMotion.Sample s,
                                        int animationTick) {
        var entity = mount.entity;
        Vec3 position = new Vec3(s.x(), s.y(), s.z());
        boolean advanceTick = entity.tickCount != animationTick;
        entity.tickCount = animationTick;
        entity.setOldPosAndRot(position, s.yaw(), s.pitch());
        entity.xo = position.x;
        entity.yo = position.y;
        entity.zo = position.z;
        entity.xOld = position.x;
        entity.yOld = position.y;
        entity.zOld = position.z;
        entity.snapTo(position, s.yaw(), s.pitch());
        entity.setYRot(s.yaw());
        entity.yRotO = s.yaw();
        entity.setXRot(s.pitch());
        entity.xRotO = s.pitch();
        if (entity instanceof net.minecraft.world.entity.LivingEntity living) {
            // E3 review MAJOR: body
            // rot is only ever written by tick logic render-only entities never run,
            // and 26.2's solveBodyRot reads yBodyRot for BOTH the living mount AND
            // (via the passenger branch) its rider — unset, a horse renders locked
            // facing south with the rider's torso wrenched along. Vehicles have no
            // separate head, mirroring the vehicle-seed doc.
            living.setYBodyRot(s.yaw());
            living.yBodyRotO = s.yaw();
            living.setYHeadRot(s.yaw());
            living.yHeadRotO = s.yaw();
            // n9: drive leg animation from positional deltas (the Proxy's own
            // pattern) — otherwise a galloping horse's legs are frozen.
            if (mount.lastWalkPosition != null && advanceTick) {
                float movement = (float) Mth.length(position.x - mount.lastWalkPosition.x,
                        0, position.z - mount.lastWalkPosition.z);
                living.walkAnimation.update(Math.min(movement * 4.0f, 1.0f),
                        WALK_ANIMATION_SCALE, 1.0f);
            }
            if (advanceTick || mount.lastWalkPosition == null) {
                mount.lastWalkPosition = position;
            }
        }
    }

    /**
     * The proxy's packed light (far-player-render-hardening-plan.md WI-1/WI-2, user decision
     * 2026-09-04: BRIGHTER than possibly correct beats dark). Sky is FLOORED to 15; the real
     * block light is kept (a torch-lit far player at night still reads lit); {@code fullBright}
     * (client {@code farPlayersFullBright}) short-circuits to vanilla's FULL_BRIGHT.
     *
     * <p>Why a floor: a proxy stands in for LOD terrain, which Voxy lights as sky-lit, but
     * vanilla's lookup hands back whatever light data the client HOLDS at the proxy's eye
     * ({@code EntityRenderer.extractRenderState} sets {@code lightCoords = getPackedLightCoords}
     * on this line — the same engine read as 1.21.1's dispatcher call). Where the client holds
     * a chunk with no real entity in it (C2ME's no-tick ring beyond the server's
     * entity-tracking radius) the stored sky light is often ZERO — an unbaked send decodes as
     * an all-zero layer — and the proxy went BLACK in daylight while the terrain there is
     * never drawn (outside Sodium's circle, Voxy paints LOD over it); past the drop radius
     * the engine has no data and answers 15, so the same player lit up again farther away.
     * The floor makes the proxy immune to that data whatever its cause. The vanilla value
     * still comes from {@code getPackedLightCoords}, so third-party return hooks on it
     * (Sable's sub-level lighting) apply before the floor.
     */
    private static int packedLightFor(EntityRenderDispatcher dispatcher, Entity entity,
                                      float partialTick, boolean fullBright) {
        if (fullBright) return LightCoordsUtil.FULL_BRIGHT;
        int vanilla = dispatcher.getPackedLightCoords(entity, partialTick);
        return LightCoordsUtil.pack(LightCoordsUtil.block(vanilla), 15);
    }

    /** WI-3: vanilla's frustum predicate MINUS its distance term ({@code EntityRenderer
     *  .shouldRender}'s box + NaN fallback; {@code noCulling}/{@code getBoundingBoxForCulling}
     *  are protected renderer members on this line, so the entity box stands in). Deliberately
     *  not {@code dispatcher.shouldRender}: that carries vanilla's distance cull (a far horse
     *  would vanish) and Sable injects into {@code EntityRenderer.shouldRender}. Null frustum =
     *  draw. Culls the SUBMIT only — every caller keeps its tracking/apply/mount bookkeeping
     *  running regardless. */
    private static boolean isInFrustum(Frustum frustum, Entity entity) {
        if (frustum == null) return true;
        AABB box = entity.getBoundingBox().inflate(0.5);
        if (box.hasNaN() || box.getSize() == 0.0) {
            box = new AABB(entity.getX() - 2.0, entity.getY() - 2.0, entity.getZ() - 2.0,
                    entity.getX() + 2.0, entity.getY() + 2.0, entity.getZ() + 2.0);
        }
        return frustum.isVisible(box);
    }

    /** {@code -Dlss.farPlayerLift}: {@code on} lifts far armor always, {@code off} never; anything
     *  else (the default) lifts where the depth buffer needs it ({@link #liftNeeded}). */
    private static final String LIFT_SWITCH = System.getProperty("lss.farPlayerLift", "auto");
    /** Decided at the first far player drawn, on the render thread: the device does not change. */
    private static Boolean liftNeeded;

    /**
     * Whether far armor has to be lifted at all (LINE FLAVOR, 26.2 and later). The lift is
     * there because a 24-bit depth buffer behind the game's near plane cannot tell a 1/16-block
     * shell from the skin under it past about 160 blocks. This line's game does not draw with
     * one: its depth buffer is 32-bit float and REVERSED (the far plane at 0), which keeps a
     * relative precision of about one part in ten million at every distance, a ten-thousandth
     * of a block at 450 blocks, wherever the device maps depth to 0..1 (every Vulkan device;
     * OpenGL with ARB_clip_control). There nothing fights, and what is not lifted is drawn
     * where it is: no shell in front of a face, no wings over a chest, no armor through a
     * mount (decisions review of 2026-12-13, checked in pictures with the lift off). The
     * game's own armor render type pulls a little too, and that is taken back as well
     * ({@code LiftedSubmitCollector.unlayered}).
     * Where depth runs -1..1 (OpenGL without clip control, which is macOS) reversing gains
     * nothing, and the lift stays.
     */
    static boolean liftNeeded() {
        Boolean needed = liftNeeded;
        if (needed == null) {
            if ("on".equalsIgnoreCase(LIFT_SWITCH)) needed = true;
            else if ("off".equalsIgnoreCase(LIFT_SWITCH)) needed = false;
            else {
                try {
                    needed = !com.mojang.blaze3d.systems.RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
                } catch (Throwable unknown) {
                    needed = true; // not known: as every release before
                }
            }
            liftNeeded = needed;
            LSSLogger.info("Far players: armor lift " + (needed ? "on" : "off")
                    + " (-Dlss.farPlayerLift=" + LIFT_SWITCH + ")");
        }
        return needed;
    }

    /** Fold (e): the lift for {@link LiftedSubmitCollector} — about five 24-bit depth steps at
     *  distance {@code distance}, floored where steps are tiny and capped where the far plane
     *  is near. Nothing where the depth buffer needs no help ({@link #liftNeeded}). */
    private static float armorLiftBlocks(double distance) {
        return liftNeeded() ? (float) Math.clamp(distance * distance * 6e-6, 0.02, 4.0) : 0.0f;
    }

    /** The render type a lifted armor model is drawn with: the face-culling twin of the one the
     *  armor layer asked for, where there is one (plain armor; trims and anything else keep
     *  theirs). Unlifted, the request stands: nothing has moved, and vanilla's way is right. */
    static RenderType farSideCulled(Map<RenderType, RenderType> culledShells, RenderType requested, boolean lifted) {
        return lifted ? culledShells.getOrDefault(requested, requested) : requested;
    }

    /** How far a rider's mount is lifted ({@link FarPlayerDepthOrder#mountLiftBlocks}): only
     *  under riders in full armor, every one of them; as far as leggings when they sit on it
     *  (every living mount), as far as outer armor when they sit in it. The tier factors are
     *  the lift's own: leggings tier 0, outer armor tier 1. */
    private static float mountLiftBlocks(float lift, String mountType, Entity mount, Proxy rider) {
        // The game's own mounts only: one from a mod may be drawn by a renderer that expects
        // the game's own collector or buffers, and it drew unlifted in every release before.
        if (!mountType.startsWith("minecraft:")) return 0.0f;
        boolean everyRiderInFullArmor = rider.inFullArmor();
        for (Entity passenger : mount.getPassengers()) {
            everyRiderInFullArmor &= passenger instanceof Proxy other && other.inFullArmor();
        }
        return FarPlayerDepthOrder.mountLiftBlocks(lift, lift * (1.0f + 0.8f * 1),
                !(mount instanceof net.minecraft.world.entity.LivingEntity), everyRiderInFullArmor);
    }

    /** In a boat the game turns the rider's body to the boat and lets the head alone follow the
     *  look ({@code AbstractBoat.clampRotation}). A proxy is given its look for both, which is
     *  right everywhere else; in a boat it sat twisted in its seat whenever its player looked
     *  aside (2026-12-13, the far-player visual pass). Runs after the mount has its direction,
     *  every frame: {@code Proxy.apply} writes the look again before it. */
    private static void seatInBoat(Proxy proxy, Entity vehicle) {
        if (!(vehicle instanceof AbstractBoat) || proxy.getVehicle() != vehicle) return;
        float body = vehicle.getYRot();
        float head = FarPlayerDepthOrder.boatHeadYaw(body, proxy.getYHeadRot());
        proxy.setYBodyRot(body);
        proxy.yBodyRotO = body;
        proxy.setYHeadRot(head);
        proxy.yHeadRotO = head;
    }

    /** Fold (e): the proxy's OWN model — the one submission the lift must not touch. */
    private static Model<?> skinModel(EntityRenderDispatcher dispatcher, Proxy proxy) {
        return dispatcher.getRenderer(proxy) instanceof LivingEntityRenderer<?, ?, ?> living
                ? living.getModel() : null;
    }

    /** Fold (e): the proxy's OWN skin render type — the belt beside {@link #skinModel}.
     *  PlayerModel is built on {@code RenderTypes::entityTranslucent}; ask the live model so a
     *  replaced renderer still answers, and fall back to vanilla's function. */
    private static RenderType skinRenderType(EntityRenderDispatcher dispatcher, Proxy proxy) {
        Identifier skin = proxy.getSkin().body().texturePath();
        Model<?> model = skinModel(dispatcher, proxy);
        return model != null ? model.renderType(skin) : RenderTypes.entityTranslucent(skin);
    }

    /** Review fold (D1), re-scoped for this line (port review): a throw inside
     *  {@code dispatcher.submit} or the tag submit leaves pushes on the pose stack Fabric hands
     *  this pass. On 26.2 {@code COLLECT_SUBMITS} fires at {@code LevelRenderer.submitFeatures}
     *  RETURN — AFTER vanilla's own {@code checkPoseStack} on that (local) stack, which is never
     *  checked again — so a leaked push cannot crash here the way it does on 1.21.1/26.1. What the
     *  sentinel buys on this line is intra-pass consistency: every proxy, mount and tag submitted
     *  after a contained throw still sees the right stack depth, and so does every later
     *  {@code COLLECT_SUBMITS} listener in the same event dispatch. The pass runs above a sentinel
     *  pose it always unwinds to, and the per-proxy / per-mount containments restore to it. */
    private static PoseStack.Pose markPose(PoseStack poseStack) {
        poseStack.pushPose();
        return poseStack.last();
    }

    /** Pops back to {@code mark} (which is left in place); bounded by the stack root. The
     *  stack pools its Pose objects, so the mark's identity is stable across pops. */
    private static void restorePose(PoseStack poseStack, PoseStack.Pose mark) {
        if (mark == null) return;
        while (!poseStack.isEmpty() && poseStack.last() != mark) poseStack.popPose();
    }

    /** {@link #restorePose} and then pops the mark itself. */
    private static void unwindPose(PoseStack poseStack, PoseStack.Pose mark) {
        restorePose(poseStack, mark);
        if (poseStack.last() == mark && !poseStack.isEmpty()) poseStack.popPose();
    }

    /**
     * Fold (e)/(e2) on the render-state pipeline (live rig 2026-09-04, SoakPlayer in armor):
     * vanilla's armor is a 1/16-block shell around the body (leggings 1/32); a 24-bit depth
     * buffer behind vanilla's 0.05 near plane resolves ≈ d²·1.2e-6 blocks per step, so past
     * ~160-230 blocks armor and body land inside ONE step and z-fight — vanilla never draws
     * players that far, proxies always are. On this line the geometry is generated in the
     * submit-storage drain from the pose each submission CAPTURED, not from a buffer source we
     * hand in, so the 1.21.1 twins' per-vertex consumer has no seat here. Instead this collector
     * wraps every submission the proxy's renderer and layers make and, for every NON-skin
     * submission, re-submits it with the captured pose PRE-MULTIPLIED by a uniform scale about
     * the pose origin — the camera, since the pass's pose is camera-relative. The projection is
     * radial about the camera, so the screen position is unchanged and every vertex at camera
     * distance {@code r} is pulled toward the camera by {@code lift · r / L} (≈ {@code lift}:
     * the model spans a couple of blocks at {@code L} hundreds of blocks out) — the same
     * screen-exact pull along each vertex's view ray, at pose granularity. Normals are
     * untouched (a uniform scale does not turn them). The skin's own submission (the
     * renderer's model, and its render type as the belt) passes through untouched — body and
     * overlay cubes share it — so the 1/64-block overlay layers are gated by
     * {@link #OVERLAY_MAX_DISTANCE_BLOCKS} instead. A mount's own layers are not
     * separated: a uniform lift cannot, and their shells are thicker (the mount as a whole
     * is lifted with its rider's leggings, below).
     *
     * <p>TIERED (fold (e2)): the pieces that overlap each other (leggings under a chestplate,
     * boots over leggings, a shield against the chest) are ~1/32 block apart and would still
     * fight under one uniform lift; tier 0 = the inner armor model, 1 = outer armor + its
     * glint (trims and their glint inherit their armor model's tier — modelTiers), 2 = held
     * items / elytra / anything else, ~4 depth steps apart
     * ({@code lift × (1 + 0.8·tier)}). The tiers come from the proxy's own equipment
     * ({@code Proxy.refreshLiftTiers}), keyed by the exact render-type identities the armor
     * layer requests. Submissions without a render type (items) take tier 2. DELIBERATELY NOT
     * lifted: shadows, flames, leashes, name tags and text (they are not depth-fighting shells,
     * and the tag/text lanes are LSS's own or vanilla's — pulling them would move them off their
     * anchors), plus the block/particle/gizmo submits a player renderer never makes. {@code
     * order(n)} sub-collectors (the armor layer submits through them) are wrapped the same way;
     * a nested {@code order(n)} on a wrapper that was itself built from a sub-collector is a
     * no-op ({@code root == null} — vanilla's ordered collection has no further ordering).
     * Accepted-open (port review): the per-proxy per-frame {@code refreshLiftTiers} rebuild and
     * the wrapper allocation per {@code order(n)} call — memoize only if profiling shows them.
     *
     * <p>THE FAR SIDE OF A LIFTED SHELL IS NOT DRAWN (2026-12-13, seen in the trailer: a far
     * player in a helmet had no face). Vanilla draws armor without face culling, so every armor
     * box is drawn inside out as well: its far wall, seen from within. Up close that wall is
     * behind the body and the depth test hides it. The lift moves the whole box toward the
     * camera, the far wall with it, and the pull grows with the square of the distance: a
     * helmet (tier 1) is pulled more than half a block from about 220 blocks out, which is more
     * than a head is deep, so the helmet's far wall then stands in FRONT of the face and
     * shows through every opening of the near wall (at about 150 blocks the same holds for
     * the thinner body and limbs, where chainmail has holes). So a lifted armor model is
     * drawn with the face-culling twin of its render type ({@link #farSideCulled}, the map
     * is built beside the tiers): the walls that face the camera are all that is ever seen of
     * a shell around a body.
     *
     * <p>WHAT IS NOT A SHELL GOES BEHIND THE BODY WHEN IT IS BEHIND IT (2026-12-13, the
     * far-player visual pass; the arithmetic and its reasons are {@link FarPlayerDepthOrder}).
     * Wings and held things are objects of their own, and lifted like shells they were drawn
     * in front of the body from every side. An object is lifted only when it is on the
     * camera's side of the body. Behind the body it is drawn one step FURTHER, which hides
     * exactly the part the body covers.
     * <ul>
     *   <li>Wings ({@link ElytraModel}) are on the back. The pose they are submitted with is
     *       the body's, so its third column is the direction the back faces, the tilt of a
     *       glide included.</li>
     *   <li>A held thing is behind when it is further from the camera than the body's axis
     *       ({@code Proxy.bodyAxis}: straight up through the position, or along a glide). An
     *       item's own space is the block it would fill, so its middle is at a half in each
     *       direction; a shield's or a trident's own space starts at its grip. A swimmer has
     *       no axis here (the game shifts a swimming body off the line through its position),
     *       so what a swimmer holds is lifted as before.</li>
     *   <li>What is worn on the head is a shell around it and is always lifted: an item in
     *       the head's display context, a skull ({@link SkullModelBase}; its own space starts
     *       at a corner, so its place cannot be read from its pose).</li>
     * </ul>
     *
     * <p>A MOUNT IS LIFTED WITH ITS RIDERS' ARMOR, UNDER RIDERS IN FULL ARMOR (same pass). The
     * rider's armor is lifted and the mount was not, so from about 200 blocks a boat's side no
     * longer hid the boots in it, and further out the legs; a horse no longer hid the leg
     * behind it. The mount, all of it alike, is lifted too: a mount the riders sit on as far
     * as leggings, a vehicle they sit in as far as boots and chestplate
     * ({@link FarPlayerDepthOrder#mountLiftBlocks} says why). Only under riders who wear all
     * four pieces: skin is never lifted, so a lifted mount covers whatever bare skin is
     * within its lift in front of it (a horse's neck a bare back, a boat's far wall a bare
     * chest seen from a little above). Under anyone else the mount stays where it is and
     * their armor shows through it as before. What is left under full armor: on a horse, a
     * boot or a chestplate hem on the far side shows through it from about 300 blocks; in a
     * boat, leggings are covered by the floor behind them from about 300 blocks when seen
     * from above.
     */
    private static final class LiftedSubmitCollector implements SubmitNodeCollector {
        private final SubmitNodeCollector root;
        private final OrderedSubmitNodeCollector delegate;
        private final Model<?> skinModel;
        private final RenderType skinType;
        private final float lift;
        private final double cameraDistance;
        private final Map<RenderType, Integer> tiers;
        /** Armor render type -> its face-culling twin (see the class comment). */
        private final Map<RenderType, RenderType> culledShells;
        /** The body's axis, camera-relative: a point of it and its direction ({@code null}:
         *  none is known, and nothing is judged to be behind). What a held thing is in front
         *  of or behind. */
        private final double axisX, axisY, axisZ;
        private final double[] axisDirection;
        /** {@code >= 0}: a mount. Every submission is pulled by exactly this much, none is swapped. */
        private final float uniformPull;
        /** LINE FLAVOR (26.3): the tier each armor MODEL INSTANCE was last submitted at (shared
         *  with the order(n) children) — trims render through a per-texture render type this
         *  side cannot rebuild, so an unknown render type on a known armor model takes that
         *  model's tier and stays coplanar with its piece, as vanilla draws it. */
        private final Map<Model<?>, Integer> modelTiers;
        /** One scratch stack per wrapper: every delegate submission COPIES the pose it is
         *  handed (verified per site in SubmitNodeCollection), so reuse is safe. */
        private final PoseStack scratch = new PoseStack();

        /** A mount: everything it submits pulled toward the camera by {@code pull} blocks. */
        static LiftedSubmitCollector uniform(SubmitNodeCollector delegate, float pull, double cameraDistance) {
            return new LiftedSubmitCollector(delegate, null, null, 0.0f, cameraDistance, java.util.Collections.emptyMap(), java.util.Collections.emptyMap(),
                    0.0, 0.0, 0.0, null, pull);
        }

        LiftedSubmitCollector(SubmitNodeCollector delegate, Model<?> skinModel, RenderType skinType,
                              float lift, double cameraDistance, Map<RenderType, Integer> tiers,
                              Map<RenderType, RenderType> culledShells,
                              double axisX, double axisY, double axisZ, double[] axisDirection) {
            this(delegate, skinModel, skinType, lift, cameraDistance, tiers, culledShells,
                    axisX, axisY, axisZ, axisDirection, -1.0f);
        }

        private LiftedSubmitCollector(SubmitNodeCollector delegate, Model<?> skinModel, RenderType skinType,
                              float lift, double cameraDistance, Map<RenderType, Integer> tiers,
                              Map<RenderType, RenderType> culledShells,
                              double axisX, double axisY, double axisZ, double[] axisDirection,
                              float uniformPull) {
            this.root = delegate;
            this.delegate = delegate;
            this.skinModel = skinModel;
            this.skinType = skinType;
            this.lift = lift;
            this.cameraDistance = cameraDistance;
            this.tiers = tiers;
            this.culledShells = culledShells;
            this.axisX = axisX;
            this.axisY = axisY;
            this.axisZ = axisZ;
            this.axisDirection = axisDirection;
            this.uniformPull = uniformPull;
            this.modelTiers = new IdentityHashMap<>();
        }

        private LiftedSubmitCollector(OrderedSubmitNodeCollector ordered, LiftedSubmitCollector parent) {
            this.root = ordered instanceof SubmitNodeCollector nested ? nested : null;
            this.delegate = ordered;
            this.skinModel = parent.skinModel;
            this.skinType = parent.skinType;
            this.lift = parent.lift;
            this.cameraDistance = parent.cameraDistance;
            this.tiers = parent.tiers;
            this.culledShells = parent.culledShells;
            this.axisX = parent.axisX;
            this.axisY = parent.axisY;
            this.axisZ = parent.axisZ;
            this.axisDirection = parent.axisDirection;
            this.uniformPull = parent.uniformPull;
            this.modelTiers = parent.modelTiers;
        }

        /** The lifted pose for a submission of {@code tier} ({@code < 0} = untouched). */
        private PoseStack lifted(PoseStack poseStack, int tier) {
            return lifted(poseStack, tier, false);
        }

        /** {@code behind}: one step further from the camera instead of the tier's lift nearer. */
        private PoseStack lifted(PoseStack poseStack, int tier, boolean behind) {
            if (cameraDistance <= 1.0) return poseStack;
            float blocks;
            if (uniformPull >= 0.0f) {
                blocks = uniformPull;
                behind = false;
            } else {
                if (tier < 0 || lift <= 0.0f) return poseStack;
                blocks = behind ? lift : lift * (1.0f + 0.8f * tier);
            }
            float f = FarPlayerDepthOrder.scale(cameraDistance, blocks, behind);
            if (f == 1.0f) return poseStack;
            PoseStack.Pose pose = scratch.last();
            pose.set(poseStack.last());
            pose.pose().scaleLocal(f);
            return scratch;
        }

        /** The game's armor render types draw everything 1/4096 of its distance nearer the
         *  camera (their "view offset" layering, there to keep armor off skin on an old depth
         *  buffer). Up close that is nothing. At 1000 blocks it is a quarter of a block, which
         *  brings wings over a chest, and from 2300 blocks a helmet's far wall before the face:
         *  the faults of the lift, further out. Where nothing is lifted this takes it back. */
        private static final float UNLAYER = 4096.0f / 4095.0f;

        private PoseStack unlayered(PoseStack poseStack) {
            PoseStack.Pose pose = scratch.last();
            pose.set(poseStack.last());
            pose.pose().scaleLocal(UNLAYER);
            return scratch;
        }

        /** Whether a model that is no armor (tier 2) is behind the body: wings by where the
         *  back faces, a skull never, anything else by where its own space starts. */
        private boolean modelIsBehind(Model<?> model, org.joml.Matrix4fc pose) {
            if (model instanceof ElytraModel) {
                return !FarPlayerDepthOrder.facesCamera(pose.m20(), pose.m21(), pose.m22(),
                        pose.m30(), pose.m31(), pose.m32());
            }
            if (model instanceof SkullModelBase) return false;
            return placeIsBehind(pose, 0.0f);
        }

        /** Whether the point {@code (at, at, at)} of a submission's own space is behind the
         *  body. One point stands for the whole thing, so a thing on the axis is a shell. */
        private boolean placeIsBehind(org.joml.Matrix4fc pose, float at) {
            if (axisDirection == null) return false;
            double x = (pose.m00() + pose.m10() + pose.m20()) * at + pose.m30();
            double y = (pose.m01() + pose.m11() + pose.m21()) * at + pose.m31();
            double z = (pose.m02() + pose.m12() + pose.m22()) * at + pose.m32();
            return FarPlayerDepthOrder.behindAxis(x, y, z, axisX, axisY, axisZ,
                    axisDirection[0], axisDirection[1], axisDirection[2], FarPlayerDepthOrder.ON_AXIS_BLOCKS);
        }

        /** The pose for a held item: lifted when it is on the camera's side of the body, a step
         *  further when it is behind. On the head it is a shell, and lifted. */
        private PoseStack liftedItem(PoseStack poseStack, ItemDisplayContext displayContext) {
            boolean behind = uniformPull < 0.0f && displayContext != ItemDisplayContext.HEAD
                    && placeIsBehind(poseStack.last().pose(), 0.5f);
            return lifted(poseStack, 2, behind);
        }

        private int tierOf(RenderType type) {
            if (type == skinType) return -1;
            return tiers.getOrDefault(type, 2);
        }

        /** {@link #tierOf(RenderType)} for a model submission: a known render type records the
         *  model instance's tier; an unknown one (a trim, its glint) inherits it. */
        private int tierOf(Model<?> model, RenderType type) {
            if (model == skinModel || type == skinType) return -1;
            Integer known = tiers.get(type);
            if (known != null) {
                modelTiers.put(model, known);
                return known;
            }
            return modelTiers.getOrDefault(model, 2);
        }

        @Override
        public OrderedSubmitNodeCollector order(int order) {
            return root == null ? this : new LiftedSubmitCollector(root.order(order), this);
        }

        @Override
        public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                    int lightCoords, int overlayCoords, int tintedColor,
                                    UvMapping uvMapping, int outlineColor) {
            int tier = tierOf(model, renderType);
            if (uniformPull < 0.0f && lift <= 0.0f) {
                // Nothing is lifted on this device. Armor and wings are drawn exactly where they
                // are: the pull of the game's own render type is taken back (unlayered).
                boolean layered = tier == 0 || tier == 1 || model instanceof ElytraModel;
                delegate.submitModel(model, state, layered ? unlayered(poseStack) : poseStack, renderType,
                    lightCoords, overlayCoords, tintedColor, uvMapping, outlineColor);
                return;
            }
            boolean behind = tier == 2 && uniformPull < 0.0f && modelIsBehind(model, poseStack.last().pose());
            PoseStack pose = lifted(poseStack, tier, behind);
            delegate.submitModel(model, state, pose, farSideCulled(culledShells, renderType, pose != poseStack),
                    lightCoords, overlayCoords, tintedColor, uvMapping, outlineColor);
        }

        // LINE FLAVOR (26.3): the crumbling overlay left submitModel for its own submit.
        @Override
        public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack,
                                               RenderType renderType, int lightCoords, int overlayCoords,
                                               int tintedColor, ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
            int tier = tierOf(model, renderType);
            delegate.submitCrumblingOverlay(model, state, lifted(poseStack, tier), renderType, lightCoords,
                    overlayCoords, tintedColor, crumblingOverlay);
        }

        @Override
        public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                         SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
            delegate.submitCustomGeometry(lifted(poseStack, tierOf(renderType)), renderType, customGeometryRenderer);
        }

        @Override
        public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                               int overlayCoords, int outlineColor, int[] tintLayers, ItemQuads quads,
                               ItemStackRenderState.FoilType foilType) {
            delegate.submitItem(liftedItem(poseStack, displayContext), displayContext, lightCoords, overlayCoords, outlineColor,
                    tintLayers, quads, foilType);
        }

        // Fabric's renderer API injects mesh-carrying twins of the item/block submits (their
        // defaults drop the mesh and fall back to the vanilla method); forward them WITH the
        // mesh so an FRAPI-enhanced held item keeps its geometry.
        // LINE FLAVOR (26.4, fabric-renderer-api 18): the item twin takes a Mesh like the
        // block twins (a MeshView up to 26.3).
        @Override
        public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                               int overlayCoords, int outlineColor, int[] tintLayers, ItemQuads quads,
                               Mesh mesh, ItemStackRenderState.FoilType foilType) {
            delegate.submitItem(liftedItem(poseStack, displayContext), displayContext, lightCoords, overlayCoords, outlineColor,
                    tintLayers, quads, mesh, foilType);
        }

        @Override
        public void submitBlockModel(PoseStack poseStack, RenderType renderType, List<BlockStateModelPart> parts,
                                     int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
            delegate.submitBlockModel(lifted(poseStack, tierOf(renderType)), renderType, parts, tintLayers,
                    lightCoords, overlayCoords, outlineColor);
        }

        @Override
        public void submitBlockModel(PoseStack poseStack, Function<ChunkSectionLayer, RenderType> renderTypes,
                                     boolean translucent, List<BlockStateModelPart> parts, Mesh mesh,
                                     int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
            // The layer the FRAPI default resolves this overload to — the same tier lookup as vanilla's.
            delegate.submitBlockModel(lifted(poseStack, tierOf(ChunkSectionLayerHelper.getRenderType(translucent))),
                    renderTypes, translucent, parts, mesh, tintLayers, lightCoords, overlayCoords, outlineColor);
        }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress,
                                             boolean flag) {
            delegate.submitBreakingBlockModel(poseStack, parts, progress, flag);
        }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, Mesh mesh,
                                             int progress, boolean flag) {
            delegate.submitBreakingBlockModel(poseStack, parts, mesh, progress, flag);
        }

        @Override
        public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
            delegate.submitShadow(poseStack, radius, pieces);
        }

        @Override
        public void submitNameTag(PoseStack poseStack, Vec3 nameTagAttachment, int offset, Component name,
                                  boolean seeThrough, int lightCoords, CameraRenderState camera) {
            delegate.submitNameTag(poseStack, nameTagAttachment, offset, name, seeThrough, lightCoords, camera);
        }

        @Override
        public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string,
                               boolean dropShadow, Font.DisplayMode displayMode, int lightCoords, int color,
                               int backgroundColor, int outlineColor) {
            delegate.submitText(poseStack, x, y, string, dropShadow, displayMode, lightCoords, color,
                    backgroundColor, outlineColor);
        }

        // LINE FLAVOR (26.3): text backgrounds became their own submit.
        @Override
        public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1, int lightCoords,
                                         Font.DisplayMode displayMode, int color) {
            delegate.submitTextBackground(poseStack, x0, y0, x1, y1, lightCoords, displayMode, color);
        }

        @Override
        public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) {
            delegate.submitFlame(poseStack, renderState, rotation);
        }

        @Override
        public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
            delegate.submitLeash(poseStack, leashState);
        }

        @Override
        public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState movingBlockRenderState,
                                      int outlineColor) {
            delegate.submitMovingBlock(poseStack, movingBlockRenderState, outlineColor);
        }

        @Override
        public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color,
                                       float width, boolean afterTerrain) {
            delegate.submitShapeOutline(poseStack, shape, renderType, color, width, afterTerrain);
        }

        @Override
        public void submitQuadParticleGroup(QuadParticleRenderState particles) {
            delegate.submitQuadParticleGroup(particles);
        }

        @Override
        public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState camera,
                                          boolean onTop) {
            delegate.submitGizmoPrimitives(group, camera, onTop);
        }

        @Override
        public <T extends SubmitNode> void submitCustom(SubmitRenderPhase<T> phase, T node) {
            delegate.submitCustom(phase, node);
        }
    }

    private record PendingTag(Component name, Vec3 anchor, int light) {}

    /** The name-tag anchor in world space: vanilla's NAME_TAG attachment + 0.5 (the extracted
     *  {@code nameTagAttachment} is null beyond vanilla's own tag range, so LSS resolves it). */
    private static Vec3 tagAnchor(Entity entity, Vec3 position) {
        Vec3 attachment = entity.getAttachments()
                .getNullable(EntityAttachment.NAME_TAG, 0, entity.getYRot());
        return attachment == null ? null : position.add(attachment.x, attachment.y + 0.5, attachment.z);
    }

    /** WI-6 proxy gate: the option (already folded with the hide-GUI key), the sneak rule (a
     *  NEW LSS policy — "sneak = don't advertise me"; vanilla's own sneak cap lives in code
     *  that never runs for a proxy) and — review fold D3 — vanilla's invisibility + team
     *  name-tag rules, so a team set to "never" is honoured beyond the tracking radius exactly
     *  as inside it (the proxy's team resolves through the scoreboard by name). */
    private static void queueProxyTag(List<PendingTag> out, Frustum frustum, boolean nameTags,
                                      FarPlayerClientTracker.TrackedFarPlayer tracked, Proxy proxy,
                                      LocalPlayer localPlayer, Vec3 position, IntSupplier light) {
        if (!nameTags) return;
        if ((tracked.latest().poseFlags() & FarPlayerWire.POSE_SNEAK) != 0) return;
        if (!vanillaNameVisibleIgnoringDistance(proxy, localPlayer)) return;
        queueNameTag(out, frustum, proxy, proxy.farName, position, light);
    }

    /** Resolves the anchor once, runs the tag's OWN frustum test (the body's box can be just
     *  off screen while the tag is on it), then queues — reading the light only for a tag that
     *  survived (the supplier is the culled-body / real-player lazy path). */
    private static void queueNameTag(List<PendingTag> out, Frustum frustum, Entity entity,
                                     Component name, Vec3 position, IntSupplier light) {
        Vec3 a = tagAnchor(entity, position);
        if (a == null) return;
        if (frustum != null && !frustum.isVisible(new AABB(a.x - 0.5, a.y - 0.5, a.z - 0.5,
                a.x + 0.5, a.y + 0.5, a.z + 0.5))) {
            return;
        }
        out.add(new PendingTag(name, a, light.getAsInt()));
    }

    /**
     * Vanilla's {@code LivingEntityRenderer.shouldShowName} ladder MINUS its distance clauses
     * (those are exactly what the gap fill supplies): invisibility to the local player and
     * the team name-tag visibility rules, verbatim. ({@code Player.shouldShowName()} is a
     * constant true, so the avatar renderer's extra conjunct adds nothing for players.)
     */
    private static boolean vanillaNameVisibleIgnoringDistance(AbstractClientPlayer player,
                                                              LocalPlayer localPlayer) {
        boolean visible = !player.isInvisibleTo(localPlayer);
        Team team = player.getTeam();
        Team own = localPlayer.getTeam();
        if (team == null) return visible;
        return switch (team.getNameTagVisibility()) {
            case ALWAYS -> visible;
            case NEVER -> false;
            case HIDE_FOR_OTHER_TEAMS -> own == null ? visible
                    : team.isAlliedTo(own) && (team.canSeeFriendlyInvisibles() || visible);
            case HIDE_FOR_OWN_TEAM -> own == null ? visible : !team.isAlliedTo(own) && visible;
        };
    }

    /**
     * WI-6: LSS draws the far-player name tag itself — vanilla gates entity name tags at its
     * name-tag distance (64 blocks by default) on every MC line and a proxy only exists beyond
     * the tracking radius, so {@code setCustomNameVisible} could never produce one. Vanilla's
     * {@code submitNameTag} math (attachment + 0.5, camera billboard, {@code (s, -s, s)}) laid
     * onto {@code submitText} with OUR pose (it captures the pose matrix verbatim — never
     * {@code submitNameTag}, which applies its own translate-then-scale and no-ops on a null
     * attachment), with three deliberate deviations: NORMAL (depth-tested) display mode only —
     * no see-through pass, the privacy stance that also rejects glow; vanilla's 25% background
     * behind the depth-tested text (legibility at distance); and {@code s = 0.025 ×
     * clamp(sqrt(d/64), 1, 8)} so the tag stays readable without turning a two-pixel body into
     * a full-size plate (constant apparent size looked like an ESP HUD — panel Q4). {@code d}
     * is the CAMERA distance (review fold F1: freecam/replay).
     *
     * <p>TWO submits, not one (live rig 2026-09-04 — the text flickered white/grey): the font
     * draws its background plate as a glyph effect 0.01 text-units NEARER than the glyphs,
     * which at far-tag range is a fraction of one depth-buffer step (24-bit depth, 0.05 near
     * plane: one step ≈ d² × 1.2e-6 blocks — 0.03 blocks at 160), so plate and glyphs z-fight
     * and the translucent plate tints the text wherever it wins. Vanilla escapes that only
     * because its plate lives in the depth-test-free pass this tag deliberately lacks. So:
     * submit 1 = plate + glyphs as vanilla lays them out; submit 2 = the glyphs alone in
     * {@code POLYGON_OFFSET} display mode — vanilla's own outline idiom
     * ({@code glPolygonOffset(-1, -10)}: at least ten depth units nearer, resolution-adaptive
     * on every depth format, zero perspective shift, no see-through window — the review's
     * replacement for a geometric lift). The pass runs all first submits, then all second
     * ones. LINE FLAVOR (26.3): the glyph-only second submit (opaque, no background) lands in
     * the SOLID phase, which renders BEFORE the text phase holding the plate — the opposite
     * order; it still reads correctly because the polygon-offset draw writes its biased depth
     * and the later plate fails the depth test at glyph pixels. Do not "fix" the submit order.
     * The push is unwound in a finally (fold D1).
     */
    private static void submitFarNameTag(SubmitNodeCollector collector, CameraRenderState cameraState,
                                         PendingTag tag, Vec3 cameraPosition, PoseStack poseStack,
                                         Font.DisplayMode mode, boolean withPlate) {
        Vec3 anchor = tag.anchor();
        double cameraDistance = anchor.distanceTo(cameraPosition);
        float scale = 0.025f * (float) Math.clamp(Math.sqrt(cameraDistance / 64.0), 1.0, 8.0);
        Minecraft minecraft = Minecraft.getInstance();
        Font font = minecraft.font;
        Component name = tag.name();
        poseStack.pushPose();
        try {
            poseStack.translate(anchor.x - cameraPosition.x, anchor.y - cameraPosition.y,
                    anchor.z - cameraPosition.z);
            poseStack.rotate(cameraState.orientation);
            poseStack.scale(scale, -scale, scale);
            float x = -font.width(name) / 2.0f;
            int background = (int) (minecraft.options.getBackgroundOpacity(0.25f) * 255.0f) << 24;
            collector.submitText(poseStack, x, 0.0f, name.getVisualOrderText(), false, mode, tag.light(), -1,
                    withPlate ? background : 0, 0);
        } finally {
            poseStack.popPose();
        }
    }

    /** The /lss diag line (WI-10): last pass's draw/cull/mount/tag counts + the light mode —
     *  the live-gate instrument the original black-proxy sighting lacked. */
    public static String diagLine() {
        var r = instance;
        if (r == null) return "FarPlayerRender: off";
        return "FarPlayerRender: drawn=" + r.lastDrawn + ", culled=" + r.lastCulled
                + ", mounts=" + r.lastMounts + ", tags=" + r.lastTags
                + ", light=" + (LSSClientConfig.CONFIG.farPlayersFullBright() ? "full" : "floor")
                + farPlaneDiag();
    }

    /** The far-plane extension's fragment (#364); empty while the setting is off. */
    private static String farPlaneDiag() {
        String fragment = FarPlaneExtension.diagFragment();
        return fragment == null ? "" : ", " + fragment;
    }

    /** Monotonic id from the LSS block, probed against the live level (a taken id —
     *  another mod's synthetic entity — is skipped, never reused). */
    private int nextEntityId(ClientLevel level) {
        int id = nextProxyId;
        while (level.getEntity(id) != null) id++;
        nextProxyId = id + 1;
        if (nextProxyId >= Integer.MAX_VALUE - 4096) nextProxyId = PROXY_ID_BASE;
        return id;
    }

    private static final class Proxy extends RemotePlayer {
        private final UUID trackedUuid;
        /** The cached tag text (WI-6) — never re-allocated per frame. */
        final Component farName;
        /** Fold (e2): render type -> lift tier for this proxy's equipment (refreshLiftTiers). */
        final Map<RenderType, Integer> liftTiers = new IdentityHashMap<>();
        /** Armor render type -> the same texture with face culling (refreshLiftTiers). */
        final Map<RenderType, RenderType> culledShells = new IdentityHashMap<>();
        private int maxRenderDistanceBlocks = 16384;
        private Vec3 lastWalkPosition;
        private int lastWalkTick = Integer.MIN_VALUE;

        /** LINE FLAVOR (26.4): {@code Entity.wasTouchingWater} is gone. Water contact is
         *  kept by an {@code EntityFluidInteraction} that only a ticking entity updates;
         *  {@code isInWater()} asks it for water and {@code isVisuallyCrawling()} is
         *  {@code isVisuallySwimming() && !isInSwimmableLiquid()} (javap, 26.4). A proxy
         *  never ticks, so it answers both from the wire's swim flag, which is what
         *  setting the old field did. */
        private boolean farInWater;

        @Override
        public boolean isInWater() {
            return this.farInWater;
        }

        @Override
        public boolean isInSwimmableLiquid() {
            return this.farInWater;
        }

        private Proxy(ClientLevel level, UUID trackedUuid, String name, int entityId) {
            super(level, new GameProfile(trackedUuid, name));
            this.trackedUuid = trackedUuid;
            this.farName = Component.literal(name);
            // WI-6: LSS draws the tag itself; vanilla's path can never fire for a proxy.
            this.setCustomNameVisible(false);
            this.setId(entityId);
            this.noPhysics = true;
            this.setNoGravity(true);
            this.setInvisible(false);
            // Deliberately NO setGlowingTag — see the class javadoc.
        }

        void apply(FarPlayerClientTracker.TrackedFarPlayer tracked,
                   dev.vox.lss.common.farplayers.FarPlayerMotion.Sample sample,
                   Vec3 position, double cameraDistance, int maxRenderDistanceBlocks,
                   boolean allowWalk, int animationTick, Map<String, Item> itemCache,
                   EquipmentAssetManager equipmentAssets) {
            byte pose = tracked.latest().poseFlags();
            boolean gliding = (pose & FarPlayerWire.POSE_GLIDE) != 0;
            boolean swimming = (pose & FarPlayerWire.POSE_SWIM) != 0;
            boolean sneaking = (pose & FarPlayerWire.POSE_SNEAK) != 0;

            this.maxRenderDistanceBlocks = maxRenderDistanceBlocks;
            boolean newTick = this.tickCount != animationTick;
            this.tickCount = animationTick;
            this.setOldPosAndRot(position, sample.yaw(), sample.pitch());
            this.xo = position.x;
            this.yo = position.y;
            this.zo = position.z;
            this.xOld = position.x;
            this.yOld = position.y;
            this.zOld = position.z;
            this.snapTo(position, sample.yaw(), sample.pitch());
            this.setYRot(sample.yaw());
            this.yRotO = sample.yaw();
            this.setXRot(sample.pitch());
            this.xRotO = sample.pitch();
            this.setYBodyRot(sample.yaw());
            this.yBodyRotO = sample.yaw();
            this.setYHeadRot(sample.headYaw());
            this.yHeadRotO = sample.headYaw();
            this.setShiftKeyDown(sneaking);
            this.setSwimming(swimming);
            this.farInWater = swimming; // F7: the swim pitch term + isVisuallyCrawling read it
            this.setPose(gliding ? Pose.FALL_FLYING
                    : swimming ? Pose.SWIMMING
                    : sneaking ? Pose.CROUCHING
                    : Pose.STANDING);
            // Tick-only render inputs that vanilla advances in LivingEntity.tick(), which never
            // runs for a render-only proxy (the walk cycle's family — hardening plan WI-6 fold
            // (d), live rig 2026-09-04): the FALL_FLYING shared flag (the humanoid extraction
            // reads isFallFlying(), NOT the pose — without it a glider stood upright with folded
            // wings), the fall-fly tick count behind the -90° glide tilt (vanilla's fade: full
            // at 10 ticks), the swim amount behind the swimming roll + stroke (vanilla's
            // ±0.09/tick ramp, via AccessorLivingEntity — the fields are private), and — this
            // line only — the elytra wing angles, which live in ElytraAnimationState and advance
            // only in its tick() (it reads the flag; a zero delta movement ramps to the full
            // spread), where 1.21.1's ElytraModel derived them from the flag + ticks itself.
            this.setSharedFlag(FLAG_FALL_FLYING, gliding);
            if (newTick) {
                this.fallFlyTicks = gliding ? Math.min(this.fallFlyTicks + 1, 10) : 0;
                var swim = (AccessorLivingEntity) (Object) this; // Proxy is final: cast via Object
                float swimAmount = swim.lss$getSwimAmount();
                swim.lss$setSwimAmountO(swimAmount);
                swim.lss$setSwimAmount(swimming ? Math.min(1.0f, swimAmount + 0.09f)
                        : Math.max(0.0f, swimAmount - 0.09f));
                this.elytraAnimationState.tick();
            }
            applyEquipment(tracked, itemCache);
            refreshLiftTiers(equipmentAssets);
            // WI-5: the model-parts byte (defaults to 0 = every overlay layer hidden — hat,
            // jacket, sleeves, pants were invisible on every proxy). All layers EXCEPT the
            // cape: the cape layer positions the cape from cloak fields only Player.tick's cloak
            // physics update — never run on a render-only proxy — so an enabled cape renders
            // relative to the origin. The wings layer selects the cape-textured elytra through
            // the same CAPE bit and the cape layer bails on an elytra chest, so the full byte is
            // safe exactly then. (Avatar owns the accessor on this line.)
            boolean elytra = this.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA);
            byte parts = cameraDistance <= OVERLAY_MAX_DISTANCE_BLOCKS || !liftNeeded() // camera basis: depth resolution is the camera's
                    ? (byte) (elytra ? 0x7F : 0x7E)
                    : (byte) (elytra ? 0x01 : 0x00); // fold (e): base skin only past the overlay range
            this.getEntityData().set(DATA_PLAYER_MODE_CUSTOMISATION, parts);
            updateWalkAnimation(position, allowWalk,
                    gliding || swimming || tracked.latest().vehicle() != null,
                    animationTick);
        }

        private static final double[] UPRIGHT = {0.0, 1.0, 0.0};

        /** The direction of the line through the position that the body lies along, feet to
         *  head: up for a body that stands, sits or sneaks; tipped forward the way the game
         *  tips a glider. {@code null} for a swimmer, whose body the game also shifts off
         *  that line. */
        double[] bodyAxis() {
            if (this.isFallFlying()) {
                float ticks = this.fallFlyTicks;
                return FarPlayerDepthOrder.glideAxis(this.yBodyRot, this.getXRot(), ticks * ticks / 100.0f);
            }
            return this.getPose() == Pose.SWIMMING ? null : UPRIGHT;
        }

        /** Whether no skin below the face is bare: helmet, chestplate, leggings and boots. */
        boolean inFullArmor() {
            return armored(EquipmentSlot.HEAD) && armored(EquipmentSlot.CHEST)
                    && armored(EquipmentSlot.LEGS) && armored(EquipmentSlot.FEET);
        }

        /** Whether this slot holds armor: an equippable for the slot with an asset, as the
         *  armor layer asks, and no glider (wings have an asset too, and are no armor). */
        boolean armored(EquipmentSlot slot) {
            var stack = this.getItemBySlot(slot);
            Equippable equippable = stack.get(DataComponents.EQUIPPABLE);
            return equippable != null && equippable.slot() == slot && equippable.assetId().isPresent()
                    && !stack.has(DataComponents.GLIDER);
        }

        /** Fold (e2): the lift TIER per render type for THIS proxy's equipment (see
         *  LiftedSubmitCollector): the inner armor model (LEGS — HumanoidArmorLayer.usesInnerModel;
         *  a 1/32-block shell) is tier 0, outer armor + trims + glint tier 1, everything else
         *  (held items, the elytra) tier 2. Exact render-type identities, computed the way the
         *  armor layer computes them on this line — the equipment asset's layers for the slot's
         *  layer type, each layer's texture through {@code getTextureLocation} (the
         *  {@code EquipmentLayerRenderer.layerTextureLookup} key with no player-texture
         *  override), then the memoized {@code armorCutoutNoCull} — never string-sniffed.
         *  Rebuilt per apply from the equipment the wire just set; identity-keyed. */
        private void refreshLiftTiers(EquipmentAssetManager equipmentAssets) {
            liftTiers.clear();
            culledShells.clear();
            // LINE FLAVOR (26.3): trims render per trim texture (RenderTypes.armorTrim keyed by
            // EquipmentLayerRenderer's private TrimTextureKey) — not reproducible here, so trims and
            // their glint (trimmedArmorGlint) stay OUT of this map and inherit the tier of the armor
            // model instance they are submitted on (LiftedSubmitCollector.modelTiers) — coplanar
            // with their own piece, never pulled through the piece in front of it.
            // Foil armor is ONE render type per texture (armorCutoutNoCullGlint), tiered with its armor.
            if (equipmentAssets == null) return;
            for (EquipmentSlot slot : ARMOR_EQUIPMENT_SLOTS) {
                Equippable equippable = this.getItemBySlot(slot).get(DataComponents.EQUIPPABLE);
                // HumanoidArmorLayer.shouldRender: an asset id AND the matching slot.
                if (equippable == null || equippable.slot() != slot || equippable.assetId().isEmpty()) continue;
                boolean inner = slot == EquipmentSlot.LEGS;
                EquipmentClientInfo.LayerType layerType = inner
                        ? EquipmentClientInfo.LayerType.HUMANOID_LEGGINGS : EquipmentClientInfo.LayerType.HUMANOID;
                for (EquipmentClientInfo.Layer layer : equipmentAssets.get(equippable.assetId().get()).getLayers(layerType)) {
                    var texture = layer.getTextureLocation(layerType);
                    liftTiers.put(RenderTypes.armorCutoutNoCull(texture), inner ? 0 : 1);
                    liftTiers.put(RenderTypes.armorCutoutNoCullGlint(texture), inner ? 0 : 1);
                    // Same texture, same cutout, back faces culled: the shell's far wall is
                    // not drawn (LiftedSubmitCollector). The glint type has no such twin and
                    // far players carry no glint (FarPlayerWire).
                    culledShells.put(RenderTypes.armorCutoutNoCull(texture), RenderTypes.entityCutoutCull(texture));
                }
            }
        }

        private void applyEquipment(FarPlayerClientTracker.TrackedFarPlayer tracked,
                                    Map<String, Item> itemCache) {
            // Wire slot order (FarPlayerWire/EQUIPMENT docs): HEAD CHEST LEGS FEET MAIN OFF.
            EquipmentSlot[] slots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST,
                    EquipmentSlot.LEGS, EquipmentSlot.FEET,
                    EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND};
            String[] ids = tracked.equipmentIdentities();
            int[] counts = tracked.equipmentCounts();
            for (int i = 0; i < slots.length; i++) {
                this.setItemSlot(slots[i], stackFor(
                        ids == null ? null : ids[i],
                        counts == null ? 1 : Math.max(1, counts[i]), itemCache));
            }
        }

        private static ItemStack stackFor(String identity, int count,
                                          Map<String, Item> itemCache) {
            if (identity == null) return ItemStack.EMPTY;
            Item item = itemCache.size() >= ITEM_CACHE_CAP && !itemCache.containsKey(identity)
                    ? resolveItem(identity) // cap reached: resolve uncached (C-M2 armor)
                    : itemCache.computeIfAbsent(identity, Proxy::resolveItem);
            return item == null || item == Items.AIR ? ItemStack.EMPTY
                    : new ItemStack(item, count);
        }

        private static Item resolveItem(String id) {
            try {
                // Cross-version sessions (Via) can carry identities this client's
                // registry lacks — an unknown identity renders as an EMPTY slot,
                // the far-player analogue of the column fallback ladder.
                return BuiltInRegistries.ITEM.getValue(Identifier.parse(id));
            } catch (Exception e) {
                return Items.AIR;
            }
        }

        private void updateWalkAnimation(Vec3 position, boolean allowWalk,
                                         boolean nonWalkingPose, int animationTick) {
            // This line's WalkAnimationState.stop() zeroes speedOld as well as speed and
            // position (verified against the 26.2 bytecode) — the 1.21.1 twins' setSpeed(0)
            // + update(0, 1) sawtooth fix is not needed here.
            if (lastWalkPosition == null || animationTick == lastWalkTick) {
                if (lastWalkPosition == null) {
                    lastWalkPosition = position;
                    lastWalkTick = animationTick;
                    this.walkAnimation.stop();
                }
                return;
            }
            lastWalkTick = animationTick;
            if (!allowWalk || nonWalkingPose) {
                this.walkAnimation.stop();
                lastWalkPosition = position;
                return;
            }
            float movement = (float) Mth.length(position.x - lastWalkPosition.x, 0,
                    position.z - lastWalkPosition.z);
            this.walkAnimation.update(Math.min(movement * 4.0f, 1.0f),
                    WALK_ANIMATION_SCALE, 1.0f);
            lastWalkPosition = position;
        }

        @Override
        protected PlayerInfo getPlayerInfo() {
            // TAB-listed players carry skins; the proxy borrows them.
            var connection = Minecraft.getInstance().getConnection();
            if (connection != null) {
                PlayerInfo info = connection.getPlayerInfo(trackedUuid);
                if (info != null) return info;
            }
            return super.getPlayerInfo();
        }

        @Override
        public boolean shouldRenderAtSqrDistance(double distanceSquared) {
            double max = Math.max(64, maxRenderDistanceBlocks);
            return distanceSquared <= max * max;
        }
    }

    /**
     * E2 renderer wiring, called once from {@link dev.vox.lss.LSSClient} (moved here
     * from FarPlayerClientSupport at N-1b — Fabric event registration is per-loader
     * wiring; the support class is xplat): the COLLECT_SUBMITS pass (contained — a
     * renderer bug degrades to no proxies) plus the ENTITY_LOAD edge trigger (a real
     * player entity appearing kills its proxy the same frame — the crossfade guard;
     * UNLOAD needs no hook, the per-frame real-present conjunct picks it up next pass).
     */
    public static void initRenderer() {
        // Off on a line that sets RENDER_AVAILABLE to false: nothing is registered.
        if (!RENDER_AVAILABLE) return;
        var renderer = new FarPlayerRenderer();
        FarPlayerRenderer.install(renderer);
        // PER-LINE INVARIANT (surfaces row 15): the event must fire BEFORE this
        // line's submit-storage drain — verify against LevelRenderer bytecode on a
        // port; the event NAME is not the invariant and flips meaning across lines.
        // LINE FACT (26.4, javap 2026-12-18; Fabric API 0.169.4+26.4, fabric-rendering-v1
        // 30.0.3): LevelRendererMixin.afterCollectSubmits invokes COLLECT_SUBMITS at
        // LevelRenderer.submitFeatures RETURN, and LevelRenderer.render calls
        // submitFeatures (offset 83) before featureRenderDispatcher.prepareFrame(
        // submitNodeStorage) (offset 104), which is the drain. That is 26.3's shape
        // exactly (27.0.14: the same injection; offsets 79 and 100). The vanilla submit
        // interfaces (OrderedSubmitNodeCollector, SubmitNodeCollector), AvatarRenderState
        // and CameraRenderState have the same members on 26.3 and 26.4. Not seen on a
        // screen yet.
        net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents
                .COLLECT_SUBMITS.register(renderer::render);
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents
                .ENTITY_LOAD.register((entity, world) -> {
                    if (entity instanceof net.minecraft.world.entity.player.Player p) {
                        FarPlayerRenderer.onRealPlayerLoad(p.getUUID());
                    }
                });
    }
}
