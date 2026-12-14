package dev.vox.lss.common.farplayers;

/**
 * Which way the things a far player wears and holds are moved in depth. Plain arithmetic, shared
 * by every renderer; every point is camera-relative (the camera is the origin).
 *
 * <p>Far armor is drawn nearer the camera than it is ("lifted"), because at these distances the
 * depth buffer cannot tell a shell from the skin under it. A shell is always nearer than what it
 * covers, so nearer is always right for a shell. Wings and held things are objects of their own.
 * Drawn nearer like shells, they covered the body from every side: a far player who faced the
 * camera was wings from neck to knee, and a block held on the far side of the body was drawn
 * across it (the far-player visual pass of 2026-12-13). So an object is drawn nearer only when
 * it is on the camera's side of the body, and one step further when it is behind the body.
 *
 * <p>Moving a point along its own line of sight never moves it on the screen. All of this
 * changes what covers what, and nothing else.
 */
public final class FarPlayerDepthOrder {
    private FarPlayerDepthOrder() {}

    /** How much further from the camera than the body's axis a thing must be to be behind the
     *  body. A hand is an eighth of a block in front of the axis at the least, and what it
     *  holds further out still, so seen from behind a held thing is at least that much
     *  further: this is under that, and over rounding. */
    public static final double BEHIND_MARGIN_BLOCKS = 0.05;

    /** Nearer the axis than this, a thing is on the body (a head, a hat) and not beside it. It
     *  is a shell, and a shell goes nearer. A hand is 0.3 blocks from the axis at the least. */
    public static final double ON_AXIS_BLOCKS = 0.2;

    /** Half the depth of an arm, a leg or a chest: a corner nearer than the axis by less than
     *  this is not in front of the body but within it. */
    public static final double BODY_HALF_DEPTH_BLOCKS = 0.125;

    /** The most a boat's rider can look to either side of the boat. */
    public static final float BOAT_LOOK_DEGREES = 105.0f;

    /** The least and the most a point's distance is scaled by: a pull never reaches the camera,
     *  and a push never moves a thing half its distance again. */
    static final double NEAREST_SCALE = 0.5, FURTHEST_SCALE = 1.5;

    /**
     * Whether a point is behind a body: further from the camera than the point of the body's
     * axis it is level with. The axis is the line through {@code a} along the unit direction
     * {@code d}: straight up for a body that stands, sits or sneaks, and {@link #glideAxis} for
     * one that glides.
     *
     * @param shellBlocks a point nearer the axis than this is on the body and never behind
     *                    it: what a renderer passes that judges a whole thing by one point
     *                    (26.x, 1.21.11, with {@link #ON_AXIS_BLOCKS}). 0 judges every point
     *                    by its distance alone: what a renderer passes that judges each
     *                    corner of the geometry (1.21.1), where a shell's near half goes
     *                    nearer and its far half further
     */
    public static boolean behindAxis(double x, double y, double z,
                                     double ax, double ay, double az,
                                     double dx, double dy, double dz, double shellBlocks) {
        double along = (x - ax) * dx + (y - ay) * dy + (z - az) * dz;
        double cx = ax + along * dx, cy = ay + along * dy, cz = az + along * dz;
        if (shellBlocks > 0.0 && length(x - cx, y - cy, z - cz) < shellBlocks) return false;
        return length(x, y, z) - length(cx, cy, cz) > BEHIND_MARGIN_BLOCKS;
    }

    /**
     * Where one corner of a thing is, seen from the camera, against a body: {@code -1} in front
     * of it (nearer than the axis by more than half the body's depth), {@code 1} behind it
     * (further than the axis by more than the margin), {@code 0} within its depth. For a
     * renderer that sees corners and not things: a corner in front is lifted, one behind is
     * drawn a step further, and one within the body's depth stays where it is, where the body
     * itself decides what is seen of it. A shield's grip in a fist is such a corner: lifted, it
     * was drawn across the arm that holds it.
     */
    public static int cornerSide(double x, double y, double z,
                                 double ax, double ay, double az,
                                 double dx, double dy, double dz) {
        double along = (x - ax) * dx + (y - ay) * dy + (z - az) * dz;
        double further = length(x, y, z) - length(ax + along * dx, ay + along * dy, az + along * dz);
        return further > BEHIND_MARGIN_BLOCKS ? 1 : further < -BODY_HALF_DEPTH_BLOCKS ? -1 : 0;
    }

    /**
     * How far the game has tipped a body forward from upright, in degrees: a glider by
     * {@code progress} of (90 degrees and its pitch), so that in full flight it lies along its
     * line of sight.
     *
     * @param pitchDegrees the game's pitch: positive looks down
     * @param progress     0 upright to 1 in full flight (the game: the square of the ticks in
     *                     flight over 100, at most 1)
     */
    public static float tippedDegrees(float pitchDegrees, float progress) {
        return Math.max(0.0f, Math.min(1.0f, progress)) * (90.0f + pitchDegrees);
    }

