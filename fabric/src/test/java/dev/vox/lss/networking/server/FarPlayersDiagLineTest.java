package dev.vox.lss.networking.server;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vox.lss.common.config.ServerSettings;
import dev.vox.lss.common.config.SettingsSchema;
import dev.vox.lss.common.farplayers.FarPlayerBroadcastService;
import dev.vox.lss.config.LSSServerConfig;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;

/** The Fabric/NeoForge/Sponge twin of Paper's diag-line pin (far players on maps, fold read
 *  F-R3): {@code map_markers=} shows on an empty server whenever the setting is not "off", says
 *  when far_players.mode makes it inactive, and the default prints no line. */
class FarPlayersDiagLineTest {

    private static LSSServerConfig config(String markers, String mode) {
        var values = new LinkedHashMap<>(SettingsSchema.server(false).defaults().values());
        values.put("far_players.map_markers", markers);
        values.put("far_players.mode", mode);
        return new LSSServerConfig(ServerSettings.fromValues(values));
    }

    private static RequestProcessingService service(LSSServerConfig config) {
        var service = mock(RequestProcessingService.class);
        when(service.getFarPlayerService()).thenReturn(new FarPlayerBroadcastService((viewer, target) -> true));
        when(service.settingsConfig()).thenReturn(config);
        return service;
    }

    @Test
    void theLineShowsTheMarkersOnAnEmptyServerWheneverTheyAreOn() {
        assertNull(LSSServerCommands.farPlayersDiagLineOrNull(service(config("off", "on"))),
                "the default on an empty server: no line");
        String line = LSSServerCommands.farPlayersDiagLineOrNull(service(config("all", "on")));
        assertNotNull(line, "on: the line shows with nobody online");
        assertTrue(line.startsWith("FarPlayers: subs=0") && line.contains(", map_markers=all"), line);
        assertTrue(LSSServerCommands.farPlayersDiagLineOrNull(service(config("world_map", "off")))
                .contains(", map_markers=world_map (inactive: far_players.mode is off)"));
    }
}
