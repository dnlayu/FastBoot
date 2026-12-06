package net.dnlayu.fbprobe.neoforge;

import net.dnlayu.fbprobe.LightProbe;
import net.dnlayu.fbprobe.LoaderInfo;
import net.neoforged.fml.common.Mod;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * NeoForge entry point. The mod list is read reflectively by method name (NeoForge is not
 * obfuscated), so the jar survives FML's 21.10 rework without a compile-time IModInfo type.
 */
@Mod("fbprobe")
public final class ProbeNeoForge {
    public ProbeNeoForge() {
        LightProbe.loader = new LoaderInfo() {
            @Override
            public String name() {
                return "neoforge";
            }

            @Override
            public Map<String, String> mods() {
                Map<String, String> out = new TreeMap<>();
                try {
                    Object modList = Class.forName("net.neoforged.fml.ModList").getMethod("get").invoke(null);
                    List<?> mods = (List<?>) call(modList, "getMods");
                    for (Object info : mods) {
                        out.put(String.valueOf(call(info, "getModId")), String.valueOf(call(info, "getVersion")));
                    }
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("ModList: " + e, e);
                }
                return out;
            }
        };
        LightProbe.onInit();
    }

    /** obj.name() through the first public class or interface that declares it (module-safe). */
    private static Object call(Object obj, String name) throws ReflectiveOperationException {
        java.util.ArrayDeque<Class<?>> queue = new java.util.ArrayDeque<>();
        queue.add(obj.getClass());
        ReflectiveOperationException last = new NoSuchMethodException(obj.getClass().getName() + "." + name);
        while (!queue.isEmpty()) {
            Class<?> c = queue.poll();
            if (java.lang.reflect.Modifier.isPublic(c.getModifiers())) {
                try {
                    return c.getMethod(name).invoke(obj);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    last = e instanceof ReflectiveOperationException r ? r : new ReflectiveOperationException(e);
                }
            }
            queue.addAll(java.util.Arrays.asList(c.getInterfaces()));
            if (c.getSuperclass() != null) {
                queue.add(c.getSuperclass());
            }
        }
        throw last;
    }
}
