package dev.vox.lss.common.config;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Settings that updates added show up in an existing server file as comments (#569, decision
 * 0014): once, without changing a value, and without breaking a return to an older version.
 */
class NewSettingsListingTest {
    @TempDir Path directory;

    /** The server keys of 0.16.0, the first version with this file. Never add to this list: a new
     *  key goes into {@code SettingsSchema.SERVER_ADDED_IN} with the version that ships it. */
    private static final Set<String> KEYS_OF_0_16 = Set.of(
            "service.enabled", "service.require_permission",
            "lod.distance.default_chunks", "lod.distance.by_dimension", "lod.distance.by_world",
            "generation.enabled", "generation.concurrency.global", "generation.concurrency.per_player", "generation.timeout_ticks",
            "network.bandwidth.per_player_mib_per_second", "network.bandwidth.global_mib_per_second",
            "network.send_queue_limit_per_player", "network.ping_backstop", "network.send_pacing", "network.yield_to_vanilla",
            "updates.dirty_broadcast_interval_ticks", "updates.region_summaries",
            "storage.disk.reader_threads", "storage.disk.max_concurrent_reads", "storage.disk.background_priority",
            "storage.disk.split_background_reads", "storage.timestamp_cache_mib_per_dimension", "storage.miss_memo_ttl_seconds",
            "storage.lod_store.enabled", "storage.lod_store.max_size_mib", "storage.lod_store.resweep_interval_seconds",
            "storage.lod_store.backfill.enabled", "storage.lod_store.backfill.columns_per_second",
            "serialization.selective_nbt_parse", "serialization.nbt_transcode", "serialization.compressed_columns",
            "compatibility.protocols.v16", "compatibility.protocols.v18", "compatibility.protocols.v19", "compatibility.via_mismatch_guard",
            "privacy.xray.mode", "privacy.xray.max_y_blocks", "privacy.xray.hidden_blocks",
            "far_players.mode", "far_players.update_interval_ticks", "far_players.distance.min_blocks", "far_players.distance.max_blocks",
            "far_players.send_spectators", "far_players.excluded_players", "paper.update_events");
    private static final List<String> ALL = List.copyOf(SettingsSchema.SERVER_ADDED_IN.keySet());

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String template(boolean paper, String brand) {
        return new String(new YamlSettingsCodec<>(SettingsSchema.server(paper), brand).defaults(), StandardCharsets.UTF_8);
    }
    private static String leaf(String path) { return path.substring(path.lastIndexOf('.') + 1); }

    /** The template as an older version had it: without these settings, their comments and the marker. */
    private static String without(String template, List<String> paths) {
        var lines = new ArrayList<>(List.of(template.split("\n", -1)));
        lines.remove(NewSettingsListing.marker());
        for (String path : paths) {
            int at = -1;
            for (int i = 0; i < lines.size(); i++) if (lines.get(i).matches("  #?" + leaf(path) + ":.*")) at = i;
            assertTrue(at > 0, path);
            boolean commented = lines.get(at).startsWith("  #");
            int first = at, last = at;
            if (commented) while (lines.get(last + 1).startsWith("  #   ")) last++;
            else while (lines.get(first - 1).startsWith("  #")) first--;
            lines.subList(first, last + 1).clear();
        }
        return String.join("\n", lines);
    }
    private static NewSettingsListing.Result list(boolean paper, String brand, String text) {
        var schema = SettingsSchema.server(paper);
        return NewSettingsListing.of(new YamlSettingsCodec<>(schema, brand), schema, bytes(text));
    }
    private static String text(NewSettingsListing.Result result) { return new String(result.bytes(), StandardCharsets.UTF_8); }
    /** What the instruction in the file says: delete the "#" in front of the name. */
    private static String switchOn(String text, String path) {
        String out = text.replaceFirst("(?m)^( *)#( *)" + leaf(path) + ":", "$1$2" + leaf(path) + ":");
        assertNotEquals(text, out, path);
        return out;
    }
    /** Without the added lines the file is the operator's again, in the same order and with the
     *  same line endings; every added line is a comment. */
    private static List<String> assertOnlyCommentLinesAdded(String old, String now) {
        var added = new ArrayList<String>();
        var before = old.split("(?<=\n)", -1);
        int next = 0;
        for (String line : now.split("(?<=\n)", -1)) {
            if (next < before.length && line.equals(before[next])) { next++; continue; }
            assertTrue(line.stripLeading().startsWith("#"), "not the operator's and not a comment: " + line);
            added.add(line.strip());
        }
        assertEquals(before.length, next, "a line of the operator's is missing or moved");
        return added;
    }
    private static YamlSettingsCodec.Document<ServerSettings> parse(boolean paper, String text) {
        return new YamlSettingsCodec<>(SettingsSchema.server(paper)).parse(bytes(text));
    }

