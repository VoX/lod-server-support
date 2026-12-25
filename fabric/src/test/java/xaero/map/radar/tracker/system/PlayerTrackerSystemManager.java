package xaero.map.radar.tracker.system;

import java.util.LinkedHashMap;
import java.util.Map;

/** Tier-1 stub — a name-keyed registry; a second register under one id is ignored (Xaero logs
 *  an error and keeps the first). */
public class PlayerTrackerSystemManager {
    public final Map<String, IPlayerTrackerSystem<?>> systems = new LinkedHashMap<>();
    public int registerCalls;

    public PlayerTrackerSystemManager() {}

    public void register(String id, IPlayerTrackerSystem<?> system) {
        this.registerCalls++;
        this.systems.putIfAbsent(id, system);
    }

    public Iterable<IPlayerTrackerSystem<?>> getSystems() {
        return this.systems.values();
    }
}
