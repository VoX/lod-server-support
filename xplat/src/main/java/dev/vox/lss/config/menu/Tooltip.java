package dev.vox.lss.config.menu;

import java.util.List;
import java.util.Objects;

/**
 * An option's tooltip as catalog DATA: a fixed translation key, or a pair of keys
 * chosen by an enumerable {@link Condition} over the {@link MenuContext} at page-build
 * time — the "say so where the user is looking" tooltips (join-slow-start with the
 * governor off, the map ingestion toggle without a supported map mod).
 *
 * <p>The condition is an ENUM rather than a predicate lambda so {@link #keys()} can
 * enumerate every key the tooltip may ever resolve to — that is what lets the catalog
 * test pin lang-file completeness without guessing context combinations.
 */
public record Tooltip(Condition condition, String whenTrueKey, String whenFalseKey, String nativeOnlyKey,
                      String serverBlockedKey, String markersWorldMapOnlyKey, String markersNotOnServerKey,
                      String markersBothKey, String markersRefusedKey) {

    public Tooltip(Condition condition, String whenTrueKey, String whenFalseKey) {
        this(condition, whenTrueKey, whenFalseKey, null, null);
    }

    public Tooltip(Condition condition, String whenTrueKey, String whenFalseKey, String nativeOnlyKey) {
        this(condition, whenTrueKey, whenFalseKey, nativeOnlyKey, null);
    }

    public Tooltip(Condition condition, String whenTrueKey, String whenFalseKey, String nativeOnlyKey,
                   String serverBlockedKey) {
        this(condition, whenTrueKey, whenFalseKey, nativeOnlyKey, serverBlockedKey, null, null, null, null);
    }

    /** A native-only integration has a truthful tooltip while DH is selected. */
    public Tooltip nativeOnly(String key) {
        return new Tooltip(condition, whenTrueKey, whenFalseKey, Objects.requireNonNull(key),
                serverBlockedKey, markersWorldMapOnlyKey, markersNotOnServerKey, markersBothKey, markersRefusedKey);
    }

    /** Map ingestion's third display-time condition (map-policy plan A4): the connected
     *  server asks clients not to write LOD terrain into map mods — "Turned off by this
     *  server" while that holds, whatever the local setting says. */
    public Tooltip serverBlocked(String key) {
        return new Tooltip(condition, whenTrueKey, whenFalseKey, nativeOnlyKey,
                Objects.requireNonNull(key), markersWorldMapOnlyKey, markersNotOnServerKey, markersBothKey,
                markersRefusedKey);
    }

    /** Show on Maps (far players on maps plan §5): the tooltip states the connected server's
     *  current answer — "This server allows the World Map only." / "Not turned on by this
     *  server." — and is the plain text with no connection or with both maps allowed. */
    public Tooltip mapMarkerAnswer(String worldMapOnlyKey, String notOnServerKey, String refusedKey) {
        return new Tooltip(condition, whenTrueKey, whenFalseKey, nativeOnlyKey, serverBlockedKey,
                Objects.requireNonNull(worldMapOnlyKey), Objects.requireNonNull(notOnServerKey), null,
                Objects.requireNonNull(refusedKey));
    }

    /** Share My Position (implementation review fold): while the connected server sets either
     *  map-marker bit, "This server also shows you on players' Xaero maps."; otherwise (a refused
     *  session included) the plain text. */
    public Tooltip whenMapMarkersOn(String key) {
        Objects.requireNonNull(key);
        return new Tooltip(condition, whenTrueKey, whenFalseKey, nativeOnlyKey, serverBlockedKey, key, null, key, null);
    }

    /** The environment tests a tooltip may switch on. Each maps to one {@link MenuContext}
     *  fact; {@link #ALWAYS} is the fixed-tooltip degenerate case. */
    public enum Condition {
        ALWAYS,
        /** The adaptive transfer governor umbrella is on (join slow start is live). */
        GOVERNOR_ON,
        /** A supported map mod is installed (map ingestion can do something). */
        MAP_MOD_SUPPORTED,
        /** Xaero's World Map or Minimap is installed (far players on maps can show). */
        XAERO_MAP_INSTALLED;

        public boolean test(MenuContext ctx) {
            return switch (this) {
                case ALWAYS -> true;
                case GOVERNOR_ON -> ctx.governorOn();
                case MAP_MOD_SUPPORTED -> ctx.mapModSupported();
                case XAERO_MAP_INSTALLED -> ctx.xaeroMapInstalled();
            };
        }
    }

    public Tooltip {
        Objects.requireNonNull(condition);
        Objects.requireNonNull(whenTrueKey);
        Objects.requireNonNull(whenFalseKey);
    }

    public static Tooltip fixed(String key) {
        return new Tooltip(Condition.ALWAYS, key, key);
    }

    /** {@code whenTrueKey} when the condition holds in the build context, else {@code whenFalseKey}. */
    public static Tooltip conditional(Condition condition, String whenTrueKey, String whenFalseKey) {
        return new Tooltip(condition, whenTrueKey, whenFalseKey);
    }

    public String resolve(MenuContext ctx) {
        // The server block ranks below the condition's false branch, in the status ladder's
        // order (ClientStatus.mapAvailability: an integration fact — "not installed" —
        // outranks a server's request; review fold A5).
        if (nativeOnlyKey != null && !ctx.nativeTerrain()) return nativeOnlyKey;
        if (!condition.test(ctx)) return whenFalseKey;
        String answer = switch (ctx.mapMarkerAnswer()) {
            case WORLD_MAP_ONLY -> markersWorldMapOnlyKey;
            case NOT_ON_SERVER -> markersNotOnServerKey;
            case WORLD_MAP_AND_MINIMAP -> markersBothKey;
            case REFUSED -> markersRefusedKey;
            case NONE -> null;
        };
        if (answer != null) return answer;
        return serverBlockedKey != null && ctx.mapIngestionServerBlocked() ? serverBlockedKey : whenTrueKey;
    }

    /** Facts that can change after a modern page is registered once at game start (the
     *  governor setting, the DH/native terrain source, the connected server's map
     *  request) must be read when the tooltip shows. */
    public boolean resolvesAtDisplay() {
        return condition == Condition.GOVERNOR_ON || nativeOnlyKey != null || serverBlockedKey != null
                || markersWorldMapOnlyKey != null || markersNotOnServerKey != null || markersBothKey != null
                || markersRefusedKey != null;
    }

    /** Renderers that register once call this from their display-time tooltip callback. */
    public String resolveAtDisplay(MenuContext registered, java.util.function.Supplier<MenuContext> current) {
        return resolve(resolvesAtDisplay() ? current.get() : registered);
    }

    /** Every key this tooltip can resolve to (distinct, in declaration order). */
    public List<String> keys() {
        return java.util.stream.Stream.of(whenTrueKey, whenFalseKey, nativeOnlyKey, serverBlockedKey,
                        markersWorldMapOnlyKey, markersNotOnServerKey, markersBothKey, markersRefusedKey)
                .filter(Objects::nonNull).distinct().toList();
    }
}