    @Test void everyServerKeyIsFrom016OrSaysWhichVersionAddedIt() {
        var known = new LinkedHashSet<>(KEYS_OF_0_16); known.addAll(ALL);
        for (boolean paper : new boolean[]{false, true})
            assertEquals(known, SettingsSchema.server(paper).descriptorsByPath().keySet(),
                    "a new server key goes into SettingsSchema.SERVER_ADDED_IN with the version that ships it");
        for (String path : ALL) {
            assertFalse(KEYS_OF_0_16.contains(path), path);
            assertEquals(1, known.stream().filter(key -> leaf(key).equals(leaf(path))).count(),
                    "a comment that names " + leaf(path) + " must mean this setting: choose a name no other server key ends with");
        }
    }

    /** Deleting the "#" alone changes nothing, whichever line it is. */
    @Test void everyOfferedLineShowsTheDefault() {
        for (boolean paper : new boolean[]{false, true}) {
            var schema = SettingsSchema.server(paper);
            String all = template(paper, "lss");
            for (String path : ALL) {
                // Only what follows a commented line is taken along with it.
                assertFalse(all.matches("(?s).*\n  #[^\n]*\n  #" + leaf(path) + ":.*"), "the explanation goes below the commented line: " + path);
                String line = all.lines().filter(l -> l.matches("  #?" + leaf(path) + ":.*")).findFirst().orElseThrow();
                if (line.startsWith("  #")) all = switchOn(all, path);
            }
            var document = parse(paper, all);
            assertEquals(Set.copyOf(ALL), document.declaredPaths(ALL));
            assertEquals(schema.defaults(), document.configured());
        }
    }

    @Test void freshFilesHaveNothingToAddAndCarryTheMarker() {
        for (boolean paper : new boolean[]{false, true})
            for (String brand : List.of("lss", "vss")) {
                String template = template(paper, brand);
                assertEquals(1, template.split(java.util.regex.Pattern.quote(NewSettingsListing.marker()), -1).length - 1,
                        "the template's marker names the newest version (paper=" + paper + ", " + brand + ")");
                assertNull(list(paper, brand, template).bytes());
                // A file from before the marker that has every setting gets only the marker, so
                // that a line its operator deletes later stays deleted.
                String bare = template.replace(NewSettingsListing.marker() + "\n", "");
                var result = list(paper, brand, bare);
                assertEquals(List.of(), result.added()); assertEquals(List.of(), result.notAdded());
                assertEquals(List.of(NewSettingsListing.marker()), assertOnlyCommentLinesAdded(bare, text(result)));
            }
    }

    @Test void anUpgradedFileGetsExactlyTheSettingsItMissesInTheirGroups() {
        for (boolean paper : new boolean[]{false, true})
            for (String brand : List.of("lss", "vss"))
                for (int had = 0; had < ALL.size(); had++) {
                    var missing = ALL.subList(had, ALL.size());
                    String old = without(template(paper, brand), missing);
                    var result = list(paper, brand, old);
                    String now = text(result);
                    assertEquals(Set.copyOf(missing), Set.copyOf(result.added()));
                    assertEquals(List.of(), result.notAdded());
                    assertEquals(parse(paper, old).configured(), parse(paper, now).configured(), "no value changes");
                    assertEquals(YamlSettingsCodec.readTree(bytes(old)), YamlSettingsCodec.readTree(bytes(now)),
                            "an older version reads the same file");
                    assertEquals(1, assertOnlyCommentLinesAdded(old, now).stream().filter(NewSettingsListing.marker()::equals).count());
                    for (String path : missing) {
                        var on = parse(paper, switchOn(now, path));
                        assertEquals(Set.of(path), on.declaredPaths(missing), "deleting the # sets " + path);
                    }
                    assertNull(list(paper, brand, now).bytes(), "a second start adds nothing");
                }
    }

