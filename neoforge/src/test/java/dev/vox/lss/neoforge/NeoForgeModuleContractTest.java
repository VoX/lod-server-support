package dev.vox.lss.neoforge;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-2 contract suite (neoforge-support-plan.md §5.1) — pure file/source pins,
 * no MC classloading: the module's descriptor, mixin config, AT, and payload
 * registrar carry loader-bound invariants that compile green when violated and
 * fail only at runtime on a live NeoForge install.
 */
class NeoForgeModuleContractTest {

    // ---- descriptor ----

    @Test
    void modsTomlPinsIdentityAndMixins() throws IOException {
        String toml = read("neoforge/src/main/resources/META-INF/neoforge.mods.toml");
        assertTrue(toml.contains("modId=\"lss\""),
                "the wire-compat contract: mod id stays lss on every loader");
        assertTrue(toml.contains("version=\"${mod_version}\""),
                "version must be the template token — processResources expands it"
                        + " (a literal here goes stale silently)");
        assertTrue(toml.contains("config=\"lss.neoforge.mixins.json\""),
                "the mixin config must be declared or the accessors/save hook never apply"
                        + " (disk reads + dirty detection silently dead)");
        assertTrue(toml.contains("modId=\"neoforge\"") && toml.contains("modId=\"minecraft\""),
                "dependency ranges drive the Modrinth/listing environment metadata");
    }

    // ---- registrar census (the §1.2 loader-bound invariants) ----

    @Test
    void registrarIsOptionalRunsOnMainAndNeverUsesTheLssProtocolAsChannelVersion() throws IOException {
        String src = read("neoforge/src/main/java/dev/vox/lss/networking/LSSNetworking.java");
        String normalized = src.replaceAll("\\s+", " ");
        assertTrue(normalized.contains("event.registrar(\"1\") .optional() .executesOn(HandlerThread.MAIN)"),
                "the registrar chain must be exactly optional()+executesOn(MAIN) on the"
                        + " constant version \"1\": a MANDATORY payload refuses vanilla/Fabric"
                        + " clients at login (the community fork's mistake), a non-MAIN thread"
                        + " breaks the receiver thread contract, and the LSS protocol constant"
                        + " as channel version would make NeoForge negotiation fight our own"
                        + " handshake-driven compat rungs");
        assertFalse(src.contains("PROTOCOL_VERSION"),
                "never derive the registrar version from the LSS protocol constant");
    }

    @Test
    void registrarCensusCoversAllChannels() throws IOException {
        String src = read("neoforge/src/main/java/dev/vox/lss/networking/LSSNetworking.java");
        List<String> c2s = List.of("HandshakeC2SPayload", "BatchChunkRequestC2SPayload",
                "ClientInfoC2SPayload", "FarPlayerPrefsC2SPayload",
                "RegionSummaryRequestC2SPayload");
        List<String> s2c = List.of("SessionConfigS2CPayload", "BatchResponseS2CPayload",
                "DirtyColumnsS2CPayload", "VoxelColumnS2CPayload",
                "FarPlayerRosterS2CPayload", "FarPlayerUpdatesS2CPayload",
                "RegionSummaryS2CPayload", "ColumnStampsS2CPayload");
        for (String p : c2s) {
            assertTrue(src.contains("playToServer(" + p + ".TYPE, " + p + ".CODEC"),
                    p + " must register playToServer with its shared TYPE+CODEC");
        }
        for (String p : s2c) {
            assertTrue(src.contains("playToClient(" + p + ".TYPE, " + p + ".CODEC"),
                    p + " must register playToClient with its shared TYPE+CODEC");
        }
        assertEquals(5, count(src, Pattern.compile("playToServer\\(")),
                "exactly the 5 C2S channels — a new channel must be added to BOTH loaders"
                        + " and both WireParityTest censuses");
        assertEquals(8, count(src, Pattern.compile("playToClient\\(")),
                "exactly the 8 S2C channels");
        // CROSS-LOADER census (N-2 review): the registrar's total must track the shared
        // CHANNEL_* constant count — a fabric-side channel add reds THIS module's build
        // instead of shipping a NeoForge jar that silently lacks the new channel.
        long sharedChannels = Arrays.stream(dev.vox.lss.common.LSSConstants.class.getFields())
                .filter(f -> f.getName().startsWith("CHANNEL_"))
                .count();
        assertEquals(sharedChannels, 5 + 8,
                "LSSConstants declares " + sharedChannels + " CHANNEL_* constants but this"
                        + " registrar registers 13 — add the new channel to LSSNetworking"
                        + " (both loaders) and both WireParityTest censuses");
    }

