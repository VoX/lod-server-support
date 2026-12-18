package dev.vox.lss.testutil;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Source pins for the far-player renderer's 2026-09-04 hardening decisions
 * (far-player-render-hardening-plan.md; the renderer is version-volatile and render-only, so
 * no JUnit can exercise it — the DECISIONS are pinned as text instead, the
 * {@code NeoForgeLoaderSeamContractTest} idiom). The Fabric renderer is the source of truth
 * and is pinned unconditionally; the NeoForge twin is pinned only where it renders
 * ({@code RENDER_AVAILABLE = true} — on this line it is a stub).
 *
 * <p>The expected strings are LINE FACTS (this 26.3 line: {@code LightCoordsUtil} + the
 * extract/submit pipeline, the frustum from the extracted camera state, {@code submitText}
 * tags, the pose-scaling {@code LiftedSubmitCollector} in place of 1.21.1's per-vertex
 * {@code LiftedBufferSource}, no batch to end, a real {@code WalkAnimationState.stop()}) —
 * hand-mirrored per line like the other contract tests.
 */
class FarPlayerRenderSourceContractTest {

    private static final String FABRIC = "fabric/src/main/java/dev/vox/lss/networking/client/FarPlayerRenderer.java";
    private static final String NEOFORGE = "neoforge/src/main/java/dev/vox/lss/networking/client/FarPlayerRenderer.java";

    @Test
    void theFabricRendererCarriesEveryHardeningDecision() throws IOException {
        pin(Files.readString(RepoPaths.locate(FABRIC)), "fabric");
    }

    @Test
    void theNeoForgeTwinCarriesThemWhereItRenders() throws IOException {
        Path twin = RepoPaths.locate(NEOFORGE);
        String src = Files.readString(twin);
        if (!src.contains("RENDER_AVAILABLE = true")) {
            // A stub line — nothing to pin except the xplat diag coupling it must satisfy.
            assertTrue(src.contains("public static String diagLine()"),
                    "neoforge: the stub must still carry diagLine() for the xplat command");
            return;
        }
        pin(src, "neoforge");
    }