    @Test void theAddedTextIsTheTemplatesOwn() {
        String now = text(list(false, "vss", without(template(false, "vss"), ALL)));
        String marker = "\n  #map_markers: \"off\" # Show far players as markers on players' Xaero maps";
        assertTrue(now.contains("\nfar_players:" + "\n  # Hide every player who holds the lss.farplayers.hidden"), now);
        assertTrue(now.contains(marker));
        assertTrue(now.contains("\n  #hide_permission_holders: false # Hide every player who holds the far-player hide permission."
                + "\n  #   To change it, delete the \"#\" in front of the name and edit the value. Versions"
                + "\n  #   before 0.21 refuse a file that sets it, so take the line out again before going back.\n"));
        assertFalse(now.contains("/lsslod"), "the Voxy Server Side build names its own commands");
    }

    @Test void aDeletedLineStaysDeletedAndADeletedMarkerOffersAgain() {
        String now = text(list(false, "lss", without(template(false, "lss"), ALL)));
        String deleted = now.replaceAll("(?m)^  #map_markers:.*\n(  #   .*\n)*", "");
        assertNotEquals(now, deleted);
        assertNull(list(false, "lss", deleted).bytes(), "the operator removed it on purpose");
        var again = list(false, "lss", deleted.replace(NewSettingsListing.marker() + "\n", ""));
        assertEquals(List.of("far_players.map_markers"), again.added());
    }

    @Test void anOldMarkerOffersOnlyWhatIsNewerAndIsReplaced() {
        String old = NewSettingsListing.marker().replace("0.26", "0.23") + " Edited.\n"
                + "config_version: 1\nfar_players:\n  mode: \"on\"\ngeneration:\n  enabled: true\n";
        var result = list(false, "lss", old);
        assertEquals(Set.of("generation.outside_world_border", "far_players.map_markers"), Set.copyOf(result.added()));
        assertTrue(text(result).startsWith(NewSettingsListing.marker() + "\nconfig_version: 1\n"), text(result));
        assertFalse(text(result).contains("up to 0.23"));
        for (String newer : List.of("0.26.1", "0.27", "1.0", "999.0"))
            assertNull(list(false, "lss", old.replace("0.23", newer)).bytes(), "the marker of a newer version offers nothing: " + newer);
        assertEquals(2, list(false, "lss", old.replace("0.23", "0.23.4")).added().size());
        // A setting that a patch release adds reaches files marked for the release before it.
        var versions = List.of("nonsense", "0.9", "0.26", "0.26.1", "0.26.10", "0.27", "1.0");
        for (int i = 1; i < versions.size(); i++)
            assertTrue(NewSettingsListing.order(versions.get(i - 1)) < NewSettingsListing.order(versions.get(i)), versions.get(i));
        String garbled = text(list(false, "lss", old.replace("0.23", "99999999999.1")));
        assertTrue(garbled.startsWith(NewSettingsListing.marker() + "\n") && garbled.contains("#hide_permission_holders"), "nonsense counts as no marker");
        // Someone followed the console's advice below an older marker: the newer one counts.
        assertNull(list(false, "lss", old + NewSettingsListing.marker() + "\n").bytes());
    }

    @Test void aTrimmedFileGetsOnlyWhatFitsAGroupItHas() {
        String trimmed = "config_version: 1\nfar_players:\n    mode: \"off\"   # mine\n";
        var result = list(true, "lss", trimmed);
        String now = text(result);
        assertEquals(List.of("far_players.hide_permission_holders", "far_players.map_markers"), result.added());
        assertEquals(List.of("privacy.request_no_map_ingestion", "service.show_permission_refusal", "generation.outside_world_border"),
                result.notAdded(), "a commented group would need two edits, and either one alone switches the mod off");
        assertEquals(NewSettingsListing.NO_GROUP, result.reason());
        assertFalse(now.contains("send_spectators"), "only settings that updates added");
        assertTrue(now.contains("\nfar_players:\n    # Hide every player"), "the file's own indentation: " + now);
        assertTrue(now.endsWith("    mode: \"off\"   # mine\n"), "the operator's line is untouched");
        assertNull(list(true, "lss", now).bytes(), "named once, not at every start");
        var none = list(true, "lss", "config_version: 1\n");
        assertEquals(Set.copyOf(ALL), Set.copyOf(none.notAdded()));
        assertEquals(NewSettingsListing.marker() + "\nconfig_version: 1\n", text(none));
    }

