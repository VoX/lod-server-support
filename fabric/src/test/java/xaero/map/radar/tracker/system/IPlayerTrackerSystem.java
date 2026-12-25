package xaero.map.radar.tracker.system;

import java.util.Iterator;

/** Tier-1 stub — the World Map tracker interface the far-player markers implement. */
public interface IPlayerTrackerSystem<P> {
    ITrackedPlayerReader<P> getReader();

    Iterator<P> getTrackedPlayerIterator();
}