    private static void pin(String src, String tree) {
        // WI-1/WI-2: the sky-15 floor with the real block light, the full-bright short-circuit,
        // written INTO the extracted render state (this line's submit pipeline reads
        // state.lightCoords at draw time), for proxies AND mounts; no chunk-state fallback.
        assertTrue(src.contains("LightCoordsUtil.pack(LightCoordsUtil.block(vanilla), 15)"),
                tree + ": proxy light must be the sky-15 floor over vanilla's block light");
        assertTrue(src.contains("if (fullBright) return LightCoordsUtil.FULL_BRIGHT;"),
                tree + ": farPlayersFullBright must short-circuit to FULL_BRIGHT");
        assertTrue(src.contains("renderState.lightCoords = light;")
                        && src.contains("vState.lightCoords = packedLightFor(dispatcher, mount.entity, partialTick, fullBright);"),
                tree + ": the floored light must be written into the extracted state (proxy and mount)");
        assertFalse(src.contains("pack(15, 15)"),
                tree + ": no loaded/unloaded full-bright split (ClientLevel.hasChunk is unconditionally true)");
        // WI-3: the submits (only) are frustum-culled — proxies AND mounts — from the extracted
        // camera state's frustum (gated on initialized), and never via dispatcher.shouldRender
        // (vanilla's distance term + Sable's injection).
        assertTrue(src.contains("Frustum frustum = cameraState.initialized ? cameraState.cullFrustum : null;"),
                tree + ": the frustum comes from the extracted camera state, gated on initialized");
        assertTrue(src.contains("if (!isInFrustum(frustum, proxy)) return CULLED;")
                        && src.contains("if (!isInFrustum(frustum, mount.entity)) return -1;"),
                tree + ": proxy and mount submits must be frustum-culled");
        assertTrue(src.indexOf("if (!isInFrustum(frustum, proxy)) return CULLED;")
                        < src.indexOf("var renderState = dispatcher.extractEntity(proxy, partialTick);"),
                tree + ": the proxy's frustum test must run BEFORE its extraction (port review fold 1)");
        assertTrue(src.contains("() -> light != CULLED ? light : packedLightFor(dispatcher, proxy, partialTick, fullBright)"),
                tree + ": a culled proxy reads the light only if its tag survives (lazy supplier)");
        // Port review fold 2: inside vanilla's tag range (tracking radius < 64) vanilla would draw
        // its own tag + score plate over LSS's — both are cleared on the extracted state.
        assertTrue(src.contains("renderState.nameTag = null;")
                        && src.contains("if (renderState instanceof AvatarRenderState avatar) avatar.scoreText = null;"),
                tree + ": vanilla's name tag and score text must be suppressed on the proxy's render state");
        assertTrue(src.contains("AABB box = entity.getBoundingBox().inflate(0.5);"),
                tree + ": the cull box is the entity box (noCulling/getBoundingBoxForCulling are renderer-protected here)");
        assertFalse(src.contains("dispatcher.shouldRender("),
                tree + ": never dispatcher.shouldRender — it carries the distance cull");
        // WI-4 has no analogue on the submit pipeline (the storage drains the frame itself);
        // the arg-less endBatch stays forbidden everywhere.
        assertFalse(src.contains(".endBatch()"), tree + ": the arg-less endBatch() is forbidden here");
        // WI-5: the model-parts byte, all layers but the cape (cloak physics never run) unless elytra.
        assertTrue(src.contains("(byte) (elytra ? 0x7F : 0x7E)")
                        && src.contains("this.getEntityData().set(DATA_PLAYER_MODE_CUSTOMISATION, parts);"),
                tree + ": the model-parts byte must expose the overlay layers (cape only with an elytra)");
        // WI-6: own name tag through submitText (never submitNameTag — its own translate/scale
        // and null-attachment no-op) — depth-tested only, sneak-hidden, sqrt-scaled,
        // camera-distance based (review fold F1); vanilla's path off.
        assertTrue(src.contains("collector.submitText(poseStack, x, 0.0f, name.getVisualOrderText(), false, mode, tag.light(), -1,\n"
                        + "                    withPlate ? background : 0, 0);")
                        && !src.contains("collector.submitNameTag("),
                tree + ": the far name tag is a submitText with OUR pose, plate on the first submit only");
        assertTrue(src.contains("Font.DisplayMode.NORMAL") && !src.contains("SEE_THROUGH"),
                tree + ": the far name tag is depth-tested only (no see-through pass)");
        assertTrue(src.contains("FarPlayerWire.POSE_SNEAK) != 0) return;"),
                tree + ": sneaking far players show no tag");
        assertTrue(src.contains("0.025f * (float) Math.clamp(Math.sqrt(cameraDistance / 64.0), 1.0, 8.0)"),
                tree + ": the tag scale rule is 0.025 × sqrt(d/64) clamped to [1, 8], d = camera distance");
        assertTrue(src.contains("this.setCustomNameVisible(false);") && !src.contains("setCustomName("),
                tree + ": vanilla's tag path stays off and the name is cached, not re-set per frame");
        // Live-rig fold (a): the plate/glyph z-fight fix is a SECOND, glyph-only submit in
        // POLYGON_OFFSET mode (vanilla's outline idiom), all first submits before all second ones.
        assertTrue(src.contains("Font.DisplayMode.NORMAL, true);")
                        && src.contains("Font.DisplayMode.POLYGON_OFFSET, false);"),
                tree + ": the second, glyph-only tag submit must use POLYGON_OFFSET and no plate");
        assertTrue(src.contains("        poseStack.pushPose();\n        try {")
                        && src.contains("        } finally {\n            poseStack.popPose();\n        }"),
                tree + ": the tag submit's push must be unwound in a finally (fold D1)");
        // Fold (b): the tag gap past vanilla's own cap — tracked players past it get the LSS tag
        // under vanilla's ladder, camera-distance based, only where vanilla drew a body. On this
        // line vanilla's cap is the NAME_TAG_DISTANCE attribute (default 64), honoured both ways.
        assertTrue(src.contains("boolean nameTags = config.nameTags() && !minecraft.gui.hud.isHidden();"),
                tree + ": every tag (proxy or real) must honour the hide-GUI key (fold D3)");
        assertTrue(src.contains("for (var realPlayer : level.players())")
                        && src.contains("if (active.contains(realPlayer.getUUID())) continue;")
                        && src.contains("&& !minecraft.levelRenderer.isSectionCompiledAndVisible(realBlock, sectionFadeMillis)) continue;")
                        && src.contains("double cameraDistanceSq = cameraPosition.distanceToSqr(realPosition);")
                        && src.contains("double range = realPlayer.getAttributeValue(Attributes.NAME_TAG_DISTANCE);")
                        && src.contains("if (cameraDistanceSq < range * range) continue;")
                        && src.contains("if (!vanillaNameVisibleIgnoringDistance(realPlayer, localPlayer)) continue;")
                        && src.contains("Mth.lerp(partialTick, realPlayer.xOld, realPlayer.getX())"),
                tree + ": tracked players past vanilla's tag range get the LSS tag under vanilla's ladder");
        assertTrue(src.contains("queueProxyTag(pendingTags, frustum, nameTags, tracked, proxy, localPlayer, position,")
                        && src.contains("if (!vanillaNameVisibleIgnoringDistance(proxy, localPlayer)) return;"),
                tree + ": proxy tags route through the option + sneak gate AND vanilla's team ladder (fold D3)");
        // Fold (c): this line's WalkAnimationState.stop() zeroes speedOld (verified) — the stop
        // goes through it, never a bare setSpeed(0).
        assertTrue(src.contains("this.walkAnimation.stop();") && !src.contains("walkAnimation.setSpeed("),
                tree + ": the walk-cycle stop is this line's WalkAnimationState.stop()");
        // Fold (d): the other tick-only render inputs — the FALL_FLYING shared flag + fall-fly
        // ticks (glide tilt), the swim amount (swimming roll + stroke), the water flag behind the
        // swim pitch term, and (this line) the elytra animation state behind the wing angles —
        // advanced by the proxy itself, once per tick.
        assertTrue(src.contains("this.setSharedFlag(FLAG_FALL_FLYING, gliding);")
                        && src.contains("this.fallFlyTicks = gliding ? Math.min(this.fallFlyTicks + 1, 10) : 0;")
                        && src.contains("swim.lss$setSwimAmountO(swimAmount);")
                        // LINE FLAVOR (26.4): Entity.wasTouchingWater is gone; the proxy answers
                        // isInWater() and isInSwimmableLiquid() from its own flag.
                        && src.contains("this.farInWater = swimming;")
                        && src.contains("public boolean isInWater() {")
                        && src.contains("public boolean isInSwimmableLiquid() {")
                        && src.contains("this.elytraAnimationState.tick();"),
                tree + ": glide flag/ticks, swim amount, water flag and elytra state must be faked per tick on the proxy");
        // Fold (e): armor/held items are depth-lifted through the wrapping collector (the skin's
        // own submission passes through; the pose is scaled about the camera), the overlay
        // layers are distance-gated; a mount is wrapped only to be lifted with its riders' armor.
        assertEquals(1, count(src, "new LiftedSubmitCollector(collector, skinModel(dispatcher, proxy), skinRenderType(dispatcher, proxy),"),
                tree + ": the proxy submit must go through the lifting collector");
        assertTrue(src.contains("int tier = tierOf(model, renderType);")
                        && src.contains("if (model == skinModel || type == skinType) return -1;")
                        && src.contains("if (type == skinType) return -1;")
                        && src.contains("pose.pose().scaleLocal(f);")
                        && src.contains("Math.clamp(distance * distance * 6e-6, 0.02, 4.0)")
                        && src.contains("OVERLAY_MAX_DISTANCE_BLOCKS = 80.0")
                        && src.contains("byte parts = cameraDistance <= OVERLAY_MAX_DISTANCE_BLOCKS")
                        && src.contains("armorLiftBlocks(cameraDistance), cameraDistance, proxy.liftTiers, proxy.culledShells,")
                        && src.contains("position.x - cameraPosition.x, position.y - cameraPosition.y, position.z - cameraPosition.z,")
                        && src.contains("proxy.bodyAxis()));"),
                tree + ": the skin submission is never lifted, the lift and the overlay gate use the CAMERA distance, overlays are gated");
        // Wings and held things are no shells: they are lifted only on the camera's side of the
        // body and drawn a step further behind it; what is worn on the head stays a shell; a
        // mount is lifted with the armor of riders in full armor; a boat's rider sits along the boat
        // (2026-12-13, the far-player visual pass: wings covered a far player who faced the
        // camera, a block held behind the body was drawn across it, leg armor showed through
        // the side of a boat, and a rider who looked aside sat twisted in the boat). The
        // arithmetic is FarPlayerDepthOrder, with its own test.
        assertTrue(src.contains("boolean behind = tier == 2 && uniformPull < 0.0f && modelIsBehind(model, poseStack.last().pose());")
                        && src.contains("return !FarPlayerDepthOrder.facesCamera(pose.m20(), pose.m21(), pose.m22(),")
                        && src.contains("if (model instanceof SkullModelBase) return false;")
                        && src.contains("boolean behind = uniformPull < 0.0f && displayContext != ItemDisplayContext.HEAD")
                        && src.contains("&& placeIsBehind(poseStack.last().pose(), 0.5f);")
                        && count(src, "delegate.submitItem(liftedItem(poseStack, displayContext), displayContext,") == 2
                        && src.contains("if (axisDirection == null) return false;")
                        && src.contains("return FarPlayerDepthOrder.behindAxis(x, y, z, axisX, axisY, axisZ,")
                        && src.contains("axisDirection[0], axisDirection[1], axisDirection[2], FarPlayerDepthOrder.ON_AXIS_BLOCKS);")
                        && src.contains("return FarPlayerDepthOrder.glideAxis(this.yBodyRot, this.getXRot(), ticks * ticks / 100.0f);")
                        && src.contains("return this.getPose() == Pose.SWIMMING ? null : UPRIGHT;"),
                tree + ": wings and held things must go behind the body when they are on its far side");
        assertTrue(src.contains("blocks = behind ? lift : lift * (1.0f + 0.8f * tier);")
                        && src.contains("float f = FarPlayerDepthOrder.scale(cameraDistance, blocks, behind);"),
                tree + ": behind the body is one step further, in front is the tier's lift nearer");
        assertTrue(src.contains("mountPull > 0.0f ? LiftedSubmitCollector.uniform(collector, mountPull, mountDistance) : collector);")
                        && src.contains("float mountPull = mountLiftBlocks(armorLiftBlocks(mountDistance), wireVehicle.typeIdentity(), mount.entity, proxy);")
                        && src.contains("if (!mountType.startsWith(\"minecraft:\")) return 0.0f;")
                        && src.contains("return FarPlayerDepthOrder.mountLiftBlocks(lift, lift * (1.0f + 0.8f * 1),")
                        && src.contains("!(mount instanceof net.minecraft.world.entity.LivingEntity), everyRiderInFullArmor);")
                        && src.contains("boolean everyRiderInFullArmor = rider.inFullArmor();")
                        && src.contains("everyRiderInFullArmor &= passenger instanceof Proxy other && other.inFullArmor();")
                        && src.contains("return armored(EquipmentSlot.HEAD) && armored(EquipmentSlot.CHEST)")
                        && src.contains("&& armored(EquipmentSlot.LEGS) && armored(EquipmentSlot.FEET);")
                        && src.contains("&& !stack.has(DataComponents.GLIDER);"),
                tree + ": a mount is lifted only under riders in full armor: as far as leggings under them, as outer armor around them");
        assertTrue(src.contains("double x = (pose.m00() + pose.m10() + pose.m20()) * at + pose.m30();")
                        && src.contains("double y = (pose.m01() + pose.m11() + pose.m21()) * at + pose.m31();")
                        && src.contains("double z = (pose.m02() + pose.m12() + pose.m22()) * at + pose.m32();")
                        && src.contains("this.axisDirection = parent.axisDirection;")
                        && src.contains("this.uniformPull = parent.uniformPull;"),
                tree + ": a thing's place is its pose applied to one point, and ordered sub-collectors keep the axis and the mount's lift");
        // The lift is for a depth buffer that cannot tell a shell from skin. This line's game draws
        // with a reversed 32-bit float one wherever the device maps depth to 0..1, and there
        // nothing is lifted and the skin's overlay layers are drawn at every distance (decisions
        // review of 2026-12-13, checked in pictures at 230, 450 and 900 blocks).
        assertTrue(src.contains("needed = !com.mojang.blaze3d.systems.RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();")
                        && src.contains("needed = true; // not known: as every release before")
                        && src.contains("return liftNeeded() ? (float) Math.clamp(distance * distance * 6e-6, 0.02, 4.0) : 0.0f;")
                        && src.contains("System.getProperty(\"lss.farPlayerLift\", \"auto\")")
                        && src.contains("byte parts = cameraDistance <= OVERLAY_MAX_DISTANCE_BLOCKS || !liftNeeded()")
                        // and the game's own 1/4096 pull on armor and wings is taken back
                        && src.contains("if (uniformPull < 0.0f && lift <= 0.0f) {")
                        && src.contains("boolean layered = tier == 0 || tier == 1 || model instanceof ElytraModel;")
                        && src.contains("delegate.submitModel(model, state, layered ? unlayered(poseStack) : poseStack, renderType,")
                        && src.contains("private static final float UNLAYER = 4096.0f / 4095.0f;")
                        && src.contains("pose.pose().scaleLocal(UNLAYER);"),
                tree + ": far armor is lifted only where the depth buffer needs it, and the overlay gate follows");
        assertTrue(count(src, "seatInBoat(proxy, mount.entity);") == 2
                        && src.contains("if (!(vehicle instanceof AbstractBoat) || proxy.getVehicle() != vehicle) return;")
                        && src.contains("float head = FarPlayerDepthOrder.boatHeadYaw(body, proxy.getYHeadRot());"),
                tree + ": a boat's rider sits along the boat, every rider of it");
        // Fold (e2): the lift is TIERED per render type from the proxy's own equipment — inner
        // armor model lowest, outer armor + trims + glint above, everything else above that —
        // through the equipment-asset layers (the accessor mixin), never string-sniffed.
        assertTrue(src.contains("refreshLiftTiers(equipmentAssets);")
                        && src.contains("return tiers.getOrDefault(type, 2);")
                        && src.contains("lift * (1.0f + 0.8f * tier);")
                        && src.contains("boolean inner = slot == EquipmentSlot.LEGS;")
                        && src.contains("liftTiers.put(RenderTypes.armorCutoutNoCull(texture), inner ? 0 : 1);")
                        && src.contains("liftTiers.put(RenderTypes.armorCutoutNoCullGlint(texture), inner ? 0 : 1);")
                        && src.contains("((AccessorEntityRenderDispatcher) dispatcher).lss$getEquipmentAssets()"),
                tree + ": overlapping armor pieces must sit on different lift tiers");
        // LINE FLAVOR (26.3): trims render through per-texture render types this side cannot
        // rebuild; they inherit the tier of the armor model instance they are submitted on
        // (never the default top tier, which pulls a leggings trim through the chestplate).
        assertTrue(src.contains("return modelTiers.getOrDefault(model, 2);")
                        && src.contains("modelTiers.put(model, known);")
                        && src.contains("this.modelTiers = parent.modelTiers;")
                        && !src.contains("liftTiers.put(RenderTypes.trimmedArmorGlint(), 2);"),
                tree + ": trims must inherit their armor model's lift tier");
        // A lifted shell is drawn without its far side (2026-12-13: a far player in a helmet
        // had no face from about 220 blocks out, because the helmet's far wall was pulled in
        // front of it). The twin is the same texture with face culling, the swap happens only
        // for a submission that was lifted, and ordered sub-collectors carry the map along.
        assertTrue(src.contains("culledShells.put(RenderTypes.armorCutoutNoCull(texture), RenderTypes.entityCutoutCull(texture));")
                        && src.contains("delegate.submitModel(model, state, pose, farSideCulled(culledShells, renderType, pose != poseStack),")
                        && src.contains("return lifted ? culledShells.getOrDefault(requested, requested) : requested;")
                        && src.contains("this.culledShells = parent.culledShells;")
                        && src.contains("culledShells.clear();"),
                tree + ": a lifted armor shell must be drawn with back faces culled");
        assertTrue(src.contains("return root == null ? this : new LiftedSubmitCollector(root.order(order), this);"),
                tree + ": ordered sub-collectors (the armor layer's) must be wrapped too");
        assertTrue(src.contains("tierOf(ChunkSectionLayerHelper.getRenderType(translucent))"),
                tree + ": the FRAPI block-model overload resolves its tier like the vanilla one");
        // Fold (D1): the pass runs above a sentinel pose and every containment restores to it.
        assertTrue(src.contains("passMark = poseStack == null ? null : markPose(poseStack);")
                        && src.contains("if (passMark != null) unwindPose(poseStack, passMark);"),
                tree + ": the pose-stack sentinel must guard the whole pass");
        assertEquals(2, count(src, "restorePose(poseStack, passMark);"),
                tree + ": the seated-proxy catch and the mount catch must restore the pose sentinel");
    }

    private static int count(String src, String needle) {
        int n = 0;
        for (int i = src.indexOf(needle); i >= 0; i = src.indexOf(needle, i + needle.length())) n++;
        return n;
    }
}