    @Test void theFilesOwnLineEndingsAndFirstAndLastBytesStay() {
        String windows = text(list(false, "lss", "config_version: 1\r\nservice:\r\n  enabled: true\r\n"));
        assertEquals(windows.replace("\r\n", ""), windows.replaceAll("[\r\n]", ""), "only CRLF");
        assertTrue(windows.contains("\r\nservice:\r\n  #show_permission_refusal: true "));
        String mixed = text(list(false, "lss", "config_version: 1\nservice:\r\n  enabled: true\n\n# end"));
        assertTrue(mixed.contains("\nconfig_version: 1\nservice:\r\n  #show_permission_refusal") && mixed.endsWith("\n  enabled: true\n\n# end"), mixed);
        String unterminated = text(list(false, "lss", "config_version: 1\nfar_players:\n  mode: \"on\""));
        assertTrue(unterminated.endsWith("\n  mode: \"on\""), unterminated);
        String bom = text(list(false, "lss", "\uFEFFconfig_version: 1\nfar_players:\n  excluded_players: [\"\uD83D\uDE00\"]\n  mode: \"on\"\nservice:\n  enabled: true\n"));
        assertTrue(bom.startsWith("\uFEFF" + NewSettingsListing.marker() + "\nconfig_version"), bom);
        assertEquals(1, bom.split("\uFEFF", -1).length - 1);
        assertNull(list(false, "lss", bom.replaceAll("(?m)^  #show_permission_refusal:.*\n(  #   .*\n)*", "")).bytes(), "the marker counts after a byte order mark");
        assertTrue(bom.contains("\nfar_players:\n  # Hide every player") && bom.contains("\nservice:\n  #show_permission_refusal"), bom);
        // Everything indented, and the version not first.
        String indented = text(list(false, "lss", "  service:\n      enabled: true\n  config_version: 1\n"));
        assertTrue(indented.startsWith("  " + NewSettingsListing.marker() + "\n  service:\n      #show_permission_refusal"), indented);
    }

    @Test void aGroupOnOneLineIsNamedInsteadOfEdited() {
        var some = list(false, "lss", "config_version: 1\nfar_players: {mode: \"on\"}\nprivacy:\n  xray:\n    mode: \"auto\"\n");
        assertTrue(some.notAdded().containsAll(List.of("far_players.hide_permission_holders", "far_players.map_markers")));
        assertEquals(List.of("privacy.request_no_map_ingestion"), some.added());
        assertTrue(text(some).contains("\nfar_players: {mode: \"on\"}\n"));
        var none = list(false, "lss", "{config_version: 1, far_players: {mode: \"on\"}}\n");
        assertEquals(Set.copyOf(ALL), Set.copyOf(none.notAdded()));
        assertNull(none.bytes(), "a file written as JSON stays JSON");
    }

    /** Only carriage returns: the text has no line to add below, and the check before writing sees it. */
    @Test void aFileTheTextCannotFollowIsNotWritten() {
        var result = list(false, "lss", "config_version: 1\rfar_players:\r  mode: \"on\"\r");
        assertNull(result.bytes());
        assertEquals(Set.copyOf(ALL), Set.copyOf(result.notAdded()));
        assertEquals("the file is laid out in an unusual way", result.reason());
    }

    /** The mod itself re-emits a file on a save (the settings tool does): the lines keep their place. */
    @Test void aLaterSaveKeepsTheAddedLinesWhereTheyWork() {
        for (boolean paper : new boolean[]{false, true}) {
            var codec = new YamlSettingsCodec<>(SettingsSchema.server(paper));
            byte[] now = list(paper, "lss", without(template(paper, "lss"), ALL)).bytes();
            String saved = new String(codec.edit(codec.parse(now), Map.of("network.send_pacing", false)), StandardCharsets.UTF_8);
            for (String path : ALL)
                assertEquals(Set.of(path), parse(paper, switchOn(saved, path)).declaredPaths(ALL), path);
            assertNull(list(paper, "lss", saved).bytes());
        }
    }

    /** The Voxy Server Side jar adopts the file of the other build, under its own name. */
    @Test void anAdoptedFileOfTheOtherBuildIsOfferedToo() throws Exception {
        Files.writeString(file(), old());
        var log = new ArrayList<String>();
        var document = new SettingsStore<>(directory, "vss", SettingsSchema.server(false), log::add).offeringNewSettings().initialize();
        assertArrayEquals(Files.readAllBytes(file()), document.bytes());
        assertTrue(log.getFirst().startsWith("Added 5 new settings to lss-server-config.yaml"), log.toString());
        assertFalse(Files.exists(directory.resolve("vss-server-config.yaml")));
        log.clear(); store(log).initialize();
        assertEquals(List.of(), log, "and back");
    }

