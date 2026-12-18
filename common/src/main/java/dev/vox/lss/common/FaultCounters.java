package dev.vox.lss.common;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Counts failures the mod deliberately survives, so they show up in diagnostics instead of
 * vanishing. A site that catches and carries on calls {@link #record}: the failure is counted
 * under the site's name and logged at most once every ten minutes per site.
 *
 * <p>Invariant: a swallowed failure is always visible in {@code diag}. Without this, a store that
 * stopped evicting or a permission plugin that started throwing looked exactly like a healthy
 * server.
 *
 * <p>Thread-safe; cheap enough for any path that already took an exception.
 */
public final class FaultCounters {

    /** Where a failure was survived. {@link #label} is what diagnostics print. */
    public enum Site {
        STORE_MAINTENANCE("store.maintenance"),
        BACKFILL_FREE_SPACE("backfill.free_space"),
        DIRTY_LISTENER("dirty.listener"),
        PERMISSION_CHECK("permission.check"),
        VANISH_CHECK("vanish.check"),
        CLIENT_CACHE_LOAD("client.cache_load"),
        SAVE_HOOK("save.hook", "The chunk itself was saved as usual; only its distant terrain may be out of date. Please report this line."),
        LOAD_HOOK("load.hook", "The chunk itself loaded as usual. Please report this line."),
        BIOME_SHAPE("biome.shape", "The world is untouched; that section's distant terrain has the default biome's colours. Please report this line.");

        public final String label;
        /** What the failure means for the operator who reads the line, where that is not
         *  plain from the site: a failure inside the game's own save or load reads as a
         *  threat to the world, and these two are contained so that it is not one. */
        final String meaning;

        Site(String label) {
            this(label, null);
        }

        Site(String label, String meaning) {
            this.label = label;
            this.meaning = meaning;
        }
    }

    /** Ten minutes: several of these sites used to warn once ever, and a backend that fails on
     *  every call must not write a line a minute into a server log. The count is in diagnostics. */
    private static final long LOG_INTERVAL_MS = 600_000;
    private static final FaultCounters GLOBAL = new FaultCounters(
            () -> System.nanoTime() / 1_000_000, LSSLogger::warn);

    private final Map<Site, LongAdder> counts = new EnumMap<>(Site.class);
    private final Map<Site, LogThrottle> throttles = new EnumMap<>(Site.class);
    private final LongSupplier clockMs;
    private final Consumer<String> log;

    /** A registry with its own clock and log sink. Production code uses {@link #global()}. */
    public FaultCounters(LongSupplier clockMs, Consumer<String> log) {
        this.clockMs = clockMs;
        this.log = log;
        for (Site site : Site.values()) {
            this.counts.put(site, new LongAdder());
            this.throttles.put(site, new LogThrottle(LOG_INTERVAL_MS));
        }
    }

    /** The process-wide registry that diagnostics read. */
    public static FaultCounters global() {
        return GLOBAL;
    }

    /** Counts one survived failure and logs it, rate-limited per site. */
    public void record(Site site, Throwable cause) {
        record(site, () -> describe(cause));
    }

    /** Counts one survived failure described in words. */
    public void record(Site site, String what) {
        record(site, () -> what);
    }

    /** Counts one survived failure; the description is built only when a line is written. */
    public void record(Site site, java.util.function.Supplier<String> what) {
        this.counts.get(site).increment();
        long released = this.throttles.get(site).recordAndTryAcquire(this.clockMs.getAsLong());
        if (released > 0) {
            String described;
            try {
                described = what.get();
            } catch (RuntimeException | LinkageError unprintable) {
                described = "a failure that could not be described";
            }
            this.log.accept("Survived a failure in " + site.label + (released > 1 ? " (" + released + " since the last report)" : "")
                    + ": " + described + ". Total so far: " + count(site) + "."
                    + (site.meaning == null ? "" : " " + site.meaning));
        }
    }

    /** How many stack frames a logged cause names. */
    private static final int FRAMES_SHOWN = 8;

    /** A cause in words, with the frames it came from: a survived failure is logged as
     *  one line (no stack trace reaches the log), and without them a
     *  {@code NullPointerException} could not be found. Called inside the supplier guard
     *  above: a failing {@code toString} never escapes a caller that survives everything
     *  else. */
    static String describe(Throwable cause) {
        if (cause == null) return "no cause given";
        var out = new StringBuilder(String.valueOf(cause));
        StackTraceElement[] frames = cause.getStackTrace();
        int shown = Math.min(frames.length, FRAMES_SHOWN);
        for (int i = 0; i < shown; i++) {
            out.append(i == 0 ? " at " : " < ").append(frames[i]);
        }
        if (frames.length > shown) out.append(" < ...");
        return out.toString();
    }

    public long count(Site site) {
        return this.counts.get(site).sum();
    }

    /** Test seam: forgets what one site has counted. {@link #global()} is process-wide, so
     *  a test that makes production code record into it would otherwise leave that count
     *  on every diagnostics line printed later in the same JVM. */
    public void forgetForTest(Site site) {
        this.counts.get(site).reset();
    }

    /** {@code "Recovered errors: store.maintenance=2 permission.check=1"}, or an empty string when nothing failed. */
    public String diagLine() {
        var out = new StringBuilder();
        for (Site site : Site.values()) {
            long n = count(site);
            if (n > 0) {
                out.append(out.length() == 0 ? "Recovered errors:" : "").append(' ').append(site.label).append('=').append(n);
            }
        }
        return out.toString();
    }
}
