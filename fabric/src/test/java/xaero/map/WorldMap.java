package xaero.map;

import xaero.lib.common.config.channel.ConfigChannel;

/** Tier-1 stub — the optional crash/settings surface (plan §16). */
public class WorldMap {
    public static CrashHandler crashHandler = new CrashHandler();
    /** The far-player markers' World Map half (far players on maps plan §1). */
    public static xaero.map.radar.tracker.system.PlayerTrackerSystemManager playerTrackerSystemManager =
            new xaero.map.radar.tracker.system.PlayerTrackerSystemManager();
    public static WorldMap INSTANCE = new WorldMap();
    public final ConfigChannel configs = new ConfigChannel();

    public ConfigChannel getConfigs() { return this.configs; }
}
