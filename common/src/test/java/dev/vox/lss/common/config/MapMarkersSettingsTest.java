package dev.vox.lss.common.config;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Far players on Xaero's maps (issue #538, plan §5). The server key {@code far_players.map_markers}
 * is a commented template line like {@code show_permission_refusal} (0.25 and older reject unknown
 * keys); the client key {@code far_players.show_on_maps} lives in the experimental sidecar, so the
 * main client file stays readable by 0.25 and older.
 */
class MapMarkersSettingsTest {
    private static final String KEY = "far_players.map_markers";
    private static final String CLIENT_KEY = "far_players.show_on_maps";
    private static final String COMMENTED = "\n  #map_markers: \"off\" ";
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    @Test void theDefaultIsOffAndTheFileTakesTheThreeValuesOnly() {
        for (boolean paper : new boolean[]{false, true}) {
            var schema = SettingsSchema.server(paper);
            var codec = new YamlSettingsCodec<>(schema);
            assertEquals("off", schema.defaults().farPlayers().mapMarkers());
            assertEquals("off", new ServerConfigBase(schema.defaults(), paper).mapMarkers());
            assertEquals("off", codec.parse(bytes("config_version: 1\n")).configured().farPlayers().mapMarkers());
            for (String value : List.of("off", "world_map", "all")) {
                assertEquals(value, codec.parse(bytes("config_version: 1\nfar_players:\n  map_markers: \"" + value + "\"\n"))
                        .configured().farPlayers().mapMarkers());
            }
            for (String wrong : List.of("on", "minimap", "true", "World_Map")) {
                assertThrows(SettingsException.class,
                        () -> codec.parse(bytes("config_version: 1\nfar_players:\n  map_markers: \"" + wrong + "\"\n")),
                        "only off, world_map or all: " + wrong);
            }
        }
    }

    @Test void itAppliesOnReloadAndIsDocumented() {
        for (boolean paper : new boolean[]{false, true}) {
            var descriptor = SettingsSchema.server(paper).descriptorsByPath().get(KEY);
            assertNotNull(descriptor);
            assertEquals(SettingsSchema.Timing.H, descriptor.timing());
            assertEquals(SettingsSchema.Kind.STRING, descriptor.kind());
            assertEquals("off", descriptor.defaultValue());
            assertTrue(descriptor.description().contains("\"world_map\"") && descriptor.description().contains("through terrain"),
                    descriptor.description());
        }
    }

    @Test void followingTheTemplatesInstructionGivesAFileThatLoads() {
        for (boolean paper : new boolean[]{false, true}) {
            var codec = new YamlSettingsCodec<>(SettingsSchema.server(paper));
            String template = new String(codec.defaults(), StandardCharsets.UTF_8);
            assertEquals(1, template.split(COMMENTED, -1).length - 1,
                    "one commented line, indented like its neighbours, no space after the #");
            assertTrue(template.contains("Versions 0.25 and\n  #   older do not know this setting, so take the line out again before going back."),
                    "the downgrade sentence");
            String edited = template.replace(COMMENTED, "\n  map_markers: \"all\" ");
            assertEquals("all", codec.parse(bytes(edited)).configured().farPlayers().mapMarkers());
        }
    }

    @Test void noTemplateSetsTheKeySoAFreshFileStillLoadsOnOlderVersions() {
        for (boolean paper : new boolean[]{false, true})
            for (String brand : List.of("lss", "vss")) {
                var codec = new YamlSettingsCodec<>(SettingsSchema.server(paper), brand);
                String template = new String(codec.defaults(), StandardCharsets.UTF_8);
                assertFalse(template.matches("(?s).*(?m)^\\s*map_markers:.*"),
                        "an uncommented key would make 0.25 refuse the file (paper=" + paper + ", " + brand + ")");
                var document = codec.parse(codec.defaults());
                assertEquals("off", document.configured().farPlayers().mapMarkers());
                assertEquals(java.util.Set.of(), document.declaredPaths(List.of(KEY)), "the template does not declare it");
            }
    }

    @Test void theCommentedLineSitsAboveAKeySoARewrittenFileKeepsItsIndent() {
        for (boolean paper : new boolean[]{false, true}) {
            String template = new String(new YamlSettingsCodec<>(SettingsSchema.server(paper)).defaults(), StandardCharsets.UTF_8);
            int commented = template.indexOf(COMMENTED);
            int next = template.indexOf("\n  update_interval_ticks:");
            assertTrue(commented > 0 && next > commented, "above update_interval_ticks (paper=" + paper + ")");
            assertTrue(template.substring(commented, next).lines().skip(1).allMatch(line -> line.startsWith("  #")),
                    "nothing but its own comment lines in between");
            assertTrue(template.substring(commented, next).lines().skip(2).allMatch(line -> line.startsWith("  #   ")),
                    "continuation lines are indented under the key");
        }
    }

