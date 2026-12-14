package dev.vox.lss.common.processing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The time allowance is one per thread and the first player with loaded chunks to serialize can
 * spend all of it, so who is first has to change in a way that is fair to the players who are
 * waiting, wherever they stand in the order.
 */
class ProbeRotationTest {

    /** One tick: the players are walked from the rotation's start, and the first who wants time
     *  takes the tick's whole allowance. {@code more[i]}: player i has more to serialize than
     *  one tick allows (so it is the one the pass ran out at). Returns who was served, or -1. */
    private static int tick(ProbeRotation rotation, boolean[] wantsTime, boolean[] more) {
        int n = wantsTime.length;
        int start = rotation.start(n);
        int served = -1;
        for (int i = 0; i < n; i++) {
            int index = (start + i) % n;
            if (!wantsTime[index]) continue;
            if (served < 0) {
                served = index;                                         // took the allowance
                if (more[index]) rotation.outOfTimeAt(index, true);     // and left some of its own
            } else {
                rotation.outOfTimeAt(index, false);                     // found none left
            }
        }
        return served;
    }

    private static int tick(ProbeRotation rotation, boolean[] wantsTime) {
        return tick(rotation, wantsTime, wantsTime);
    }

    @Test
    void twoNeighboursWhoBothWantTheTimeTakeTurns() {
        var rotation = new ProbeRotation();
        var wants = new boolean[100];
        wants[41] = true;
        wants[42] = true;
        int[] turns = new int[100];
        for (int t = 0; t < 1000; t++) turns[tick(rotation, wants)]++;
        // A start that only moves on by one gives 990 of these to player 41.
        assertEquals(500, turns[41]);
        assertEquals(500, turns[42]);
    }

    @Test
    void everyPlayerWhoWantsTheTimeGetsATurnInOrder() {
        var rotation = new ProbeRotation();
        var wants = new boolean[10];
        wants[1] = wants[2] = wants[7] = true;
        var order = new int[6];
        for (int t = 0; t < 6; t++) order[t] = tick(rotation, wants);
        assertArrayEquals(new int[]{1, 2, 7, 1, 2, 7}, order);
    }

    /** A player whose chunks take exactly what a tick has leaves nothing of its own behind; the
     *  player after it is the one who found no time, and goes first in the next pass. Moving
     *  the start past the player who was left out would serve the same one every tick. */
    @Test
    void aPlayerWhoGotNothingGoesFirstInTheNextPass() {
        var rotation = new ProbeRotation();
        var wants = new boolean[10];
        wants[3] = wants[4] = true;
        var noLeftovers = new boolean[10];
        var order = new int[4];
        for (int t = 0; t < 4; t++) order[t] = tick(rotation, wants, noLeftovers);
        assertArrayEquals(new int[]{3, 4, 3, 4}, order);
    }

    @Test
    void aPassThatDoesNotRunOutOfTimeMovesTheStartOnByOne() {
        var rotation = new ProbeRotation();
        assertEquals(0, rotation.start(3));
        assertEquals(1, rotation.start(3));
        assertEquals(2, rotation.start(3));
        assertEquals(0, rotation.start(3), "and around");
        assertEquals(0, new ProbeRotation().start(0), "no players");
    }

    @Test
    void onlyTheFirstPlayerLeftWithoutTimeMovesTheStart() {
        var rotation = new ProbeRotation();
        rotation.start(8);
        rotation.outOfTimeAt(3, true);
        rotation.outOfTimeAt(6, false);
        assertEquals(4, rotation.start(8), "the pass ran out at player 3; 6 only found the same");
    }

    @Test
    void aPlayerCountThatShrinksKeepsTheStartInRange() {
        var rotation = new ProbeRotation();
        rotation.start(8);
        rotation.outOfTimeAt(7, true);
        assertEquals(0, rotation.start(8));
        rotation.outOfTimeAt(6, true);
        assertEquals(1, rotation.start(3), "7 among 3 players");
    }
}
