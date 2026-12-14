package dev.vox.lss.common.processing;

/**
 * Where a tick's pass over the players starts.
 *
 * <p>The players are walked in a stable order, from a start that moves on each tick. While only
 * the count caps could end a pass early, moving on by one player was enough. The time allowance
 * ({@link ProbeBudget}) is different: every player on the thread shares it, and the first player
 * who has loaded chunks to serialize can take all of a tick's. A start that moves by one then
 * favours whoever comes first of two neighbours in the order: of a hundred players, ninety-nine
 * starts put the same one of the two in front, tick after tick, until that player is done.
 *
 * <p>So when a pass runs out of time, the next one starts where that left off: after the player
 * who took the last of it, or at the first player who got none when the one before took exactly
 * what there was. The players with something to serialize then take turns. A pass that does
 * not run out of time moves the start on by one, as before. Used on the thread that walks the
 * players only.
 */
public final class ProbeRotation {
    private int next;
    private boolean settled;

    /** The index, among {@code playerCount} players, at which this tick's pass starts. */
    public int start(int playerCount) {
        int start = playerCount <= 0 ? 0 : Math.floorMod(this.next, playerCount);
        this.next = start + 1;
        this.settled = false;
        return start;
    }

    /** The pass left loaded chunks unserialized for want of time at the player with this
     *  index. {@code servedSome}: that player's pass serialized something first (it had its
     *  turn and the next pass starts after it); otherwise it got nothing, and goes first.
     *  Only the first such player of a pass counts: everyone after it found no time either. */
    public void outOfTimeAt(int index, boolean servedSome) {
        if (this.settled) return;
        this.next = servedSome ? index + 1 : index;
        this.settled = true;
    }
}
