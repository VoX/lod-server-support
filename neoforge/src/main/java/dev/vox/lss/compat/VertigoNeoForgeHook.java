package dev.vox.lss.compat;

import dev.vox.lss.common.LSSLogger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;

/** The NeoForge client's hooks for {@link VertigoCompat} (issue #437), the twin of the Fabric
 *  client's {@code VertigoFabricHook}: chunk loads, and the once-a-second sweep for the chunks
 *  that left. Vertigo is published for Fabric only; a NeoForge pack runs it through a Fabric
 *  compatibility layer (Sinytra Connector), which lists it in the mod list under its own id.
 *  Registered only with that id present and the Voxy bridge running (call after
 *  {@code ModCompat.init()}). */
public final class VertigoNeoForgeHook {
    private VertigoNeoForgeHook() {}

    public static void init() {
        if (!ModList.get().isLoaded("vertigo") || !VoxyCompat.isInitialized()) return;
        VertigoCompat.enable();
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, event -> {
            if (event.getLevel() instanceof ClientLevel level && event.getChunk() instanceof LevelChunk chunk) {
                VertigoCompat.chunkLoaded(level, chunk);
            }
        });
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> {
            Minecraft mc = Minecraft.getInstance();
            VertigoCompat.clientTick(mc.level,
                    ((dev.vox.lss.mixin.AccessorOptions) mc.options).lss$getServerRenderDistance());
        });
        LSSLogger.info("Vertigo detected: terrain it hides from Voxy is fetched again after you pass");
    }
}
