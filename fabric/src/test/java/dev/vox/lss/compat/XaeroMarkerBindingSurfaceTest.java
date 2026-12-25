package dev.vox.lss.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Every Xaero member the far-player map markers bind (far players on maps plan §7) exists in the
 * REAL jars of this line, at the classfile level: the World Map half against the World Map
 * goldens ({@code xaero_golden_*}), the Minimap half against the Minimap goldens
 * ({@code xaero_minimap_golden_*}) — both loaders' pinned builds and the line's floor. The
 * expected surface is what {@link XaeroMarkerBindings} RECORDS while resolving against the Tier-1
 * stubs, so the bindings, the stubs and the jars cannot drift apart without a red. Also checked in
 * each jar: the interfaces the proxies implement have no abstract method the proxies do not answer,
 * and the Minimap's manager accessor is the ONE public no-arg instance method of {@code HudMod}
 * whose return type is exactly the manager (the 1.21.1 build also has a deprecated accessor that
 * returns a subclass).
 *
 * <p>LINE FLAVOR (1.21.1): the accessor is {@code getPlayerTracker()} (the deprecated
 * {@code getPlayerTrackerSystemManager()} returns a subclass and is never chosen); the Fabric jars
 * (pinned and floor) are intermediary-mapped, so their descriptors compare with Minecraft types
 * erased, as {@link XaeroBindingSurfaceTest} does on this line; the NeoForge jar compares exactly.
 * Xaero's own names are never remapped.
 */
class XaeroMarkerBindingSurfaceTest {

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static List<XaeroBindings.BoundMember> surface(XaeroPlayerMarkers.Half half) throws Exception {
        return XaeroMarkerBindings.resolve(half, Class::forName).boundMembers();
    }

    @Test
    void theRecordedSurfaceIsEveryMemberEachHalfBinds() throws Exception {
        for (var half : XaeroPlayerMarkers.Half.values()) {
            var members = surface(half);
            // manager source (1 field, or field + accessor), register, the two system methods
            // and the five reader methods.
            int expected = half == XaeroPlayerMarkers.Half.WORLD_MAP ? 1 + 1 + 2 + 5 : 2 + 1 + 2 + 5;
            assertEquals(expected, members.size(), half + ": " + members);
            assertTrue(members.stream().allMatch(b -> b.owner().startsWith("xaero/") && !b.byScan()),
                    "every member by exact descriptor: " + members);
            var names = new TreeSet<String>();
            for (var b : members) names.add(b.name());
            assertTrue(names.containsAll(Set.of("register", "getReader", "getTrackedPlayerIterator",
                    "getId", "getX", "getY", "getZ", "getDimension")), names.toString());
        }
        assertTrue(surface(XaeroPlayerMarkers.Half.MINIMAP).stream().anyMatch(b -> b.owner().equals("xaero/common/HudMod")
                        && b.name().equals("getPlayerTracker")
                        && b.descriptor().equals("()Lxaero/hud/minimap/player/tracker/system/RenderedPlayerTrackerManager;")),
                "this line's accessor, chosen by its exact return type");
    }

    @Test
    void theWorldMapHalfIsInEveryWorldMapGolden(@TempDir Path scratch) throws Exception {
        for (String property : List.of("lss.xaeroGoldenFabricJar", "lss.xaeroGoldenNeoForgeJar",
                "lss.xaeroGoldenFloorFabricJar")) {
            assertHalf(XaeroPlayerMarkers.Half.WORLD_MAP, XaeroGolden.jar(property), scratch.resolve(property),
                    !property.contains("NeoForge"));
        }
    }

    @Test
    void theMinimapHalfIsInEveryMinimapGolden(@TempDir Path scratch) throws Exception {
        for (String property : List.of("lss.xaeroMinimapGoldenFabricJar", "lss.xaeroMinimapGoldenNeoForgeJar",
                "lss.xaeroMinimapGoldenFloorFabricJar")) {
            assertHalf(XaeroPlayerMarkers.Half.MINIMAP, XaeroGolden.jar(property), scratch.resolve(property),
                    !property.contains("NeoForge"));
        }
    }

    /** {@code eraseMinecraft}: the jar is intermediary-mapped (this line's Fabric builds). */
    private static void assertHalf(XaeroPlayerMarkers.Half half, Path jar, Path scratch,
                                   boolean eraseMinecraft) throws Exception {
        java.nio.file.Files.createDirectories(scratch);
        boolean worldMap = half == XaeroPlayerMarkers.Half.WORLD_MAP;
        try (var index = new XaeroGolden.ClassIndex(jar, scratch)) {
            String system = internal(worldMap ? XaeroMarkerBindings.WORLD_MAP_SYSTEM : XaeroMarkerBindings.MINIMAP_SYSTEM);
            String reader = internal(worldMap ? XaeroMarkerBindings.WORLD_MAP_READER : XaeroMarkerBindings.MINIMAP_READER);
            assertNotNull(index.read(system), jar.getFileName() + " has " + system);
            var missing = new ArrayList<String>();
            for (var bound : surface(half)) {
                if (!XaeroBindingSurfaceTest.has(index, bound, eraseMinecraft)) missing.add(bound.toString());
            }
            assertTrue(missing.isEmpty(), "absent from " + jar.getFileName() + ":\n" + String.join("\n", missing));
            assertEquals(XaeroMarkerBindings.SYSTEM_METHODS, abstractMethods(index, system),
                    jar.getFileName() + ": the system interface's methods are exactly the ones the proxy answers");
            assertEquals(XaeroMarkerBindings.READER_METHODS, abstractMethods(index, reader),
                    jar.getFileName() + ": the reader interface's methods are exactly the ones the proxy answers");
            if (!worldMap) {
                var hud = index.read(internal(XaeroMarkerBindings.HUD_MOD));
                assertNotNull(hud);
                String manager = "()L" + internal(XaeroMarkerBindings.MINIMAP_MANAGER) + ";";
                var accessors = new ArrayList<String>();
                for (var m : hud.methods) {
                    if (m.desc.equals(manager) && (m.access & Opcodes.ACC_PUBLIC) != 0
                            && (m.access & Opcodes.ACC_STATIC) == 0
                            && (m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) == 0) {
                        accessors.add(m.name);
                    }
                }
                assertEquals(1, accessors.size(), jar.getFileName()
                        + ": exactly one HudMod accessor returns exactly the manager, got " + accessors);
            }
        }
    }

    /** The interface's own abstract, non-static, non-synthetic method names. */
    private static Set<String> abstractMethods(XaeroGolden.ClassIndex index, String iface) throws Exception {
        var node = index.read(iface);
        assertNotNull(node, iface);
        assertTrue((node.access & Opcodes.ACC_INTERFACE) != 0, iface + " is an interface");
        assertTrue(node.interfaces.isEmpty(), iface + " extends nothing the proxy would have to answer");
        var out = new TreeSet<String>();
        for (var m : node.methods) {
            if ((m.access & Opcodes.ACC_ABSTRACT) != 0 && (m.access & Opcodes.ACC_STATIC) == 0
                    && (m.access & Opcodes.ACC_SYNTHETIC) == 0) {
                out.add(m.name);
                assertTrue(Type.getArgumentTypes(m.desc).length <= 1, iface + "." + m.name + m.desc);
            }
        }
        return Set.copyOf(out);
    }

    private static String internal(String className) {
        return className.replace('.', '/');
    }
}
