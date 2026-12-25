package dev.vox.lss.networking.client;

import dev.vox.lss.common.farplayers.FarPlayerWire;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Release review 0.26.0 (far players on maps): after this client sends prefs that ask for no far
 * players, the server stops sending without clearing the client's roster. The tracker is cleared
 * and frames still in flight are dropped, so turning markers (or the renderer) back on shows
 * nothing until the full roster that answers the new prefs, not the frozen old positions.
 */
class FarPlayerFrameGateTest {

    private static byte[] fullRoster(int epoch) {
        return FarPlayerWire.encodeRoster(new FarPlayerWire.Roster(epoch, true,
                List.of(new FarPlayerWire.RosterEntry(0, UUID.randomUUID(), "Far")), new int[0]));
    }

    @Test
    void aDisabledSendClearsTheTrackerAndDropsFramesUntilEnabledAgain() {
        try {
            FarPlayerClientSupport.notePrefsSent(true);
            FarPlayerClientSupport.onRosterFrame(fullRoster(1));
            assertEquals(1, FarPlayerClientSupport.tracker().currentEpoch(), "subscribed: frames apply");

            FarPlayerClientSupport.notePrefsSent(false);
            assertEquals(-1, FarPlayerClientSupport.tracker().currentEpoch(), "a disabled send forgets the roster");
            FarPlayerClientSupport.onRosterFrame(fullRoster(2));
            assertEquals(-1, FarPlayerClientSupport.tracker().currentEpoch(),
                    "a frame in flight after the disabled send is dropped");

            FarPlayerClientSupport.notePrefsSent(true);
            assertEquals(-1, FarPlayerClientSupport.tracker().currentEpoch(),
                    "re-enabled: nothing until the answering roster");
            FarPlayerClientSupport.onRosterFrame(fullRoster(3));
            assertEquals(3, FarPlayerClientSupport.tracker().currentEpoch(), "the answering roster applies");
        } finally {
            FarPlayerClientSupport.notePrefsSent(false);
            FarPlayerClientSupport.notePrefsSent(true);
        }
    }
}
