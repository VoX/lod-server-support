package dev.vox.lss.common.processing;

import dev.vox.lss.common.PositionUtil;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A late probe the owning thread had no time for is handed back, not retired: the same
 * attempt is claimed again on a later tick. A completion without a body still retires it.
 */
class LateProbeReleaseTest {

    private static final class State extends AbstractPlayerRequestState<Object> {
        State() {
            super(UUID.randomUUID(), 4, 4);
        }

        @Override
        public String getPlayerName() {
            return "late-probe-release-test";
        }
    }

    private static State stateWithOneAdmittedRead(long position) {
        var state = new State();
        state.requireProbeHandoff();
        state.updatePlayerChunk(0, 0);
        state.updateLateProbeRange(32);
        state.noteLateProbeDiskSubmission(position, 7);
        return state;
    }

    @Test
    void aReleasedClaimIsClaimedAgain() {
        long position = PositionUtil.packPosition(3, 4);
        var state = stateWithOneAdmittedRead(position);

        var first = state.claimLateProbes(8);
        assertEquals(1, first.length);
        assertEquals(0, state.claimLateProbes(8).length, "a claimed attempt is not handed out twice");

        state.releaseLateProbe(first[0]);

        var second = state.claimLateProbes(8);
        assertEquals(1, second.length, "the released attempt is available again");
        assertEquals(first[0], second[0], "and it is the same attempt");
    }

    @Test
    void aCompletionWithoutABodyStillRetiresTheAttempt() {
        long position = PositionUtil.packPosition(3, 4);
        var state = stateWithOneAdmittedRead(position);

        var claimed = state.claimLateProbes(8);
        state.completeLateProbe(claimed[0], null);
        state.releaseLateProbe(claimed[0]);

        assertEquals(0, state.claimLateProbes(8).length,
                "a release after the attempt was retired brings nothing back");
    }

    @Test
    void aReleaseDoesNotTakeBackAPublishedBody() {
        long position = PositionUtil.packPosition(3, 4);
        var state = stateWithOneAdmittedRead(position);

        var claimed = state.claimLateProbes(8);
        state.completeLateProbe(claimed[0], new LoadedColumnData(3, 4, new byte[]{1, 2, 3}, 3));
        state.releaseLateProbe(claimed[0]);

        assertEquals(0, state.claimLateProbes(8).length,
                "an attempt that already has its body is not probed a second time");
    }
}
