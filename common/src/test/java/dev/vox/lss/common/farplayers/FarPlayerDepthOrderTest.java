package dev.vox.lss.common.farplayers;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The depth order of what a far player wears and holds. The scenes are the ones the far-player
 * visual pass of 2026-12-13 photographed: a player 230 blocks north of the camera (at -Z), seen
 * from the front, the back and both sides.
 */
class FarPlayerDepthOrderTest {
    /** The body's axis: 230 blocks from the camera, straight along -Z. */
    private static final double AXIS_X = 0.0, AXIS_Z = -230.0;
    /** A hanging arm holds its item this far to the side of the axis and this far in front of the body. */
    private static final double HAND_SIDE = 0.3125, HAND_FRONT = 0.125;

    /** A thing at hand height beside an upright body, judged as one object (a shell on the axis is never behind). */
    private static boolean behind(double x, double z) {
        return FarPlayerDepthOrder.behindAxis(x, 0.75, z, AXIS_X, 0.0, AXIS_Z, 0.0, 1.0, 0.0,
                FarPlayerDepthOrder.ON_AXIS_BLOCKS);
    }

    /** Where one corner is against an upright body: in front (-1), within (0) or behind (1). */
    private static int corner(double x, double y, double z) {
        return FarPlayerDepthOrder.cornerSide(x, y, z, AXIS_X, 0.0, AXIS_Z, 0.0, 1.0, 0.0);
    }

    /** One corner of a model beside or around an upright body, judged by its distance alone:
     *  how the 1.21.1 renderer, which sees corners and not things, asks. */
    private static boolean cornerBehind(double x, double y, double z) {
        return FarPlayerDepthOrder.behindAxis(x, y, z, AXIS_X, 0.0, AXIS_Z, 0.0, 1.0, 0.0, 0.0);
    }

    @Test
    void anItemInTheHandOfAPlayerWhoFacesTheCameraIsInFront() {
        // Facing the camera (+Z): the hand is an eighth of a block nearer than the axis.
        assertFalse(behind(AXIS_X + HAND_SIDE, AXIS_Z + HAND_FRONT));
        assertFalse(behind(AXIS_X - HAND_SIDE, AXIS_Z + HAND_FRONT));
    }

    @Test
    void anItemInTheHandOfAPlayerWhoFacesAwayIsBehind() {
        assertTrue(behind(AXIS_X + HAND_SIDE, AXIS_Z - HAND_FRONT));
        assertTrue(behind(AXIS_X - HAND_SIDE, AXIS_Z - HAND_FRONT));
    }

    @Test
    void seenFromTheSideTheNearHandIsInFrontAndTheFarHandBehind() {
        // The player faces +X: one hand is toward the camera, the other away from it.
        assertFalse(behind(AXIS_X + HAND_FRONT, AXIS_Z + HAND_SIDE));
        assertTrue(behind(AXIS_X + HAND_FRONT, AXIS_Z - HAND_SIDE));
    }

    @Test
    void aShieldHeldOutInFrontOfAPlayerWhoFacesAwayIsBehind() {
        assertTrue(behind(AXIS_X, AXIS_Z - 0.45));
    }

    @Test
    void whatIsOnTheAxisIsNeverBehind() {
        // A thing worn on the head is submitted on the axis, give or take: it is a shell.
        assertFalse(behind(AXIS_X, AXIS_Z));
        assertFalse(behind(AXIS_X + 0.1, AXIS_Z - 0.15));
        assertFalse(behind(AXIS_X, AXIS_Z - FarPlayerDepthOrder.ON_AXIS_BLOCKS + 0.001));
        assertTrue(behind(AXIS_X, AXIS_Z - FarPlayerDepthOrder.ON_AXIS_BLOCKS - 0.001));
    }

    @Test
    void aHandLevelWithTheAxisIsNotBehind() {
        // Straight to the side of the axis: further by a ten-thousandth of a block, under the margin.
        assertFalse(behind(AXIS_X + HAND_SIDE, AXIS_Z));
        assertFalse(behind(AXIS_X + HAND_SIDE, AXIS_Z - FarPlayerDepthOrder.BEHIND_MARGIN_BLOCKS + 0.01));
        assertTrue(behind(AXIS_X + HAND_SIDE, AXIS_Z - FarPlayerDepthOrder.BEHIND_MARGIN_BLOCKS - 0.01));
    }