    // ---- the file itself ----

    private Path file() { return directory.resolve("lss-server-config.yaml"); }
    private String old() { return without(template(false, "lss"), ALL); }
    private SettingsStore<ServerSettings> store(List<String> log) {
        return new SettingsStore<>(directory, "lss", SettingsSchema.server(false), log::add).offeringNewSettings();
    }

    @Test void startupWritesOnceSaysSoAndReturnsWhatIsOnDisk() throws Exception {
        Files.writeString(file(), old());
        var log = new ArrayList<String>();
        var document = store(log).initialize();
        assertArrayEquals(Files.readAllBytes(file()), document.bytes());
        assertEquals(YamlSettingsCodec.hash(Files.readAllBytes(file())), document.hash(), "a reload compares with this");
        assertEquals(1, log.size(), log.toString());
        assertTrue(log.getFirst().startsWith("Added 5 new settings to lss-server-config.yaml as comments: "), log.toString());
        assertTrue(ALL.stream().allMatch(log.getFirst()::contains));
        byte[] first = Files.readAllBytes(file()); log.clear();
        store(log).initialize();
        assertArrayEquals(first, Files.readAllBytes(file())); assertEquals(List.of(), log);
        try (var files = Files.list(directory)) { assertEquals(1, files.count(), "no temporary or backup is left"); }
    }

    @Test void aReloadOnlyReads() throws Exception {
        try (var config = new YamlServerConfig(directory, false, s -> {})) {
            byte[] edited = bytes(old());
            Files.write(file(), edited);
            var handle = config.settingsHandle();
            handle.commit(handle.prepareReload());
            assertArrayEquals(edited, Files.readAllBytes(file()));
        }
    }

    @Test void theFileKeepsItsPermissions() throws Exception {
        Assumptions.assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.writeString(file(), old());
        var shared = PosixFilePermissions.fromString("rw-rw-r--");
        Files.setPosixFilePermissions(file(), shared);
        store(new ArrayList<>()).initialize();
        assertTrue(Files.readString(file()).contains(NewSettingsListing.marker()));
        assertEquals(shared, Files.getPosixFilePermissions(file()));
    }

    @Test void aFileThatCannotBeWrittenIsLeftAloneAndTheSettingsAreNamedOnce() throws Exception {
        String old = old().replace("mode: \"on\"", "mode: \"opt_in\"");
        Files.writeString(file(), old);
        SettingsStore.Boundary refuses = (temporary, destination) -> { throw new IOException("disk full"); };
        var log = new ArrayList<String>();
        for (int start = 0; start < 2; start++) {
            var document = new SettingsStore<>(directory, "lss", SettingsSchema.server(false), log::add, refuses).offeringNewSettings().initialize();
            assertEquals("opt_in", document.configured().farPlayers().mode(), "the settings are in force");
        }
        assertEquals(old, Files.readString(file()));
        assertEquals(1, log.size(), log.toString());
        assertTrue(log.getFirst().contains("lss-server-config.yaml does not mention 5 new settings: "), log.toString());
        assertTrue(ALL.stream().allMatch(log.getFirst()::contains));
        assertTrue(log.getFirst().endsWith("add this line to the file: " + NewSettingsListing.marker()), log.toString());
        try (var files = Files.list(directory)) { assertEquals(1, files.count()); }
        // Following that advice:
        Files.writeString(file(), NewSettingsListing.marker() + "\n" + old); log.clear();
        store(log).initialize();
        assertEquals(List.of(), log); assertEquals(NewSettingsListing.marker() + "\n" + old, Files.readString(file()));
    }

