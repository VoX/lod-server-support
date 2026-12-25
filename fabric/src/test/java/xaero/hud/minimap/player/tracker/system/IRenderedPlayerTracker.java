package xaero.hud.minimap.player.tracker.system;

import java.util.Iterator;

/** Tier-1 stub — the Minimap tracker interface the far-player markers implement. */
public interface IRenderedPlayerTracker<P> {
    ITrackedPlayerReader<P> getReader();

    Iterator<P> getTrackedPlayerIterator();
}