    @Test
    void theDistanceIsMeasuredFromTheCameraWhereverThePlayerStands() {
        // The same player, now to the camera's east and a little south: the far hand is the eastern one.
        double ax = 300.0, az = 40.0;
        assertTrue(FarPlayerDepthOrder.behindAxis(ax + 0.3, 0.75, az + 0.04, ax, 0.0, az, 0.0, 1.0, 0.0, 0.2));
        assertFalse(FarPlayerDepthOrder.behindAxis(ax - 0.3, 0.75, az - 0.04, ax, 0.0, az, 0.0, 1.0, 0.0, 0.2));
    }

    @Test
    void heightAlongAnUprightBodyDoesNotDecide() {
        // A camera 100 blocks above the player's feet: the head is nearer than the feet by far more
        // than the margin, and still a hand in front is in front and a hand behind is behind.
        double cameraUp = -100.0;
        for (double height : new double[] {0.0, 0.75, 1.8}) {
            assertFalse(FarPlayerDepthOrder.behindAxis(HAND_SIDE, cameraUp + height, AXIS_Z + 0.2,
                    AXIS_X, cameraUp, AXIS_Z, 0.0, 1.0, 0.0, 0.2), "in front at height " + height);
            assertTrue(FarPlayerDepthOrder.behindAxis(HAND_SIDE, cameraUp + height, AXIS_Z - 0.2,
                    AXIS_X, cameraUp, AXIS_Z, 0.0, 1.0, 0.0, 0.2), "behind at height " + height);
        }
    }

    @Test
    void theCornersOfAShellAroundTheHeadSplitIntoANearAndAFarHalf() {
        // A carved pumpkin: 0.3 blocks to every side of the axis. Judged corner by corner, the
        // half toward the camera goes nearer and the half away from it further, which is what a
        // shell needs: its near walls in front of the head, its far walls behind it.
        assertFalse(cornerBehind(AXIS_X - 0.3, 1.9, AXIS_Z + 0.3));
        assertFalse(cornerBehind(AXIS_X + 0.3, 1.5, AXIS_Z + 0.3));
        assertTrue(cornerBehind(AXIS_X - 0.3, 1.9, AXIS_Z - 0.3));
        assertTrue(cornerBehind(AXIS_X + 0.3, 1.5, AXIS_Z - 0.3));
    }

    @Test
    void wingCornersBehindAPlayerWhoFacesTheCameraAreBehindRightUpToTheSpine() {
        // Wings hang an eighth of a block and more behind the back, from the spine outward. With
        // a shell radius the corners at the spine would count as on the body and be drawn
        // nearer: a strip of wing down the middle of the chest. Corners are judged without one.
        assertTrue(cornerBehind(AXIS_X, 1.4, AXIS_Z - 0.19));
        assertTrue(cornerBehind(AXIS_X + 0.6, 0.6, AXIS_Z - 0.25));
        // And the same wings, the player now with the back to the camera: all nearer.
        assertFalse(cornerBehind(AXIS_X, 1.4, AXIS_Z + 0.19));
        assertFalse(cornerBehind(AXIS_X + 0.6, 0.6, AXIS_Z + 0.25));
    }