    // ---- mixin config + AT ----

    @Test
    void mixinConfigListsTheSharedAccessorsAndTheSaveHookTwin() throws IOException {
        String config = read("neoforge/src/main/resources/lss.neoforge.mixins.json");
        for (String required : new String[]{
                "AccessorServerChunkCache", "AccessorSimpleRegionStorage", "AccessorIOWorker",
                "AccessorRegionFileStorage", "AccessorRegionFile", "AccessorConnection",
                "AccessorServerCommonPacketListener", "ChunkSaveDataHook",
                "AccessorClientPacketListener", "IntegratedServerLanHook"}) {
            assertTrue(config.contains("\"" + required + "\""),
                    required + " missing from lss.neoforge.mixins.json — an unlisted accessor"
                            + " compiles but never applies, so every use ClassCastExceptions"
                            + " at runtime (disk reads / channel pressure / dirty detection)");
        }
        // The LAN hook (issue #257) is a byte-identical twin of the fabric mixin
        // (loaderSurfaceFreeTwinsAreByteIdentical pins it), so its @Inject descriptor is
        // exactly the one LanHookContractTest resolves against the real publishServer
        // overload. Deliberately ABSENT: the trace mixins (tracer deferred).
        assertFalse(config.contains("MovementRejectHook"),
                "the trace mixins are fabric-only here; listing them would hard-fail mixin apply");
    }

    /** Issue #437. Vertigo is published for Fabric only, and a NeoForge pack runs it through
     *  Sinytra Connector, which lists it under its own mod id. The repair itself is shared
     *  code; this pins the NeoForge wiring, which compiles green when any part is missing and
     *  then does nothing at all (the first test build for the reporter would have been such a
     *  jar: the hook existed for Fabric only). */
    @Test
    void theVertigoRepairIsWiredOnTheNeoForgeClient() throws IOException {
        String config = read("neoforge/src/main/resources/lss.neoforge.mixins.json");
        assertTrue(jsonArray(config, "client").contains("\"AccessorOptions\""),
                "the Options accessor must be listed under \"client\": unlisted it compiles and"
                        + " the cast in the hook throws on the first client tick");
        assertFalse(jsonArray(config, "mixins").contains("\"AccessorOptions\""),
                "and never under \"mixins\": a dedicated server would try to load a client class");

        String hook = code(read("neoforge/src/main/java/dev/vox/lss/compat/VertigoNeoForgeHook.java"));
        String guard = "if (!ModList.get().isLoaded(\"vertigo\") || !VoxyCompat.isInitialized()) return;";
        int guarded = hook.indexOf(guard);
        assertTrue(guarded >= 0, "the hook is inert without the mod id vertigo or without the Voxy bridge");
        assertTrue(guarded < hook.indexOf("VertigoCompat.enable()") && guarded < hook.indexOf("addListener("),
                "nothing is enabled and no listener is registered before that check");
        assertEquals(1, count(hook, "addListener(ChunkEvent.Load.class"), "one chunk-load listener");
        assertEquals(1, count(hook, "addListener(ClientTickEvent.Post.class"), "one tick listener");
        assertEquals(2, count(hook, "addListener("), "and no other listener");
        assertTrue(hook.contains("addListener(ChunkEvent.Load.class, event -> { if (event.getLevel() instanceof ClientLevel level"
                        + " && event.getChunk() instanceof LevelChunk chunk) { VertigoCompat.chunkLoaded(level, chunk); } });"),
                "chunk loads reach the shared rule for client levels only (NeoForge fires the same"
                        + " event for server levels in singleplayer)");
        assertTrue(hook.contains("VertigoCompat.clientTick(mc.level,")
                        && hook.contains("lss$getServerRenderDistance()"),
                "the once-a-second sweep runs from the client tick with the server's view distance");

        String bootstrap = code(read("neoforge/src/main/java/dev/vox/lss/neoforge/LSSNeoClientBootstrap.java"));
        int compat = bootstrap.indexOf("ModCompat.init();");
        int vertigo = bootstrap.indexOf("dev.vox.lss.compat.VertigoNeoForgeHook.init();");
        assertTrue(compat >= 0 && vertigo > compat,
                "the hook is called from the client bootstrap (in code, not in a comment), after"
                        + " ModCompat.init() has started the Voxy bridge");

        String fabricClient = code(read("fabric/src/main/java/dev/vox/lss/LSSClient.java"));
        assertTrue(fabricClient.contains("VertigoFabricHook.init();"), "and the Fabric twin is still wired");

        // Both hooks call these from inside the game's own handling (a chunk packet, the client
        // tick): the shared entry points catch what they throw and turn the repair off instead.
        String shared = code(read("xplat/src/main/java/dev/vox/lss/compat/VertigoCompat.java"));
        String chunkLoaded = shared.substring(shared.indexOf("public static void chunkLoaded("),
                shared.indexOf("private static void turnOff("));
        assertTrue(chunkLoaded.contains("try {") && chunkLoaded.contains("} catch (RuntimeException | LinkageError failure) { turnOff(failure); }"),
                "a failure while noting a loaded chunk costs the repair, never the chunk");
        assertTrue(chunkLoaded.indexOf("try {") < chunkLoaded.indexOf("switchLevel(level)"),
                "and everything after the cheap checks is inside the guard");
    }

