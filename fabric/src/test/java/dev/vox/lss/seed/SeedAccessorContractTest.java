package dev.vox.lss.seed;

import dev.vox.lss.testutil.SourcePaths;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The world axis on Minecraft 26.4: the client is not told the world's hashed seed, so
 * there is nothing for the accessor of the older lines to read, and this line does not
 * carry it (26.4 line plan 3.4).
 *
 * <p>LINE FLAVOR (26.4). Up to 26.3 this suite pinned that the {@code biomeZoomSeed}
 * accessor exists and is registered on both loaders. Here it pins the opposite, and holds
 * it to the game:
 *
 * <ul>
 *   <li><b>The game gives no seed.</b> Read off this line's own classes: the spawn info
 *       of the login and respawn packets has no {@code seed}, and a level has no
 *       {@code getBiomeManager()}. On the day a 26.4.x restores either, this is red, and
 *       the porter brings the accessor (and the world sub-bucket, and Distant Horizons
 *       receipts) back instead of leaving them off by habit.</li>
 *   <li><b>No dangling registration.</b> A mixin config that still names the accessor
 *       fails the game at start ({@code required: true}) because the class is gone.</li>
 *   <li><b>The reader says "unreadable"</b>, which every caller already handles: the bare
 *       address bucket ({@code WorldSubKeyTest} holds what an unreadable seed means).</li>
 * </ul>
 */
class SeedAccessorContractTest {

    private static final String MIXIN = "AccessorBiomeManager";

    @Test
    void thisMinecraftDoesNotTellTheClientTheSeed() {
        assertTrue(CommonPlayerSpawnInfo.class.isRecord());
        var components = Arrays.stream(CommonPlayerSpawnInfo.class.getRecordComponents())
                .map(RecordComponent::getName).toList();
        assertFalse(components.contains("seed"),
                "the spawn info carries a seed again: restore the accessor and ClientWorldSeed's read: "
                        + components);
        for (Class<?> type : new Class<?>[] {Level.class, ClientLevel.class}) {
            for (Method method : type.getMethods()) {
                assertFalse(method.getName().equals("getBiomeManager"),
                        type.getSimpleName() + " has a biome manager again (the seed's old carrier):"
                                + " restore the accessor and ClientWorldSeed's read");
            }
        }
    }

    @Test
    void neitherLoaderRegistersTheAccessorThisLineDoesNotCarry() throws IOException {
        for (String config : new String[] {"fabric/src/main/resources/lss.mixins.json",
                "neoforge/src/main/resources/lss.neoforge.mixins.json"}) {
            Path path = SourcePaths.repoFile(config);
            assertFalse(Files.readString(path).contains("\"" + MIXIN + "\""),
                    config + " names " + MIXIN + ", which this line does not have: a required"
                            + " mixin whose class is missing stops the game at start");
        }
    }

    @Test
    void theReaderAnswersUnreadableAndReferencesNoAccessor() throws IOException {
        String source = Files.readString(SourcePaths.mainSource("dev/vox/lss/seed/ClientWorldSeed.java"));
        assertFalse(source.contains("import dev.vox.lss.mixin." + MIXIN),
                "ClientWorldSeed must not reference a mixin class this line does not carry");
        int read = source.indexOf("private static OptionalLong readBiomeZoomSeed(");
        assertTrue(read > 0, "the seed read is still one method");
        String body = source.substring(read, source.indexOf("\n    }\n", read));
        assertTrue(body.contains("return OptionalLong.empty();"), body);
        assertFalse(body.contains("OptionalLong.of("), "no seed is read on this line: " + body);
    }
}