    /**
     * The direction a gliding body lies along, feet to head, as {@code {x, y, z}}.
     *
     * @param bodyYawDegrees the game's yaw: 0 faces +Z, 90 faces -X
     */
    public static double[] glideAxis(float bodyYawDegrees, float pitchDegrees, float progress) {
        double yaw = Math.toRadians(bodyYawDegrees);
        double tipped = Math.toRadians(tippedDegrees(pitchDegrees, progress));
        double level = Math.sin(tipped);
        return new double[] {-Math.sin(yaw) * level, Math.cos(tipped), Math.cos(yaw) * level};
    }

    /**
     * The direction the back of a body faces, as {@code {x, y, z}}: level and opposite to
     * where it faces when upright, turned up as the body tips forward ({@link #tippedDegrees}).
     * For a renderer that has no pose to read it from.
     */
    public static double[] backDirection(float bodyYawDegrees, float tippedDegrees) {
        double yaw = Math.toRadians(bodyYawDegrees), tipped = Math.toRadians(tippedDegrees);
        double level = Math.cos(tipped);
        return new double[] {Math.sin(yaw) * level, Math.sin(tipped), -Math.cos(yaw) * level};
    }

    /** Whether a surface at {@code p} that faces the direction {@code n} is turned toward the
     *  camera. Wings are on the back: they are in front of the body when the back is. */
    public static boolean facesCamera(double nx, double ny, double nz, double px, double py, double pz) {
        return -(nx * px + ny * py + nz * pz) > 0.0;
    }

    /**
     * What a point's distance from the camera is multiplied by to draw it {@code blocks} nearer,
     * or with {@code further} that much further.
     */
    public static float scale(double cameraDistance, float blocks, boolean further) {
        if (!(cameraDistance > 0.0) || !(blocks > 0.0f)) return 1.0f;
        return further
                ? (float) Math.min(FURTHEST_SCALE, (cameraDistance + blocks) / cameraDistance)
                : (float) Math.max(NEAREST_SCALE, (cameraDistance - blocks) / cameraDistance);
    }

    /**
     * How far a rider's mount is drawn nearer. The rider's armor is, and a mount that was not
     * no longer hid what it really hides: a boat's side the legs in it, a horse the leg behind
     * it. Which armor the mount has to keep up with depends on where the rider is.
     *
     * <p>A mount the rider sits ON (a horse, a pig, a camel: every living one) touches the
     * rider's legs, and the leg on the camera's side must stay in front of it. Leggings are
     * the innermost and least lifted armor, so the mount goes as far as they do and the two
     * keep the order they really have.
     *
     * <p>A vehicle the rider sits IN (a boat, a minecart) has its side in front of the rider
     * from the waist down: of the legs, the boots, the hem of a chestplate. Boots and a
     * chestplate are outer armor and lifted further than leggings, and at the leggings' lift
     * the boots still stood in front of the hull from about 200 blocks. So a hull goes as far
     * as the outer armor. The cost is on the other side: what of the hull is behind the legs
     * (its floor, seen from above) then covers leggings, from about 300 blocks. Legs lost in
     * a boat look like legs in a boat.
     *
     * <p>Only under riders in full armor, every one of them. Skin is never lifted, so a
     * lifted mount covers whatever bare skin is within its lift in front of it: a horse's neck
     * a bare back seen from behind, a boat's far wall a bare chest seen from a little above.
     * Armor showing through a mount is the lesser fault, and the one there was before.
     *
     * @param leggingsLiftBlocks    the lift of leggings at the mount's distance
     * @param outerLiftBlocks       the lift of boots, chestplate and helmet there
     * @param aroundTheRider        whether the riders sit in the mount and not on it
     * @param everyRiderInFullArmor whether each rider wears helmet, chestplate, leggings and boots
     */
    public static float mountLiftBlocks(float leggingsLiftBlocks, float outerLiftBlocks, boolean aroundTheRider,
                                        boolean everyRiderInFullArmor) {
        if (!everyRiderInFullArmor) return 0.0f;
        return Math.max(0.0f, aroundTheRider ? outerLiftBlocks : leggingsLiftBlocks);
    }

    /**
     * Where the head of a boat's rider points. In a boat the game turns the rider's body to the
     * boat and lets the head alone follow the look, to {@link #BOAT_LOOK_DEGREES} each side.
     */
    public static float boatHeadYaw(float boatYawDegrees, float lookYawDegrees) {
        float turned = wrapDegrees(lookYawDegrees - boatYawDegrees);
        return boatYawDegrees + Math.max(-BOAT_LOOK_DEGREES, Math.min(BOAT_LOOK_DEGREES, turned));
    }

    private static double length(double x, double y, double z) {
        return Math.sqrt(x * x + y * y + z * z);
    }

    /** An angle brought into -180 (included) to 180 (excluded). */
    static float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0f;
        if (wrapped >= 180.0f) wrapped -= 360.0f;
        if (wrapped < -180.0f) wrapped += 360.0f;
        return wrapped;
    }
}
