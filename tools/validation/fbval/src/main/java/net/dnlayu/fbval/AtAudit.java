package net.dnlayu.fbval;

import net.minecraft.client.Minecraft;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * NeoForge (FML 10+) access-transformer audit: asks FML's AccessTransformerService engine (FastBoot's
 * cache proxy when installed, the original otherwise) for its target classes, loads each one through
 * the game class loader (so the transformation runs now if it has not yet) and fingerprints the
 * access flags of the class and of every declared field, method and constructor. Comparing the
 * fingerprints of a cache-on and a cache-off launch shows whether the cache changed any access
 * transformation. Run at the end of a launch: it loads classes the game may not have loaded.
 */
final class AtAudit {
    static final String CLASS_TRANSFORMER = "net.neoforged.fml.classloading.transformation.ClassTransformer";
    static final String PROCESSOR_SET = "net.neoforged.fml.classloading.transformation.ClassProcessorSet";
    static final String SERVICE = "net.neoforged.fml.common.asm.AccessTransformerService";
    static final String ENGINE_API = "net.neoforged.accesstransformer.api.AccessTransformerEngine";

    private AtAudit() {
    }

    static void run(Minecraft mc, Map<String, Object> out) {
        if (!"neoforge".equals(Val.loader)) {
            out.put("status", "skipped (not NeoForge)");
            Val.event("AT_AUDIT skipped (not NeoForge)");
            return;
        }
        try {
            ClassLoader game = Minecraft.class.getClassLoader();
            Object service = findService(game);
            if (service == null) {
                out.put("status", "no FML 10+ access-transformer service");
                Val.event("AT_AUDIT no FML 10+ access-transformer service");
                return;
            }
            Field engineField = fieldOfType(service.getClass(), ENGINE_API);
            Object engine = engineField.get(service);
            Method getTargets = engineField.getType().getMethod("getTargets");
            Set<?> targets = (Set<?>) getTargets.invoke(engine);
            Map<String, String> classes = new TreeMap<>();
            Map<String, String> access = new TreeMap<>();
            for (Object type : targets) {
                String name = (String) type.getClass().getMethod("getClassName").invoke(type);
                classes.put(name, fingerprint(name, game, false));
                access.put(name, fingerprint(name, game, true));
            }
            long errors = classes.values().stream().filter(v -> v.startsWith("ERR")).count();
            StringBuilder all = new StringBuilder();
            classes.forEach((k, v) -> all.append(k).append('=').append(v).append('\n'));
            String digest = sha256(all.toString());
            StringBuilder acc = new StringBuilder();
            access.forEach((k, v) -> acc.append(k).append('=').append(v).append('\n'));
            String accessDigest = sha256(acc.toString());
            out.put("status", "ok");
            out.put("engine_class", engine.getClass().getName());
            out.put("targets", classes.size());
            out.put("load_errors", errors);
            out.put("digest", digest);
            out.put("access_digest", accessDigest);
            out.put("classes", classes);
            out.put("classes_access", access);
            Val.event("AT_AUDIT targets=" + classes.size() + " load_errors=" + errors + " digest=" + digest
                    + " access_digest=" + accessDigest
                    + " engine=" + engine.getClass().getName());
        } catch (ReflectiveOperationException | RuntimeException e) {
            out.put("status", "failed: " + e);
            Val.problem("AT audit failed: " + e);
        }
    }

    /**
     * accessOnly: leave out members whose names Mixin generates ({@code $} in the name: handler$zza000$...,
     * localvar$..., lambda$..., whose counters follow class-loading order and so differ between launches)
     * and synthetic members; what an access transformer changes is the flags of the remaining, named ones.
     */
    static String fingerprint(String name, ClassLoader loader, boolean accessOnly) {
        try {
            Class<?> c = Class.forName(name, false, loader);
            List<String> members = new ArrayList<>();
            for (Field f : c.getDeclaredFields()) {
                if (accessOnly && (f.isSynthetic() || f.getName().contains("$"))) {
                    continue;
                }
                members.add("F " + f.getName() + " " + f.getType().getName() + " " + Integer.toHexString(f.getModifiers()));
            }
            for (Method m : c.getDeclaredMethods()) {
                if (accessOnly && (m.isSynthetic() || m.getName().contains("$"))) {
                    continue;
                }
                members.add("M " + m.getName() + Arrays.toString(m.getParameterTypes()) + m.getReturnType().getName()
                        + " " + Integer.toHexString(m.getModifiers()));
            }
            for (Constructor<?> k : c.getDeclaredConstructors()) {
                members.add("C " + Arrays.toString(k.getParameterTypes()) + " " + Integer.toHexString(k.getModifiers()));
            }
            Collections.sort(members);
            return Integer.toHexString(c.getModifiers()) + " n=" + members.size() + " "
                    + sha256(String.join("\n", members)).substring(0, 16);
        } catch (Throwable t) {
            String msg = String.valueOf(t.getMessage());
            return "ERR " + t.getClass().getName() + ": " + (msg.length() > 120 ? msg.substring(0, 120) : msg);
        }
    }

    static Object findService(ClassLoader start) throws ReflectiveOperationException {
        for (ClassLoader loader = start; loader != null; loader = loader.getParent()) {
            Field transformerField = fieldOfType(loader.getClass(), CLASS_TRANSFORMER);
            if (transformerField == null) {
                continue;
            }
            Object transformer = transformerField.get(loader);
            Field setField = transformer == null ? null : fieldOfType(transformer.getClass(), PROCESSOR_SET);
            Object set = setField == null ? null : setField.get(transformer);
            Field listField = set == null ? null : fieldOfType(set.getClass(), "java.util.List");
            Object list = listField == null ? null : listField.get(set);
            if (list instanceof List<?> processors) {
                for (Object p : processors) {
                    if (p != null && p.getClass().getName().equals(SERVICE)) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    static Field fieldOfType(Class<?> owner, String typeName) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType().getName().equals(typeName)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
