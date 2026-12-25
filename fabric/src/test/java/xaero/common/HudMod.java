package xaero.common;

import xaero.hud.minimap.player.tracker.system.RenderedPlayerTrackerManager;

/** Tier-1 stub — the Minimap's mod instance: {@code INSTANCE} is assigned in its constructor, so
 *  it is null until the mod is built (the markers retry). The accessor's name is this line's
 *  (26.6.x); the markers bind it by its exact return type. */
public class HudMod {
    public static HudMod INSTANCE;
    public final RenderedPlayerTrackerManager manager = new RenderedPlayerTrackerManager();

    public HudMod() {}

    public RenderedPlayerTrackerManager getRenderedPlayerTrackerManager() {
        return this.manager;
    }
}
