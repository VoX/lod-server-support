package dev.vox.lss.paper;

import dev.vox.lss.common.processing.AbstractPlayerRequestState;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-player state tracking for the Paper plugin. Adapted from Fabric's PlayerRequestState
 * with QueuedPayload holding encoded byte[] + channel name instead of CustomPacketPayload.
 */
public class PaperPlayerRequestState extends AbstractPlayerRequestState<byte[]> {
    private volatile ServerPlayer player;
    private ResourceKey<Level> lastDimension;

    public PaperPlayerRequestState(ServerPlayer player, int syncConcurrency, int genConcurrency) {
        super(player.getUUID(), syncConcurrency, genConcurrency);
        this.player = player;
        this.lastDimension = player.level().dimension();
    }

    public void updatePlayer(ServerPlayer newPlayer) {
        this.player = newPlayer;
    }

    public ServerPlayer getPlayer() { return this.player; }

    /** One scheduled region probe task. Compared by identity. */
    static final class RegionProbeTicket {
    }

    // The player's newest region probe task. The pump schedules one per tick whether or
    // not the region has run the last one, so a region that falls behind collects them;
    // only the newest does any work when the region gets to them. Without this every
    // queued task serialized the same columns again, and one slow tick fed the next.
    private final AtomicReference<RegionProbeTicket> newestRegionProbe = new AtomicReference<>();

    /** Pump only, right before the task is handed to the scheduler. */
    RegionProbeTicket newRegionProbe() {
        var ticket = new RegionProbeTicket();
        this.newestRegionProbe.set(ticket);
        return ticket;
    }

    /** Region thread. False once the pump has scheduled a newer task for this player. */
    boolean isNewestRegionProbe(RegionProbeTicket ticket) {
        return this.newestRegionProbe.get() == ticket;
    }

    @Override
    public String getPlayerName() { return this.player.getName().getString(); }
    public ResourceKey<Level> getLastDimension() { return this.lastDimension; }

    public boolean checkDimensionChange() {
        var currentDim = this.player.level().dimension();
        if (!currentDim.equals(this.lastDimension)) {
            this.lastDimension = currentDim;
            return true;
        }
        return false;
    }
}
