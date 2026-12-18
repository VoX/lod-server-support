package dev.vox.lss.common.processing;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a loaded chunk was just serialized to, kept for a moment so that the next player who
 * wants the same chunk does not make the owning thread serialize (and mask) it again.
 *
 * <p>Why this is worth having: a change to a loaded chunk is announced to every client whose
 * terrain covers it, and each of them asks for the column again within about a second. Without
 * sharing, the thread that owns the chunk serializes it once per client; on a server that masks
 * ores that is the costliest thing the mod does there. The same happens when several players
 * arrive at one place together.
 *
 * <p>Why it is safe to hand one player's bytes to another. An entry is used only while the
 * {@link LoadedProbeGuard} epoch of its position is the one captured before it was serialized:
 * every invalidation of the position (a detected change) ends it at once. And it lives for
 * {@link #DEFAULT_TTL_NANOS} at most, so a reuse is exactly what the second player would have
 * received had their request arrived that much earlier. Whatever changed in the chunk after the
 * bytes were taken is announced when the change is detected, to both players alike.
 *
 * <p>Bounded by bytes as well as by time; when full, the oldest entries go. Any thread may call
 * it (Folia serializes on region threads).
 */
public final class LoadedProbeShare {
    /** How long a serialization may stand in for a new one. */
    public static final long DEFAULT_TTL_NANOS = 2_000_000_000L;
    /** The serialized bytes held at most. A column is some tens of kilobytes. */
    public static final long DEFAULT_MAX_BYTES = 16L << 20;
    /** {@code -Dlss.loadedShareMillis}: the lifetime in milliseconds, 0 turns sharing off. */
    public static final String TTL_PROPERTY = "lss.loadedShareMillis";
    /** {@code -Dlss.loadedShareMiB}: the bytes held at most, in MiB; 0 turns sharing off. */
    public static final String BYTES_PROPERTY = "lss.loadedShareMiB";
    private static final int ENTRY_OVERHEAD = 128;

    private record Key(String dimension, long position) {}
    private record Entry(LoadedProbeGuard.Capture capture, LoadedColumnData data, long takenAt, int bytes) {}

    private final long ttlNanos;
    private final long maxBytes;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>();
    private long heldBytes;
    /** Read without the lock: lets a caller that asks for every wanted position skip the map while it is empty. */
    private volatile boolean holding;
    private long reused;
    private long serialized;
    private long unsaved;

    public LoadedProbeShare() {
        this(millisFlag(System.getProperty(TTL_PROPERTY)) * 1_000_000L, mibFlag(System.getProperty(BYTES_PROPERTY)) << 20);
    }

    public LoadedProbeShare(long ttlNanos, long maxBytes) {
        this.ttlNanos = Math.max(0, ttlNanos);
        this.maxBytes = Math.max(0, maxBytes);
    }

    /** The flag's value in milliseconds: the default when absent or not a number, 0 to 60 000 otherwise. */
    static long millisFlag(String value) {
        if (value == null) return DEFAULT_TTL_NANOS / 1_000_000L;
        try { return Math.max(0, Math.min(60_000L, Long.parseLong(value.trim()))); }
        catch (NumberFormatException notANumber) { return DEFAULT_TTL_NANOS / 1_000_000L; }
    }

    /** The flag's value in MiB: the default when absent or not a number, 0 to 1024 otherwise. */
    static long mibFlag(String value) {
        if (value == null) return DEFAULT_MAX_BYTES >> 20;
        try { return Math.max(0, Math.min(1024L, Long.parseLong(value.trim()))); }
        catch (NumberFormatException notANumber) { return DEFAULT_MAX_BYTES >> 20; }
    }

    public boolean enabled() {
        return this.ttlNanos > 0 && this.maxBytes > 0;
    }

    /**
     * The column another player was just served, bound to this player's own capture; null when
     * there is none, when it is too old, or when the position was invalidated since it was
     * taken. {@code mine} must have been captured before this call, as before a serialization.
     */
    public LoadedColumnData reuse(String dimension, long position, LoadedProbeGuard.Capture mine, long now) {
        if (!this.holding || mine == null) return null;
        LoadedColumnData data;
        synchronized (this) {
            Key key = new Key(dimension, position);
            Entry entry = this.entries.get(key);
            if (entry == null) return null;
            if (now - entry.takenAt > this.ttlNanos || !entry.capture.sameEpoch(mine)) {
                remove(key, entry);
                return null;
            }
            this.reused++;
            data = entry.data;
        }
        return mine.bind(data);
    }

    /**
     * Keeps what was just serialized. {@code taken} is the capture made before the
     * serialization, {@code unbound} its result before any capture was bound to it; a failed
     * serialization (null) is not kept.
     */
    public void offer(String dimension, long position, LoadedProbeGuard.Capture taken, LoadedColumnData unbound, long now) {
        if (!enabled() || taken == null) return;
        synchronized (this) {
            // Unbound bytes of this very position only: anything else could not be bound by the
            // next player's capture, and would answer them with a failure until it expired.
            if (unbound == null || unbound.probeCapture() != null
                    || dev.vox.lss.common.PositionUtil.packPosition(unbound.cx(), unbound.cz()) != position) return;
            this.serialized++;
            int bytes = ENTRY_OVERHEAD + (unbound.serializedSections() == null ? 0 : unbound.serializedSections().length);
            if (bytes > this.maxBytes) return;
            Key key = new Key(dimension, position);
            Entry old = this.entries.remove(key);
            if (old != null) this.heldBytes -= old.bytes;
            expire(now);
            Iterator<Map.Entry<Key, Entry>> oldest = this.entries.entrySet().iterator();
            while (this.heldBytes + bytes > this.maxBytes && oldest.hasNext()) {
                this.heldBytes -= oldest.next().getValue().bytes;
                oldest.remove();
            }
            this.entries.put(key, new Entry(taken, unbound, now, bytes));
            this.heldBytes += bytes;
            this.holding = true;
        }
    }

    /** Drops what is too old to be used. Entries are in the order they were taken. */
    public synchronized void expire(long now) {
        Iterator<Map.Entry<Key, Entry>> oldest = this.entries.entrySet().iterator();
        while (oldest.hasNext()) {
            Entry entry = oldest.next().getValue();
            if (now - entry.takenAt <= this.ttlNanos) break;
            this.heldBytes -= entry.bytes;
            oldest.remove();
        }
        if (this.entries.isEmpty()) this.holding = false;
    }

    public synchronized void clear() {
        this.entries.clear();
        this.heldBytes = 0;
        this.holding = false;
    }

    private void remove(Key key, Entry entry) {
        this.entries.remove(key);
        this.heldBytes -= entry.bytes;
        if (this.entries.isEmpty()) this.holding = false;
    }

    /** Serves answered with another player's serialization. */
    public synchronized long reusedTotal() { return this.reused; }
    /** Serializations offered (the serves that were not reuses). */
    public synchronized long serializedTotal() { return this.serialized; }
    public synchronized long heldBytes() { return this.heldBytes; }
    public synchronized int size() { return this.entries.size(); }

    /**
     * Notes whether a chunk that was just serialized had changes its last save does not hold.
     * Only such a chunk needs its bytes from memory at all (the region file has the rest), so
     * the count says how much of this work a later change could spare. Where the platform does
     * not report it the count stays out of the line.
     */
    public synchronized void noteUnsaved(boolean chunkHadUnsavedChanges) {
        if (chunkHadUnsavedChanges) this.unsaved++;
        this.unsavedKnown = true;
    }
    private boolean unsavedKnown;

    /** The diag line, or null while nothing was shared. */
    public String diagLineOrNull() {
        long shared, fresh, dirty; boolean known;
        synchronized (this) { shared = this.reused; fresh = this.serialized; dirty = this.unsaved; known = this.unsavedKnown; }
        if (shared == 0) return null;
        return "Shared serves: reused=" + shared + ", serialized=" + fresh + (known ? ", unsaved=" + dirty : "");
    }
}