    /** Template round trip: saving another far-player key keeps the commented line where it was
     *  (and still undeclared); saving the key itself writes it uncommented, and the result loads. */
    @Test void aSaveKeepsTheCommentedLineAndSettingTheKeyWritesItPlain() {
        for (boolean paper : new boolean[]{false, true}) {
            var codec = new YamlSettingsCodec<>(SettingsSchema.server(paper));
            byte[] other = codec.edit(codec.parse(codec.defaults()), Map.of("far_players.update_interval_ticks", 20));
            String text = new String(other, StandardCharsets.UTF_8);
            assertTrue(text.contains(COMMENTED), "the commented line survives a save (paper=" + paper + ")");
            assertEquals(java.util.Set.of(), codec.parse(other).declaredPaths(List.of(KEY)));
            byte[] set = codec.edit(codec.parse(codec.defaults()), Map.of(KEY, "world_map"));
            assertEquals("world_map", codec.parse(set).configured().farPlayers().mapMarkers());
            assertTrue(new String(set, StandardCharsets.UTF_8).matches("(?s).*(?m)^  map_markers: \"world_map\".*"),
                    new String(set, StandardCharsets.UTF_8));
        }
    }

    @Test void aMigrationFromTheOldJsonFileDoesNotWriteTheKey(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)
            throws Exception {
        for (boolean paper : new boolean[]{false, true}) {
            var home = java.nio.file.Files.createDirectories(directory.resolve(paper ? "paper-json" : "mod-json"));
            java.nio.file.Files.writeString(home.resolve("lss-server-config.json"), "{\"lodDistanceChunks\":128}");
            try (var config = new YamlServerConfig(home, paper, s -> {})) {
                assertEquals("off", config.mapMarkers(), "the default still applies");
            }
            String migrated = java.nio.file.Files.readString(home.resolve("lss-server-config.yaml"));
            assertFalse(migrated.matches("(?s).*(?m)^\\s*map_markers:.*"),
                    "the migrated file must load on 0.25 (paper=" + paper + ")");
        }
    }

    // ---- the client key ----

    @Test void theClientKeyIsOnByDefaultAndAbsentFromTheMainFile() {
        var schema = SettingsSchema.client();
        var codec = new YamlSettingsCodec<>(schema);
        assertTrue(schema.defaults().farPlayers().showOnMaps());
        assertNull(SettingsSchema.lookup(YamlSettingsCodec.readTree(codec.defaults()), CLIENT_KEY),
                "new main files carry no key 0.25 would reject");
        assertTrue(YamlSettingsCodec.SIDECAR_PATHS.contains(CLIENT_KEY));
        assertEquals("Show far players on Xaero's maps where the server allows it.",
                schema.descriptorsByPath().get(CLIENT_KEY).description());
        assertEquals(SettingsSchema.Timing.H, schema.descriptorsByPath().get(CLIENT_KEY).timing());
    }

    @Test void turningItOffWritesOnlyTheSidecarAndTheMainFileStaysReadableByOlderClients() {
        var codec = new YamlSettingsCodec<>(SettingsSchema.client());
        var off = codec.editSplit(codec.parse(codec.defaults()), Map.of(CLIENT_KEY, false));
        String main = new String(off.main(), StandardCharsets.UTF_8);
        assertFalse(main.contains("show_on_maps:"), main);
        assertEquals(Boolean.FALSE, SettingsSchema.lookup(YamlSettingsCodec.readTree(off.sidecar()), CLIENT_KEY));
        assertFalse(codec.parse(off.main(), off.sidecar()).normalized().farPlayers().showOnMaps());
        // Every key of the main file is one a 0.25 client knew: nothing new beside the sidecar keys.
        var mainPaths = new java.util.HashSet<String>();
        collect("", YamlSettingsCodec.readTree(off.main()), mainPaths);
        assertFalse(mainPaths.contains(CLIENT_KEY));
        var on = codec.editSplit(codec.parse(off.main(), off.sidecar()), Map.of(CLIENT_KEY, true));
        assertNull(on.sidecar(), "the default needs no sidecar");
    }

    @SuppressWarnings("unchecked")
    private static void collect(String prefix, Map<String, Object> tree, java.util.Set<String> out) {
        for (var e : tree.entrySet()) {
            String path = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            if (e.getValue() instanceof Map<?, ?> child) collect(path, (Map<String, Object>) child, out);
            else out.add(path);
        }
    }
}
