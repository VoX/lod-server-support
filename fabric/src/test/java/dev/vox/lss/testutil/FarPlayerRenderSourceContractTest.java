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
 * ({@code RENDER_AVAILABLE = true} — the four port lines carry a stub there).
 *
 * <p>The expected strings are LINE FACTS (this 1.21.1 line: {@code LightTexture} +
 * immediate {@code dispatcher.render}; the 26.x lines use {@code LightCoordsUtil} + the
 * submit pipeline) — hand-mirrored per line like the other contract tests.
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
        if (!src.contains("RENDER_AVAILABLE = true")) return; // a stub line — nothing to pin
        pin(src, "neoforge");
        // NeoForge-only clauses (review folds D2/C4): the nameplate-distance attribute both ways
        // (a server-shortened range hides, a server-raised range defers to vanilla's own tag),
        // and every per-proxy containment restores the pose sentinel.
        assertTrue(src.contains("realPlayer.getAttribute(NeoForgeMod.NAMETAG_DISTANCE)")
                        && src.contains("if (range < 64.0) continue;")
                        && src.contains("if (range > 64.0 && cameraDistanceSq < range * range) continue;"),
                "neoforge: the NAMETAG_DISTANCE attribute must be honoured in both directions");
        assertEquals(5, count(src, "restorePose(poseStack, passMark);"),
                "neoforge: three per-proxy drops + mount and seated catches must restore the pose sentinel");
    }

    private static void pin(String src, String tree) throws java.io.IOException {
        assertTrue(src.contains("restorePose(poseStack, passMark);\n                    latchSeatedFailure(tracked, proxy, t);"),
                tree + ": seated failure restores the next draw before failure latching");
        // WI-1/WI-2: the sky-15 floor with the real block light, the full-bright short-circuit,
        // and NO full-bright-by-chunk-state fallback (it was dead code: ClientLevel.hasChunk
        // is unconditionally true on this MC).
        assertTrue(src.contains("LightTexture.pack(LightTexture.block(vanilla), 15)"),
                tree + ": proxy light must be the sky-15 floor over vanilla's block light");
        assertTrue(src.contains("if (fullBright) return LightTexture.FULL_BRIGHT;"),
                tree + ": farPlayersFullBright must short-circuit to FULL_BRIGHT");
        assertFalse(src.contains("LightTexture.pack(15, 15)"),
                tree + ": the loaded/unloaded full-bright split must stay deleted (dead code)");
        // WI-3: the draw calls (only) are frustum-culled — proxies AND mounts — and never via
        // dispatcher.shouldRender (vanilla's distance term + Sable's injection).
        assertTrue(src.contains("if (isInFrustum(frustum, proxy))")
                        && src.contains("if (!isInFrustum(frustum, mount.entity)) return -1;"),
                tree + ": proxy and mount draws must be frustum-culled");
        assertFalse(src.contains("dispatcher.shouldRender("),
                tree + ": never dispatcher.shouldRender — it carries the distance cull");
        // WI-4: end our own shared batch; the arg-less endBatch stays forbidden.
        assertTrue(src.contains("bs.endLastBatch();"), tree + ": the pass must end its own shared batch");
        assertFalse(src.contains(".endBatch()"), tree + ": the arg-less endBatch() is forbidden here");
        // WI-5: the model-parts byte, all layers but the cape (cloak physics never run) unless elytra.
        assertTrue(src.contains("(byte) (elytra ? 0x7F : 0x7E)"),
                tree + ": the model-parts byte must expose the overlay layers (cape only with an elytra)");
        // WI-6: own name tag — depth-tested only, sneak-hidden, sqrt-scaled, camera-distance based
        // (review fold F1); vanilla's path off.
        assertTrue(src.contains("Font.DisplayMode.NORMAL") && !src.contains("SEE_THROUGH"),
                tree + ": the far name tag is depth-tested only (no see-through pass)");
        assertTrue(src.contains("FarPlayerWire.POSE_SNEAK) != 0) return;"),
                tree + ": sneaking far players show no tag");
        assertTrue(src.contains("0.025f * (float) Math.clamp(Math.sqrt(cameraDistance / 64.0), 1.0, 8.0)"),
                tree + ": the tag scale rule is 0.025 × sqrt(d/64) clamped to [1, 8], d = camera distance");
        assertTrue(src.contains("this.setCustomNameVisible(false);") && !src.contains("setCustomName("),
                tree + ": vanilla's tag path stays off and the name is cached, not re-set per frame");
        // Live-rig fold (a): the plate/glyph z-fight fix is a SECOND, glyph-only draw in
        // POLYGON_OFFSET mode (vanilla's outline idiom), all first draws before all second ones.
        assertTrue(src.contains("Font.DisplayMode.NORMAL, true);")
                        && src.contains("Font.DisplayMode.POLYGON_OFFSET, false);")
                        && src.contains("withPlate ? background : 0, tag.light());"),
                tree + ": the second, glyph-only tag draw must use POLYGON_OFFSET and no plate");
        assertTrue(src.contains("        poseStack.pushPose();\n        try {")
                        && src.contains("        } finally {\n            poseStack.popPose();\n        }"),
                tree + ": the tag draw's push must be unwound in a finally (fold D1)");
        // Fold (b): the 64..tracking-radius gap — tracked players past vanilla's cap get the LSS
        // tag under vanilla's ladder, camera-distance based, only where vanilla drew a body.
        assertTrue(src.contains("boolean nameTags = config.nameTags() && Minecraft.renderNames();"),
                tree + ": every tag (proxy or real) must honour the hide-GUI key (fold D3)");
        assertTrue(src.contains("for (var realPlayer : level.players())")
                        && src.contains("if (active.contains(realPlayer.getUUID())) continue;")
                        && src.contains("if (!level.isOutsideBuildHeight(realBlockPos.getY())")
                        && src.contains("&& !minecraft.levelRenderer.isSectionCompiled(realBlockPos)) continue;")
                        && src.contains("double cameraDistanceSq = cameraPosition.distanceToSqr(realPosition);")
                        && src.contains("if (cameraDistanceSq < 64.0 * 64.0) continue;")
                        && src.contains("!realPlayer.isInvisibleTo(localPlayer))) continue;")
                        && src.contains("Mth.lerp(partialTick, realPlayer.xOld, realPlayer.getX())"),
                tree + ": tracked players past vanilla's 64-block cap get the LSS tag under vanilla's ladder");
        assertTrue(src.contains("queueProxyTag(pendingTags, frustum, nameTags, tracked, proxy, localPlayer, position, light);")
                        && src.contains("if (!vanillaNameVisibleIgnoringDistance(proxy, localPlayer, true)) return;")
                        && src.contains("public boolean isInvisibleTo(Player player) {"),
                tree + ": proxy tags route through the option + sneak gate AND vanilla's team ladder (fold D3)");
        // Fold (c): the walk-cycle stop on this MC (no WalkAnimationState.stop()) — setSpeed(0)
        // alone leaves speedOld stale and the renderer sawtooths the limb swing at 20 Hz; the
        // ONE setSpeed(0) in the file must be the helper's, followed by update(0, 1)
        // (WalkAnimationStopTest pins the mechanism behaviourally).
        assertTrue(src.contains("this.walkAnimation.setSpeed(0.0f);\n            this.walkAnimation.update(0.0f, 1.0f);"),
                tree + ": stopWalkAnimation() must be setSpeed(0) + update(0, 1)");
        assertEquals(1, count(src, "setSpeed(0.0f)"),
                tree + ": every walk-cycle stop must go through stopWalkAnimation() (one setSpeed(0) in the file)");
        // Fold (d): the other tick-only render inputs — the FALL_FLYING shared flag + fall-fly
        // ticks (glide tilt, spread wings), the swim amount (swimming roll + stroke) and the
        // water flag behind the swim pitch term — advanced by the proxy itself, once per tick.
        assertTrue(src.contains("this.setSharedFlag(SHARED_FLAG_FALL_FLYING, gliding);")
                        && src.contains("this.fallFlyTicks = gliding ? Math.min(this.fallFlyTicks + 1, 10) : 0;")
                        && src.contains("swim.lss$setSwimAmountO(swimAmount);")
                        && src.contains("this.wasTouchingWater = swimming;"),
                tree + ": glide flag/ticks, swim amount and the water flag must be faked per tick on the proxy");
        // Fold (e): armor/held items are depth-lifted through the wrapping buffer source (the
        // skin's own type passes through), the overlay layers are distance-gated.
        assertEquals(2, count(src, "armorLiftBlocks(cameraDistance), proxy.liftTiers, proxy.culledShells,"),
                tree + ": the armor lift is sized from the CAMERA distance (port-review fold h)");
        assertEquals(2, count(src, "position.z - cameraPosition.z, proxy.bodyAxis(),"),
                tree + ": both proxy draws must hand the body's axis to the lifting buffer source");
        assertEquals(2, count(src, "proxy.wingsType, proxy.wingsBehind(position, cameraPosition),"),
                tree + ": both proxy draws must hand over the wings' render type and side");
        // A rider in a boat that is not lifted (anyone not in full armor): below the boat's rim
        // nothing of the rider is lifted, or leg armor is drawn in front of the hull that hides
        // it (row F3 of the 2026-12-14 pictures, from about 230 blocks). Only the seated draw
        // asks; a boat that is lifted with its riders keeps the pictured path.
        assertTrue(count(src, "seatedRim(proxy, wireVehicle, cameraPosition, armorLiftBlocks(cameraDistance))), light);") == 1
                        && count(src, "proxy.wingsBehind(position, cameraPosition), Float.NEGATIVE_INFINITY), light);") == 1
                        && src.contains("if (vehicle == null || wireVehicle == null || vehicle instanceof net.minecraft.world.entity.LivingEntity) {")
                        && src.contains("if (mountLiftBlocks(lift, wireVehicle.typeIdentity(), vehicle, proxy) > 0.0f) return Float.NEGATIVE_INFINITY;")
                        && src.contains("return (float) (vehicle.getY() + vehicle.getBbHeight() - cameraPosition.y);")
                        && src.contains("return below == Float.NEGATIVE_INFINITY ? consumer : consumer.leavingBelow(below);")
                        && src.contains("if (y < below) {")
                        && src.contains("java.util.Collections.emptyMap(), 0.0, 0.0, 0.0, null, null, false, Float.NEGATIVE_INFINITY, true);"),
                tree + ": below the rim of an unlifted vehicle nothing of its rider is lifted");
        assertEquals(2, count(src, "new LiftedBufferSource(bufferSource, skinRenderType(dispatcher, proxy),"),
                tree + ": both proxy draws must go through the lifting buffer source");
        assertTrue(src.contains("if (type == skinType) return delegate.getBuffer(type);")
                        && src.contains("Math.clamp(distance * distance * 6e-6, 0.02, 4.0)")
                        && src.contains("OVERLAY_MAX_DISTANCE_BLOCKS = 80.0")
                        && src.contains("(byte) (elytra ? 0x7F : 0x7E)"),
                tree + ": the skin buffer is never lifted, the lift is distance-scaled, overlays are gated");
        // Fold (e2): the lift is TIERED per render type from the proxy's own equipment — inner
        // armor model lowest, outer armor + trims + glint above, everything else above that.
        assertTrue(src.contains("refreshLiftTiers();")
                        && src.contains("int tier = tiers.getOrDefault(type, 2);")
                        && src.contains("lift * (1.0f + 0.8f * tier)")
                        && src.contains("boolean inner = slot == EquipmentSlot.LEGS;")
                        && src.contains("liftTiers.put(RenderType.armorCutoutNoCull(layer.texture(inner)), inner ? 0 : 1);"),
                tree + ": overlapping armor pieces must sit on different lift tiers");
        // A lifted shell is drawn without its far side (2026-12-13: a far player in a helmet
        // had no face from about 220 blocks out, because the helmet's far wall was pulled in
        // front of it). The twin is the same texture with face culling.
        assertTrue(src.contains("culledShells.put(RenderType.armorCutoutNoCull(layer.texture(inner)),")
                        && src.contains("RenderType.entityCutout(layer.texture(inner)));")
                        && src.contains("VertexConsumer buffer = delegate.getBuffer(farSideCulled(culledShells, type));")
                        && src.contains("return culledShells.getOrDefault(requested, requested);")
                        && src.contains("culledShells.clear();"),
                tree + ": a lifted armor shell must be drawn with back faces culled");
        // Wings and held things are no shells: every corner of what is not armor is lifted only
        // on the camera's side of the body's axis and drawn a step further behind it; a mount
        // is lifted as far as its rider's leggings; a boat's rider sits along the boat
        // (2026-12-13, the far-player visual pass: wings covered a far player who faced the
        // camera, a block held behind the body was drawn across it, leg armor showed through
        // the side of a boat, and a rider who looked aside sat twisted in the boat). The
        // arithmetic is FarPlayerDepthOrder, with its own test.
        assertTrue(src.contains("return rimmed(tier == 2 && axisDirection != null")
                        && src.contains("? new LiftingConsumer(buffer, nearer, lift, axisX, axisY, axisZ, axisDirection)")
                        && src.contains(": new LiftingConsumer(buffer, nearer));")
                        && src.contains("boolean further = everyCornerFurther || (axisDirection != null")
                        && src.contains("&& FarPlayerDepthOrder.behindAxis(x, y, z, axisX, axisY, axisZ,")
                        && src.contains("axisDirection[0], axisDirection[1], axisDirection[2], 0.0));")
                        && src.contains("float f = FarPlayerDepthOrder.scale(length, step, true);")
                        // Wings as a whole, by where the back faces.
                        && src.contains("if (type == wingsType) {")
                        && src.contains("return rimmed(wingsBehind ? LiftingConsumer.further(buffer, lift) : new LiftingConsumer(buffer, nearer));")
                        && src.contains("ResourceLocation wings = skin.elytraTexture() != null ? skin.elytraTexture()")
                        && src.contains(": skin.capeTexture() != null ? skin.capeTexture() : PLAIN_WINGS;")
                        && src.contains("wingsType = RenderType.armorCutoutNoCull(wings);")
                        && src.contains("double[] back = FarPlayerDepthOrder.backDirection(this.yBodyRot, tipped);")
                        && src.contains("return !FarPlayerDepthOrder.facesCamera(back[0], back[1], back[2],")
                        && src.contains("return FarPlayerDepthOrder.glideAxis(this.yBodyRot, this.getXRot(), ticks * ticks / 100.0f);")
                        && src.contains("return this.getPose() == Pose.SWIMMING ? null : UPRIGHT;"),
                tree + ": what is not armor must go behind the body where it is behind the body's axis");
        assertTrue(src.contains("mountLift > 0.0f ? LiftedBufferSource.uniform(bufferSource, mountLift) : bufferSource,")
                        && src.contains("float mountLift = mountLiftBlocks(armorLiftBlocks(Math.sqrt(mx * mx + my * my + mz * mz)),")
                        && src.contains("wireVehicle.typeIdentity(), mount.entity, proxy);")
                        && src.contains("if (!mountType.startsWith(\"minecraft:\")) return 0.0f;")
                        && src.contains("if (uniform) return new LiftingConsumer(delegate.getBuffer(type), lift);")
                        && src.contains("return FarPlayerDepthOrder.mountLiftBlocks(lift, lift * (1.0f + 0.8f * 1),")
                        && src.contains("!(mount instanceof net.minecraft.world.entity.LivingEntity), everyRiderInFullArmor);")
                        && src.contains("boolean everyRiderInFullArmor = rider.inFullArmor();")
                        && src.contains("everyRiderInFullArmor &= passenger instanceof Proxy other && other.inFullArmor();")
                        && src.contains("return armored(EquipmentSlot.HEAD) && armored(EquipmentSlot.CHEST)")
                        && src.contains("&& armored(EquipmentSlot.LEGS) && armored(EquipmentSlot.FEET);")
                        && src.contains("return this.getItemBySlot(slot).getItem() instanceof ArmorItem armor && armor.getEquipmentSlot() == slot;"),
                tree + ": a mount is lifted only under riders in full armor: as far as leggings under them, as outer armor around them");
        assertTrue(count(src, "seatInBoat(proxy, mount.entity);") == 2
                        && src.contains("if (!(vehicle instanceof Boat) || proxy.getVehicle() != vehicle) return;")
                        && src.contains("float head = FarPlayerDepthOrder.boatHeadYaw(body, proxy.getYHeadRot());"),
                tree + ": a boat's rider sits along the boat, every rider of it");
        // Fold (D1): the pass runs above a sentinel pose and every containment restores to it.
        assertTrue(src.contains("passMark = poseStack == null ? null : markPose(poseStack);")
                        && src.contains("if (passMark != null) unwindPose(poseStack, passMark);")
                        && src.contains("restorePose(poseStack, passMark);"),
                tree + ": the pose-stack sentinel must guard the whole pass and its containments");
    }

    private static int count(String src, String needle) {
        int n = 0;
        for (int i = src.indexOf(needle); i >= 0; i = src.indexOf(needle, i + needle.length())) n++;
        return n;
    }
}
