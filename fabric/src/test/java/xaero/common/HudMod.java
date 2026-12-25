package xaero.common;

import xaero.common.minimap.radar.tracker.system.PlayerTrackerSystemManager;
import xaero.hud.minimap.player.tracker.system.RenderedPlayerTrackerManager;

/** Tier-1 stub — the Minimap's mod instance: {@code INSTANCE} is assigned in its constructor, so
 *  it is null until the mod is built (the markers retry). The accessor's name is this line's
 *  (1.21.1 builds 25.1.0 to 26.6.0: {@code getPlayerTracker()}); like the real jars it also has
 *  the deprecated {@code getPlayerTrackerSystemManager()}, whose return type is a SUBCLASS of the
 *  manager and which hands out a different object here, so binding by anything but the exact
 *  return type registers in the wrong place. */
public class HudMod {
    public static HudMod INSTANCE;
    public final RenderedPlayerTrackerManager manager = new RenderedPlayerTrackerManager();
    public final PlayerTrackerSystemManager legacyManager = new PlayerTrackerSystemManager();

    public HudMod() {}

    public RenderedPlayerTrackerManager getPlayerTracker() {
        return this.manager;
    }

    @Deprecated
    public PlayerTrackerSystemManager getPlayerTrackerSystemManager() {
        return this.legacyManager;
    }
}
