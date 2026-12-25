package xaero.hud.minimap.player.tracker.system;

import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/** Tier-1 stub — the Minimap tracked-player reader. */
public interface ITrackedPlayerReader<P> {
    UUID getId(P player);

    double getX(P player);

    double getY(P player);

    double getZ(P player);

    ResourceKey<Level> getDimension(P player);
}