    /** The source with comments removed and whitespace collapsed: a call in a comment is no call. */
    private static String code(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)//.*$", " ").replaceAll("\\s+", " ");
    }

    private static int count(String text, String part) {
        int found = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) found++;
        return found;
    }

    /** The text of one top-level array of the mixin config (it has no nested arrays). */
    private static String jsonArray(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        assertTrue(m.find(), "the mixin config has a \"" + key + "\" array");
        return m.group(1);
    }

    @Test
    void everyListedMixinClassExistsInXplatOrThisModule() throws IOException {
        String config = read("neoforge/src/main/resources/lss.neoforge.mixins.json");
        Matcher m = Pattern.compile("\"([A-Za-z$]+)\"").matcher(config);
        while (m.find()) {
            String name = m.group(1);
            if (!name.matches("[A-Z].*")) {
                continue; // JSON keys (required, package, ...), not class names
            }
            String rel = "dev/vox/lss/mixin/" + name + ".java";
            boolean exists = exists("xplat/src/main/java/" + rel)
                    || exists("neoforge/src/main/java/" + rel);
            assertTrue(exists, "mixin config lists " + name + " but no source exists in"
                    + " xplat or the neoforge module");
        }
    }

    @Test
    void accessTransformerMirrorsTheFabricAccessWidener() throws IOException {
        String at = read("neoforge/src/main/resources/META-INF/accesstransformer.cfg");
        assertTrue(at.contains("public net.minecraft.world.level.chunk.PalettedContainer$Data"),
                "the PalettedContainer$Data class widening (headless serialization)");
        assertTrue(at.contains("public net.minecraft.world.level.chunk.PalettedContainer data"),
                "the PalettedContainer.data field widening");
        String aw = read("fabric/src/main/resources/lss.accesswidener");
        // Count EVERY effective widener line (round-3 review: an 'accessible'-only
        // filter let a future mutable/extendable line grow the widener without
        // tripping the mirror — fabric works, the NeoForge twin IllegalAccessErrors).
        var effective = aw.lines().map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#")
                        && !l.startsWith("accessWidener"))
                .toList();
        assertEquals(2, effective.size(), "the fabric accesswidener grew — mirror the"
                + " new lines into accesstransformer.cfg (this pin is the drift tripwire)");
        assertTrue(effective.stream().allMatch(l -> l.startsWith("accessible")),
                "a non-'accessible' widener line needs a new AT mapping form "
                        + "(mutable → public-f) — extend the mirror and this pin together");
    }

    // ---- the save-hook twin (the fabric SaveHookContractTest's sibling) ----

    @Test
    void saveHookTwinTargetsChunkSerializerWriteWithSoftFail() throws IOException {
        String src = read("neoforge/src/main/java/dev/vox/lss/mixin/ChunkSaveDataHook.java");
        assertTrue(src.contains("@Mixin(ChunkSerializer.class)"),
                "the dirty hook must target ChunkSerializer (1.21.1 line: no"
                        + " SerializableChunkData here — write() is this line's issue-#69"
                        + " choke point, the copyOf ancestor)");
        assertTrue(src.contains("method = \"write\"") && src.contains("require = 0"),
                "write @ RETURN with require = 0 — a missing target degrades dirty"
                        + " detection, never crashes the server");
        assertTrue(src.contains("LSSServerNetworking.onChunkSaveData(level, chunk)"),
                "the body must delegate to this loader's holder -> the shared glue");
    }

    // ---- services registration ----

    @Test
    void loaderServicesServiceFilePointsAtTheNeoForgeImpl() throws IOException {
        String services = read(
                "neoforge/src/main/resources/META-INF/services/dev.vox.lss.platform.LoaderServices");
        assertEquals("dev.vox.lss.platform.NeoForgeLoaderServices", services.trim(),
                "ServiceLoader fallback registration (the fabric module's twin file)");
        assertTrue(exists("neoforge/src/main/java/dev/vox/lss/platform/NeoForgeLoaderServices.java"),
                "the registered impl must exist");
    }

    // ---- helpers ----

    private static int count(String src, Pattern p) {
        Matcher m = p.matcher(src);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    static String read(String repoRelative) throws IOException {
        return Files.readString(resolve(repoRelative));
    }

    static boolean exists(String repoRelative) {
        try {
            resolve(repoRelative);
            return true;
        } catch (AssertionError e) {
            return false;
        }
    }

    /**
     * Same-FQN twins with NO loader surface — byte-identical by contract (a fix landing
     * in one tree only is silent drift the compile cannot see; both compile fine alone):
     * ScopedCarrier (V-2/S5 — a version-volatile whole-file swap at port time, but on ONE
     * line the same file), the LAN hook (issue #257 — publishServer @Inject, per-line
     * descriptor but identical across the two loaders of one line), and the legacy-Sodium
     * options stack
     * (sodium-options-page-generations-plan.md D4/D5 — the probe, the reflective
     * builder, the constructor hook, and the mixin config, whose compatibilityLevel is
     * per-LINE data but identical across the two loaders of one line).
     */
    private static final String[] BYTE_IDENTICAL_TWINS = {
            "src/main/java/dev/vox/lss/mixin/IntegratedServerLanHook.java",
            "src/main/java/dev/vox/lss/compat/ScopedCarrier.java",
            "src/main/java/dev/vox/lss/config/menu/SodiumGeneration.java",
            "src/main/java/dev/vox/lss/config/menu/LegacySodiumPage.java",
            "src/main/java/dev/vox/lss/mixin/sodium/SodiumLegacyOptionsHook.java",
            "src/main/resources/lss-sodium-legacy.mixins.json",
            // The Vertigo repair's Options accessor (issue #437).
            "src/main/java/dev/vox/lss/mixin/AccessorOptions.java",
    };

    @Test
    void loaderSurfaceFreeTwinsAreByteIdentical() throws IOException {
        for (String rel : BYTE_IDENTICAL_TWINS) {
            byte[] fab = Files.readAllBytes(resolve("fabric/" + rel));
            byte[] neo = Files.readAllBytes(resolve("neoforge/" + rel));
            assertTrue(java.util.Arrays.equals(fab, neo),
                    rel + " twins drifted — apply the change to BOTH trees");
        }
    }

    @Test
    void theLegacySodiumOptionsConfigIsDeclaredAndItsHookExists() throws IOException {
        String toml = read("neoforge/src/main/resources/META-INF/neoforge.mods.toml");
        assertTrue(toml.contains("config=\"lss-sodium-legacy.mixins.json\""),
                "the toml must carry a second [[mixins]] row for the legacy Sodium options hook");
        String config = read("neoforge/src/main/resources/lss-sodium-legacy.mixins.json");
        assertTrue(config.contains("\"SodiumLegacyOptionsHook\""));
        assertTrue(exists("neoforge/src/main/java/dev/vox/lss/mixin/sodium/SodiumLegacyOptionsHook.java"),
                "the config lists a hook whose neoforge twin source must exist");
        // (no gson on this module's test classpath — whitespace-tolerant regexes)
        assertTrue(Pattern.compile("\"required\"\\s*:\\s*false").matcher(config).find(),
                "non-required — an apply failure degrades to no options page");
        assertTrue(Pattern.compile("\"defaultRequire\"\\s*:\\s*0\\b").matcher(config).find(),
                "defaultRequire 0 — a require miss is an Error that escapes required:false");
    }

    /** Repo-relative resolution surviving both the Gradle CWD (module dir) and repo root. */
    static Path resolve(String repoRelative) {
        Path dir = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 5 && dir != null; depth++, dir = dir.getParent()) {
            Path candidate = dir.resolve(repoRelative);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("cannot locate " + repoRelative + " from "
                + Path.of("").toAbsolutePath());
    }
}
