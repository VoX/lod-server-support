package dev.vox.lss.compat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The Xaero surface the far-player map markers bind (far players on maps plan §3.6), one half
 * at a time: the World Map's {@code WorldMap.playerTrackerSystemManager} and the Minimap's
 * {@code HudMod.INSTANCE} tracker manager, each with its {@code register(String, system)} and the
 * two interfaces the LSS system implements through {@link java.lang.reflect.Proxy}. Reflection
 * only, by exact descriptor; no Xaero type in the tree. All-or-nothing per half: a missing member
 * throws and that half stays off.
 *
 * <p>Every member is RECORDED as it resolves ({@link #boundMembers()}), in the
 * {@link XaeroBindings.BoundMember} shape, so the golden binding-surface test checks the list
 * against each line's real World Map and Minimap jars at the classfile level.
 */
final class XaeroMarkerBindings {
    /** The halves' class names (Xaero's own names; never remapped). */
    static final String WORLD_MAP = "xaero.map.WorldMap";
    static final String WORLD_MAP_MANAGER = "xaero.map.radar.tracker.system.PlayerTrackerSystemManager";
    static final String WORLD_MAP_SYSTEM = "xaero.map.radar.tracker.system.IPlayerTrackerSystem";
    static final String WORLD_MAP_READER = "xaero.map.radar.tracker.system.ITrackedPlayerReader";
    static final String HUD_MOD = "xaero.common.HudMod";
    static final String MINIMAP_MANAGER = "xaero.hud.minimap.player.tracker.system.RenderedPlayerTrackerManager";
    static final String MINIMAP_SYSTEM = "xaero.hud.minimap.player.tracker.system.IRenderedPlayerTracker";
    static final String MINIMAP_READER = "xaero.hud.minimap.player.tracker.system.ITrackedPlayerReader";

    /** Every abstract method the proxies answer, by name — an interface that grew another one
     *  would get {@code null} back from the proxy, so binding fails instead. */
    static final Set<String> SYSTEM_METHODS = Set.of("getReader", "getTrackedPlayerIterator");
    static final Set<String> READER_METHODS = Set.of("getId", "getX", "getY", "getZ", "getDimension");

    final XaeroPlayerMarkers.Half half;
    /** {@code () -> manager}: the static manager field (World Map), or {@code HudMod.INSTANCE}
     *  then its manager accessor (Minimap); null while the mod has not built it yet. */
    private final MethodHandle instance;
    private final MethodHandle managerAccessor;
    /** {@code (manager, String, system) -> void}. */
    final MethodHandle register;
    final Class<?> systemInterface;
    final Class<?> readerInterface;
    private final List<XaeroBindings.BoundMember> bound = new ArrayList<>();

    private XaeroMarkerBindings(XaeroPlayerMarkers.Half half, XaeroSession.ClassResolver resolver,
                                MethodHandles.Lookup lookup) throws ReflectiveOperationException {
        this.half = half;
        String group = half.name().toLowerCase(java.util.Locale.ROOT);
        boolean worldMap = half == XaeroPlayerMarkers.Half.WORLD_MAP;
        Class<?> manager = resolver.resolve(worldMap ? WORLD_MAP_MANAGER : MINIMAP_MANAGER);
        this.systemInterface = resolver.resolve(worldMap ? WORLD_MAP_SYSTEM : MINIMAP_SYSTEM);
        this.readerInterface = resolver.resolve(worldMap ? WORLD_MAP_READER : MINIMAP_READER);
        if (worldMap) {
            Class<?> owner = resolver.resolve(WORLD_MAP);
            MethodHandle getter = lookup.findStaticGetter(owner, "playerTrackerSystemManager", manager);
            record(group, getter, lookup);
            this.instance = getter.asType(MethodType.methodType(Object.class));
            this.managerAccessor = null;
        } else {
            Class<?> hud = resolver.resolve(HUD_MOD);
            MethodHandle getter = lookup.findStaticGetter(hud, "INSTANCE", hud);
            record(group, getter, lookup);
            this.instance = getter.asType(MethodType.methodType(Object.class));
            // The accessor by EXACT return type (plan §1): the Minimap's 1.21.1 builds (25.1.0
            // and 26.6.0 checked) name it getPlayerTracker() and also keep a deprecated
            // getPlayerTrackerSystemManager() whose return type is a SUBCLASS of the manager;
            // its 26.x builds (26.5.1, 26.6.3) name it getRenderedPlayerTrackerManager().
            // Exactly one public no-arg instance method may return exactly the manager type.
            Method accessor = null;
            for (Method m : hud.getMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == manager
                        && !Modifier.isStatic(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()) {
                    if (accessor != null) {
                        throw new NoSuchMethodException("two HudMod accessors return " + manager.getName()
                                + ": " + accessor.getName() + ", " + m.getName());
                    }
                    accessor = m;
                }
            }
            if (accessor == null) throw new NoSuchMethodException("HudMod has no accessor returning " + manager.getName());
            MethodHandle direct = lookup.unreflect(accessor);
            record(group, direct, lookup);
            this.managerAccessor = direct.asType(MethodType.methodType(Object.class, Object.class));
        }
        MethodHandle reg = lookup.findVirtual(manager, "register",
                MethodType.methodType(void.class, String.class, this.systemInterface));
        record(group, reg, lookup);
        this.register = reg.asType(MethodType.methodType(void.class, Object.class, String.class, Object.class));
        // The two interfaces the proxies implement: their methods by exact descriptor, and no
        // abstract method the proxies do not answer.
        record(group, lookup.findVirtual(this.systemInterface, "getReader",
                MethodType.methodType(this.readerInterface)), lookup);
        record(group, lookup.findVirtual(this.systemInterface, "getTrackedPlayerIterator",
                MethodType.methodType(Iterator.class)), lookup);
        record(group, lookup.findVirtual(this.readerInterface, "getId",
                MethodType.methodType(UUID.class, Object.class)), lookup);
        for (String axis : List.of("getX", "getY", "getZ")) {
            record(group, lookup.findVirtual(this.readerInterface, axis,
                    MethodType.methodType(double.class, Object.class)), lookup);
        }
        record(group, lookup.findVirtual(this.readerInterface, "getDimension",
                MethodType.methodType(net.minecraft.resources.ResourceKey.class, Object.class)), lookup);
        requireOnly(this.systemInterface, SYSTEM_METHODS);
        requireOnly(this.readerInterface, READER_METHODS);
    }

    static XaeroMarkerBindings resolve(XaeroPlayerMarkers.Half half, XaeroSession.ClassResolver resolver)
            throws ReflectiveOperationException {
        return new XaeroMarkerBindings(half, resolver, MethodHandles.lookup());
    }

    /** The manager to register with, or null while the mod has not built it yet (the Minimap's
     *  {@code INSTANCE} is assigned in its constructor; a retry next tick). */
    Object manager() throws Throwable {
        Object owner = this.instance.invoke();
        if (owner == null) return null;
        return this.managerAccessor == null ? owner : this.managerAccessor.invoke(owner);
    }

    /** The resolved surface, for the golden binding-surface test. */
    List<XaeroBindings.BoundMember> boundMembers() {
        return Collections.unmodifiableList(this.bound);
    }

    private static void requireOnly(Class<?> iface, Set<String> answered) throws NoSuchMethodException {
        if (!iface.isInterface()) throw new NoSuchMethodException(iface.getName() + " is not an interface");
        for (Method m : iface.getMethods()) {
            if (Modifier.isAbstract(m.getModifiers()) && !answered.contains(m.getName())) {
                throw new NoSuchMethodException(iface.getName() + " has a method the far-player markers do not answer: "
                        + m.getName());
            }
        }
    }

    private void record(String group, MethodHandle direct, MethodHandles.Lookup lookup) {
        MethodHandleInfo info = lookup.revealDirect(direct);
        int kind = info.getReferenceKind();
        boolean field = kind == MethodHandleInfo.REF_getField || kind == MethodHandleInfo.REF_getStatic;
        MethodType type = info.getMethodType();
        String descriptor = field ? type.returnType().descriptorString() : type.toMethodDescriptorString();
        this.bound.add(new XaeroBindings.BoundMember(group, info.getDeclaringClass().getName().replace('.', '/'),
                info.getName(), descriptor, Modifier.isStatic(info.getModifiers()), field, false,
                field ? 0 : type.parameterCount()));
    }
}
