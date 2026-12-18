package dev.vox.lss.common.processing;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a loaded chunk was just serialized to, kept for a moment so that the next request for the
 * same chunk does not make the owning thread serialize (and mask) it again.
 *
 * <p>Why this is worth having: a change to a loaded chunk is announced to every client whose
 * terrain covers it, and each of them asks for the column again within about a second. Without
 * sharing, the thread that owns the chunk serializes it once per client; on a server that masks
 * ores that is the costliest thing the mod does there. The same happens when several players
 * fill terrain that overlaps another player's loaded chunks, and when one player's send queue is
 * full: its waiting columns are asked for again on every tick.
 *
 * <p>What a reuse is. An entry is used only while the {@link LoadedProbeGuard} epoch of its
 * position is the one captured before it was serialized (every applied invalidation ends it),
 * and the callers do not ask at all while a change to the position is known and not yet applied.
 * It lives for {@link #DEFAULT_TTL_NANOS} at most. Within that, a reuse is what the asking
 * player would have received had the request arrived that much earlier: a change made in
 * between and not yet detected is missing from it, as it is from the first player's copy, and
 * is announced to both when it is detected. One case it widens a little: a change that is
 * undone before it is ever detected (a block placed and broken between two saves on Fabric) can
 * be in the bytes; whoever asked while it existed got it before as well, and now a request up
 * to the lifetime later gets it too.
 *
 * <p>Bounded by bytes as well as by time; when full, the oldest entries go. Any thread may call
 * it (Folia serializes on region threads); a miss takes no lock.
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
    /** The longest lifetime the flag may ask for: the freshness rules downstream take a column's
     *  stamp to be at most a few seconds newer than its bytes. */
    static final long MAX_TTL_MILLIS = 5_000L;

    private record Key(String dimension, long position) {}
    private record Entry(LoadedProbeGuard.Capture capture, LoadedColumnData data, long takenAt, int bytes) {}

    private final long ttlNanos;
    private final long maxBytes;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>();
    private long heldBytes;
    /** Entries per stripe of (dimension, position), read without the lock: a caller that asks for
     *  every wanted position learns "nothing here" from one array read. Written under the lock. */
    private final java.util.concurrent.atomic.AtomicIntegerArray present =
            new java.util.concurrent.atomic.AtomicIntegerArray(LoadedProbeGuard.STRIPES);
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

    /** The flag's value in milliseconds: the default when absent or not a number, 0 to 5 000 otherwise. */
    static long millisFlag(String value) {
        if (value == null) return DEFAULT_TTL_NANOS / 1_000_000L;
        try { return Math.max(0, Math.min(MAX_TTL_MILLIS, Long.parseLong(value.trim()))); }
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
        if (mine == null || !mayHold(dimension, position)) return null;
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
            Entry old = this.entries.get(key);
            if (old != null) remove(key, old);
            expire(now);
            Iterator<Map.Entry<Key, Entry>> oldest = this.entries.entrySet().iterator();
            while (this.heldBytes + bytes > this.maxBytes && oldest.hasNext()) {
                var evicted = oldest.next();
                oldest.remove();
                forget(evicted.getKey(), evicted.getValue());
            }
            this.entries.put(key, new Entry(taken, unbound, now, bytes));
            this.heldBytes += bytes;
            this.present.incrementAndGet(LoadedProbeGuard.stripe(dimension, position));
        }
    }

    /** Drops what is too old to be used. Entries are in the order they were taken. */
    public synchronized void expire(long now) {
        Iterator<Map.Entry<Key, Entry>> oldest = this.entries.entrySet().iterator();
        while (oldest.hasNext()) {
            var next = oldest.next();
            if (now - next.getValue().takenAt <= this.ttlNanos) break;
            oldest.remove();
            forget(next.getKey(), next.getValue());
        }
    }

    public synchronized void clear() {
        this.entries.clear();
        this.heldBytes = 0;
        for (int i = 0; i < this.present.length(); i++) this.present.set(i, 0);
    }

    /** False when nothing is held for the position's stripe: no lock, no allocation. True means "ask". */
    public boolean mayHold(String dimension, long position) {
        return this.present.get(LoadedProbeGuard.stripe(dimension, position)) != 0;
    }

    private void remove(Key key, Entry entry) {
        this.entries.remove(key);
        forget(key, entry);
    }

    /** The bookkeeping for an entry that has left the map. */
    private void forget(Key key, Entry entry) {
        this.heldBytes -= entry.bytes;
        this.present.decrementAndGet(LoadedProbeGuard.stripe(key.dimension, key.position));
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

    /**
     * The diag line: how many loaded chunks were serialized for a request, how many requests
     * took a serialization made a moment before (another player's, or the same player's while
     * its send queue was full), and, where the platform reports it, how many of the serialized
     * chunks had changes their last save does not hold. Null while there was none.
     */
    public String diagLineOrNull() {
        long shared, fresh, dirty; boolean known;
        synchronized (this) { shared = this.reused; fresh = this.serialized; dirty = this.unsaved; known = this.unsavedKnown; }
        if (shared == 0 && fresh == 0) return null;
        return "In-memory serves: serialized=" + fresh + ", reused=" + shared + (known ? ", unsaved=" + dirty : "");
    }

    /** One line for the start log when a flag changed the limits; null at the defaults. */
    public String settingsLineOrNull() {
        if (this.ttlNanos == DEFAULT_TTL_NANOS && this.maxBytes == DEFAULT_MAX_BYTES) return null;
        return enabled() ? "In-memory serves are shared for " + this.ttlNanos / 1_000_000L + " ms, up to "
                + (this.maxBytes >> 20) + " MiB (-D" + TTL_PROPERTY + ", -D" + BYTES_PROPERTY + ")"
                : "Sharing of in-memory serves is off (-D" + TTL_PROPERTY + " or -D" + BYTES_PROPERTY + " is 0)";
    }
}