    /** Root can write any file, and servers in containers often run as root. */
    @Test void aFileWithoutWritePermissionIsLeftAlone() throws Exception {
        Assumptions.assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.writeString(file(), old());
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("r--r--r--"));
        var log = new ArrayList<String>();
        store(log).initialize();
        assertEquals(old(), Files.readString(file()));
        assertTrue(log.getFirst().contains("the file is read-only"), log.toString());
    }

    @Test void aFileWithAMistakeIsNeverTouched() throws Exception {
        String broken = old().replace("  mode: \"on\"", "  mod: \"on\"");
        Files.writeString(file(), broken);
        assertThrows(SettingsException.class, () -> store(new ArrayList<>()).initialize());
        assertEquals(broken, Files.readString(file()));
    }

    @Test void anEditDuringStartupWins() throws Exception {
        Files.writeString(file(), old());
        String edited = old() + "# edited\n";
        SettingsStore.Boundary editor = (temporary, destination) -> Files.writeString(destination, edited);
        var log = new ArrayList<String>();
        new SettingsStore<>(directory, "lss", SettingsSchema.server(false), log::add, editor).offeringNewSettings().initialize();
        assertEquals(edited, Files.readString(file()));
        assertTrue(log.getFirst().contains("the file changed while the server was starting"), log.toString());
    }

    @Test void aLinkIsNotReplacedByAFile() throws Exception {
        Path shared = Files.createDirectories(directory.resolve("shared")).resolve("server.yaml");
        Files.writeString(shared, old());
        try { Files.createSymbolicLink(file(), shared); }
        catch (IOException | UnsupportedOperationException e) { Assumptions.abort("no symbolic links here"); }
        var log = new ArrayList<String>();
        store(log).initialize();
        assertTrue(Files.isSymbolicLink(file())); assertEquals(old(), Files.readString(shared));
        assertTrue(log.getFirst().contains("the file is a link"), log.toString());
    }

    @Test void aFileWithASecondNameIsNotSeparatedFromIt() throws Exception {
        Assumptions.assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("unix"));
        Files.writeString(file(), old());
        try { Files.createLink(directory.resolve("the-same.yaml"), file()); }
        catch (IOException | UnsupportedOperationException e) { Assumptions.abort("no hard links here"); }
        var log = new ArrayList<String>();
        store(log).initialize();
        assertEquals(old(), Files.readString(file()));
        assertTrue(log.getFirst().contains("the file is a link"), log.toString());
    }

    /** What the file carries besides its mode, such as an access list for one more account, is an
     *  extended attribute on Linux: a new file with the same mode would lose it. */
    @Test void theFileKeepsItsExtendedAttributes() throws Exception {
        Files.writeString(file(), old());
        var view = Files.getFileAttributeView(file(), UserDefinedFileAttributeView.class);
        Assumptions.assumeTrue(view != null);
        try { view.write("lss", java.nio.ByteBuffer.wrap(bytes("kept"))); }
        catch (IOException | UnsupportedOperationException e) { Assumptions.abort("no extended attributes here"); }
        store(new ArrayList<>()).initialize();
        assertTrue(Files.readString(file()).contains(NewSettingsListing.marker()));
        assertEquals(List.of("lss"), Files.getFileAttributeView(file(), UserDefinedFileAttributeView.class).list());
    }

    @Test void theConsoleSaysOnceWhatTheFileCouldNotTake() throws Exception {
        Files.writeString(file(), "config_version: 1\nfar_players:\n  mode: \"off\"\n");
        var log = new ArrayList<String>();
        store(log).initialize();
        assertEquals(List.of("Added 2 new settings to lss-server-config.yaml as comments: far_players.hide_permission_holders, "
                        + "far_players.map_markers. Nothing changes until you edit one.",
                "lss-server-config.yaml does not mention 3 new settings: privacy.request_no_map_ingestion, "
                        + "service.show_permission_refusal, generation.outside_world_border. Not added, because their group is not in "
                        + "the file or is written on one line. They keep their defaults."), log);
        log.clear(); store(log).initialize();
        assertEquals(List.of(), log);
        Files.writeString(file(), template(false, "lss").replace(NewSettingsListing.marker() + "\n", ""));
        store(log).initialize();
        assertEquals(List.of("No new settings to add to lss-server-config.yaml. Noted that in the file."), log);
    }

    /** The settings tool, the client and everything else that opens a store only read. */
    @Test void onlyAServerStartOffersSettings() throws Exception {
        Files.writeString(file(), old());
        new SettingsStore<>(directory, "lss", SettingsSchema.server(false)).initialize();
        SettingsStore.atPath(file(), SettingsSchema.server(false)).initialize();
        assertEquals(old(), Files.readString(file()));
        assertThrows(IllegalStateException.class, () -> new SettingsStore<>(directory, "lss", SettingsSchema.client()).offeringNewSettings());
        try (var config = new YamlServerConfig(directory, false, s -> {})) {
            assertNull(config.startupError());
            assertTrue(Files.readString(file()).contains(NewSettingsListing.marker()));
            assertEquals(Set.of(), config.settingsHandle().store().read().declaredPaths(ALL));
            assertFalse(config.settingDeclared("far_players.hide_permission_holders"), "a comment is not a choice");
        }
    }
}
