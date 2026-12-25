package xaero.hud.minimap.player.tracker.system;

import java.util.LinkedHashMap;
import java.util.Map;

/** Tier-1 stub — a name-keyed registry; a second register under one id is ignored. Not final on
 *  the 1.21.1 line: the deprecated PlayerTrackerSystemManager stub extends it, as in the jars. */
public class RenderedPlayerTrackerManager {
    public final Map<String, IRenderedPlayerTracker<?>> systems = new LinkedHashMap<>();
    public int registerCalls;

    public void register(String id, IRenderedPlayerTracker<?> system) {
        this.registerCalls++;
        this.systems.putIfAbsent(id, system);
    }

    public Iterable<IRenderedPlayerTracker<?>> getAllSystems() {
        return this.systems.values();
    }
}