    @Test
    void aGliderLiesAlongItsLineOfSight() {
        // Full flight, level: the body points where it faces, whichever way that is.
        assertArrayEquals(new double[] {0.0, 0.0, 1.0}, FarPlayerDepthOrder.glideAxis(0.0f, 0.0f, 1.0f), 1e-9);
        assertArrayEquals(new double[] {-1.0, 0.0, 0.0}, FarPlayerDepthOrder.glideAxis(90.0f, 0.0f, 1.0f), 1e-9);
        // A dive straight down: head first. A climb at 60 degrees: 30 degrees off upright.
        assertArrayEquals(new double[] {0.0, -1.0, 0.0}, FarPlayerDepthOrder.glideAxis(0.0f, 90.0f, 1.0f), 1e-9);
        assertArrayEquals(new double[] {0.0, Math.cos(Math.toRadians(30)), 0.5},
                FarPlayerDepthOrder.glideAxis(0.0f, -60.0f, 1.0f), 1e-9);
        // Not yet tipped: upright. Halfway: halfway. Past the end: the end.
        assertArrayEquals(new double[] {0.0, 1.0, 0.0}, FarPlayerDepthOrder.glideAxis(40.0f, 20.0f, 0.0f), 1e-9);
        assertArrayEquals(new double[] {0.0, Math.cos(Math.toRadians(45)), Math.sin(Math.toRadians(45))},
                FarPlayerDepthOrder.glideAxis(0.0f, 0.0f, 0.5f), 1e-9);
        assertArrayEquals(FarPlayerDepthOrder.glideAxis(10.0f, 5.0f, 1.0f), FarPlayerDepthOrder.glideAxis(10.0f, 5.0f, 7.0f), 1e-9);
        for (float yaw : new float[] {0.0f, 45.0f, 200.0f}) {
            for (float pitch : new float[] {-60.0f, -10.0f, 30.0f, 80.0f}) {
                double[] d = FarPlayerDepthOrder.glideAxis(yaw, pitch, 1.0f);
                double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
                // The game's own line of sight for that yaw and pitch.
                assertArrayEquals(new double[] {-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p)},
                        d, 1e-9, "yaw " + yaw + " pitch " + pitch);
            }
        }
    }

    @Test
    void aGlidersWingsAreBehindItSeenFromBelowAndInFrontSeenFromAbove() {
        // A glider in level flight across the view (heading -X), 230 blocks out. Its back is up,
        // so the wings are a little above the body's axis.
        double[] d = FarPlayerDepthOrder.glideAxis(90.0f, 0.0f, 1.0f);
        for (double along : new double[] {0.3, 1.0, 1.6}) {
            // The camera 80 blocks below the glider: the wings are on the far side.
            assertTrue(FarPlayerDepthOrder.behindAxis(-along, 80.0 + 0.2, AXIS_Z, 0.0, 80.0, AXIS_Z, d[0], d[1], d[2], 0.0),
                    "from below, " + along + " along the body");
            // The camera 80 blocks above it: the wings are on the near side.
            assertFalse(FarPlayerDepthOrder.behindAxis(-along, -80.0 + 0.2, AXIS_Z, 0.0, -80.0, AXIS_Z, d[0], d[1], d[2], 0.0),
                    "from above, " + along + " along the body");
        }
    }

    @Test
    void aGlidersHeadIsNotBehindItForBeingFurtherAlongTheBody() {
        // A glider flying straight away from the camera: its head is 1.5 blocks further than its
        // feet. Something around the head is still judged against the head's own place on the
        // axis: the side toward the camera is nearer, the side away from it further.
        double[] d = FarPlayerDepthOrder.glideAxis(180.0f, 0.0f, 1.0f);
        assertArrayEquals(new double[] {0.0, 0.0, -1.0}, d, 1e-9);
        double headZ = AXIS_Z - 1.5;
        // Seen from straight behind, a point above the head and one below it are as far as the axis.
        assertFalse(FarPlayerDepthOrder.behindAxis(0.0, 0.3, headZ, 0.0, 0.0, AXIS_Z, d[0], d[1], d[2], 0.0));
        assertFalse(FarPlayerDepthOrder.behindAxis(0.0, -0.3, headZ, 0.0, 0.0, AXIS_Z, d[0], d[1], d[2], 0.0));
        // Seen from the glider's left and below, the upper side is the far one.
        assertTrue(FarPlayerDepthOrder.behindAxis(200.0, 100.0 + 0.3, headZ, 200.0, 100.0, AXIS_Z, d[0], d[1], d[2], 0.0));
        assertFalse(FarPlayerDepthOrder.behindAxis(200.0, 100.0 - 0.3, headZ, 200.0, 100.0, AXIS_Z, d[0], d[1], d[2], 0.0));
    }

    @Test
    void aCornerIsInFrontOfTheBodyWithinItOrBehindIt() {
        // Facing the camera. A sword's point, half a block in front: in front. Its grip in the
        // fist, an eighth of a block in front of the axis and so level with the chest's skin:
        // within the body. Its pommel, behind the hand: behind.
        assertEquals(-1, corner(AXIS_X + HAND_SIDE, 0.9, AXIS_Z + 0.5));
        assertEquals(0, corner(AXIS_X + HAND_SIDE, 0.75, AXIS_Z + 0.1));
        assertEquals(0, corner(AXIS_X + HAND_SIDE, 0.75, AXIS_Z));
        assertEquals(1, corner(AXIS_X + HAND_SIDE, 0.7, AXIS_Z - 0.2));
        // The edges: nearer by more than half the body's depth, further by more than the margin.
        assertEquals(0, corner(AXIS_X, 1.0, AXIS_Z + FarPlayerDepthOrder.BODY_HALF_DEPTH_BLOCKS - 0.001));
        assertEquals(-1, corner(AXIS_X, 1.0, AXIS_Z + FarPlayerDepthOrder.BODY_HALF_DEPTH_BLOCKS + 0.001));
        assertEquals(0, corner(AXIS_X, 1.0, AXIS_Z - FarPlayerDepthOrder.BEHIND_MARGIN_BLOCKS + 0.001));
        assertEquals(1, corner(AXIS_X, 1.0, AXIS_Z - FarPlayerDepthOrder.BEHIND_MARGIN_BLOCKS - 0.001));
    }

    @Test
    void aShieldsGripSeenFromBehindIsWithinTheBodyAndItsPlateBehind() {
        // The player faces away. The grip is in the fist, the plate a quarter block beyond it.
        // Seen by the 1.21.1 pictures of 2026-12-14: lifted, the grip lay across the forearm.
        assertEquals(0, corner(AXIS_X - HAND_SIDE, 0.8, AXIS_Z - 0.02));
        assertEquals(1, corner(AXIS_X - HAND_SIDE, 0.8, AXIS_Z - 0.3));
    }

    @Test
    void theBackTurnsUpAsTheBodyTipsForward() {
        // Upright: level, opposite to where the body faces (yaw 0 faces +Z).
        assertArrayEquals(new double[] {0.0, 0.0, -1.0}, FarPlayerDepthOrder.backDirection(0.0f, 0.0f), 1e-9);
        assertArrayEquals(new double[] {1.0, 0.0, 0.0}, FarPlayerDepthOrder.backDirection(90.0f, 0.0f), 1e-9);
        // Level flight: straight up, whichever way the glider heads.
        assertArrayEquals(new double[] {0.0, 1.0, 0.0}, FarPlayerDepthOrder.backDirection(137.0f, 90.0f), 1e-9);
        // A dive straight down (tipped 180): the back faces the way the body faced upright.
        assertArrayEquals(new double[] {0.0, 0.0, 1.0}, FarPlayerDepthOrder.backDirection(0.0f, 180.0f), 1e-9);
        // The back is always square to the body's axis, and both follow the same tip.
        for (float yaw : new float[] {0.0f, 45.0f, 200.0f}) {
            for (float pitch : new float[] {-60.0f, -10.0f, 30.0f, 80.0f}) {
                for (float progress : new float[] {0.0f, 0.3f, 1.0f}) {
                    double[] axis = FarPlayerDepthOrder.glideAxis(yaw, pitch, progress);
                    double[] back = FarPlayerDepthOrder.backDirection(yaw, FarPlayerDepthOrder.tippedDegrees(pitch, progress));
                    assertEquals(0.0, axis[0] * back[0] + axis[1] * back[1] + axis[2] * back[2], 1e-9,
                            "yaw " + yaw + " pitch " + pitch + " progress " + progress);
                    assertEquals(1.0, Math.sqrt(back[0] * back[0] + back[1] * back[1] + back[2] * back[2]), 1e-9);
                }
            }
        }
    }

    @Test
    void aBodyIsTippedByItsProgressOfNinetyDegreesAndItsPitch() {
        assertEquals(0.0f, FarPlayerDepthOrder.tippedDegrees(30.0f, 0.0f));
        assertEquals(90.0f, FarPlayerDepthOrder.tippedDegrees(0.0f, 1.0f));
        assertEquals(120.0f, FarPlayerDepthOrder.tippedDegrees(30.0f, 1.0f));
        assertEquals(60.0f, FarPlayerDepthOrder.tippedDegrees(30.0f, 0.5f));
        assertEquals(120.0f, FarPlayerDepthOrder.tippedDegrees(30.0f, 4.0f), "past the end is the end");
        assertEquals(0.0f, FarPlayerDepthOrder.tippedDegrees(30.0f, -1.0f));
    }

    @Test
    void wingsSeenFromHalfInFrontAreBehindThoughTheirNearTipIsNearerThanTheAxis() {
        // The player faces 45 degrees to the camera's side of straight at it. The wing tip on
        // the camera's side is nearer than the body's axis, and a corner-by-corner rule lifts
        // it across the near arm. The back decides for the wings as a whole: it faces away.
        double[] back = FarPlayerDepthOrder.backDirection(45.0f, 0.0f);
        assertFalse(FarPlayerDepthOrder.facesCamera(back[0], back[1], back[2], AXIS_X, 0.0, AXIS_Z));
        double tipX = AXIS_X + 0.6 * Math.cos(Math.toRadians(45)) + 0.15 * back[0];
        double tipZ = AXIS_Z + 0.6 * Math.sin(Math.toRadians(45)) + 0.15 * back[2];
        assertEquals(-1, corner(tipX, 1.0, tipZ), "premise: this corner alone would be lifted");
    }

    @Test
    void aSurfaceFacesTheCameraWhenItIsTurnedTowardTheOrigin() {
        assertTrue(FarPlayerDepthOrder.facesCamera(0.0, 0.0, 1.0, AXIS_X, 0.0, AXIS_Z));
        assertFalse(FarPlayerDepthOrder.facesCamera(0.0, 0.0, -1.0, AXIS_X, 0.0, AXIS_Z));
        assertFalse(FarPlayerDepthOrder.facesCamera(1.0, 0.0, 0.0, AXIS_X, 0.0, AXIS_Z), "edge-on is not toward");
        // A back turned up, seen from above and from below.
        assertTrue(FarPlayerDepthOrder.facesCamera(0.0, 1.0, 0.0, 0.0, -60.0, AXIS_Z));
        assertFalse(FarPlayerDepthOrder.facesCamera(0.0, 1.0, 0.0, 0.0, 60.0, AXIS_Z));
    }

    @Test
    void aPullScalesTowardTheCameraAndAPushAwayFromIt() {
        assertEquals(229.0f / 230.0f, FarPlayerDepthOrder.scale(230.0, 1.0f, false), 1e-7f);
        assertEquals(231.0f / 230.0f, FarPlayerDepthOrder.scale(230.0, 1.0f, true), 1e-7f);
        assertEquals(1.0f, FarPlayerDepthOrder.scale(230.0, 0.0f, false), "nothing to move");
        assertEquals(1.0f, FarPlayerDepthOrder.scale(230.0, -1.0f, true), "a negative amount moves nothing");
        assertEquals(1.0f, FarPlayerDepthOrder.scale(0.0, 1.0f, false), "at the camera there is nothing to scale");
        assertEquals(1.0f, FarPlayerDepthOrder.scale(Double.NaN, 1.0f, true));
    }

    @Test
    void aPullNeverReachesTheCameraAndAPushIsBounded() {
        assertEquals(0.5f, FarPlayerDepthOrder.scale(4.0, 3.9f, false));
        assertEquals(0.5f, FarPlayerDepthOrder.scale(2.0, 50.0f, false));
        assertEquals(1.5f, FarPlayerDepthOrder.scale(2.0, 50.0f, true));
    }

    /** Leggings 0.3174 blocks and outer armor 0.5713: the lifts at 230 blocks. */
    private static float mountLift(boolean aroundTheRider, boolean everyRiderInFullArmor) {
        return FarPlayerDepthOrder.mountLiftBlocks(0.3174f, 0.5713f, aroundTheRider, everyRiderInFullArmor);
    }

    @Test
    void aMountTheRidersSitOnGoesAsFarAsLeggings() {
        assertEquals(0.3174f, mountLift(false, true), "the near leg must stay in front of a horse");
    }

    @Test
    void aVehicleTheRidersSitInGoesAsFarAsOuterArmor() {
        assertEquals(0.5713f, mountLift(true, true), "boots in a boat must stay behind its side");
    }

    @Test
    void aMountStaysPutUnderARiderWithBareSkin() {
        // Skin is never lifted: a lifted mount would cover it.
        assertEquals(0.0f, mountLift(false, false));
        assertEquals(0.0f, mountLift(true, false));
    }

    @Test
    void aMountIsNeverMovedTheOtherWay() {
        assertEquals(0.0f, FarPlayerDepthOrder.mountLiftBlocks(-1.0f, -2.0f, false, true));
        assertEquals(0.0f, FarPlayerDepthOrder.mountLiftBlocks(-1.0f, -2.0f, true, true));
    }

    @Test
    void aBoatRidersHeadFollowsTheLookToAHundredAndFiveDegrees() {
        assertEquals(30.0f, FarPlayerDepthOrder.boatHeadYaw(0.0f, 30.0f));
        assertEquals(105.0f, FarPlayerDepthOrder.boatHeadYaw(0.0f, 170.0f));
        assertEquals(-105.0f, FarPlayerDepthOrder.boatHeadYaw(0.0f, -170.0f));
        // Across the wrap: a boat at 170 and a look at -170 are 20 degrees apart.
        assertEquals(190.0f, FarPlayerDepthOrder.boatHeadYaw(170.0f, -170.0f));
        assertEquals(-190.0f, FarPlayerDepthOrder.boatHeadYaw(-170.0f, 170.0f));
        assertEquals(90.0f, FarPlayerDepthOrder.boatHeadYaw(90.0f, 90.0f + 720.0f));
    }

    @Test
    void anglesWrapIntoHalfTurns() {
        assertEquals(-180.0f, FarPlayerDepthOrder.wrapDegrees(180.0f));
        assertEquals(-180.0f, FarPlayerDepthOrder.wrapDegrees(-180.0f));
        assertEquals(179.0f, FarPlayerDepthOrder.wrapDegrees(-181.0f));
        assertEquals(-179.0f, FarPlayerDepthOrder.wrapDegrees(181.0f));
        assertEquals(10.0f, FarPlayerDepthOrder.wrapDegrees(370.0f));
    }
}
