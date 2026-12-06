// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import net.dnlayu.fastboot.prefetch.core.Pins;
import net.dnlayu.fastboot.prefetch.core.Sha256;

import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleReader;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Tier A (pins the whole nested coremod jar by SHA-256). On M0, for a processor
 * whose runtime class is a pinned coremod class:
 * <ol>
 *   <li>every {@code .class} and {@code META-INF/services/*} entry of the jar the class was loaded from equals one
 *       audited set exactly (nothing extra, missing or different; {@link Pins#matchEntries});</li>
 *   <li>the runtime checks of the hand proof: {@code targets} is exactly a {@code java.util.HashSet} of Strings,
 *       {@code transformer} is exactly the pinned {@code JechClassTransformer} defined by the coremod's loader, its
 *       {@code transformers} is exactly a {@code java.util.ArrayList}, and EVERY element's runtime class is one of the
 *       set's {@code Transformer} providers defined by the coremod's own loader (third-party providers excluded,
 *       {@link Pins#checkElements}); each element's {@code targets} field, where it has one, holds a JDK collection
 *       (what its {@code targetClasses()} returns in every audited set);</li>
 *   <li>rule N (checked by the caller); the SPI evaluation (C24) and the R-rows (identity and size of {@code targets})
 *       are the caller's.</li>
 * </ol>
 * The same whole-jar reader identifies NeoForge's own nested coremods jar for C18 ({@link #jarEntries}).
 */
final class TierA {
    static final String JECH = "jecharacters-coremod";
    static final String JECH_TRANSFORMER = "me.towdium.jecharacters.asm.JechClassTransformer";

    private TierA() {
    }

    /**
     * {@code entry -> sha256} for every pinned entry ({@link Pins#pinned}, plus {@code extraSuffix} when not null) of
     * the module or jar {@code c} was loaded from; null when that jar can't be enumerated (refuse).
     */
    static Map<String, String> jarEntries(Class<?> c, String extraSuffix) throws IOException {
        Module m = c.getModule();
        if (m.isNamed() && m.getLayer() != null) {
            Optional<ResolvedModule> rm = m.getLayer().configuration().findModule(m.getName());
            if (!rm.isPresent()) {
                return null;
            }
            Map<String, String> out = new HashMap<String, String>();
            ModuleReader r = rm.get().reference().open();
            try {
                Stream<String> names = r.list();
                try {
                    Iterator<String> it = names.iterator();
                    while (it.hasNext()) {
                        String e = it.next();
                        if (e.endsWith("/") || !wanted(e, extraSuffix)) {
                            continue;
                        }
                        Optional<InputStream> in = r.open(e);
                        if (!in.isPresent()) {
                            return null;
                        }
                        InputStream s = in.get();
                        try {
                            out.put(e, Sha256.hexOf(s.readAllBytes()));
                        } finally {
                            s.close();
                        }
                    }
                } finally {
                    names.close();
                }
            } finally {
                r.close();
            }
            return out;
        }
        CodeSource cs = c.getProtectionDomain().getCodeSource();
        URL u = cs == null ? null : cs.getLocation();
        if (u == null || !"file".equals(u.getProtocol())) {
            return null;
        }
        Path p;
        try {
            p = Paths.get(u.toURI());
        } catch (Exception e) {
            return null;
        }
        if (!Files.isRegularFile(p)) {
            return null;
        }
        Map<String, String> out = new HashMap<String, String>();
        JarFile jf = new JarFile(p.toFile(), false);
        try {
            Enumeration<JarEntry> es = jf.entries();
            while (es.hasMoreElements()) {
                JarEntry e = es.nextElement();
                if (e.isDirectory() || !wanted(e.getName(), extraSuffix)) {
                    continue;
                }
                InputStream s = jf.getInputStream(e);
                try {
                    if (out.put(e.getName(), Sha256.hexOf(s.readAllBytes())) != null) {
                        return null;
                    }
                } finally {
                    s.close();
                }
            }
        } finally {
            jf.close();
        }
        return out;
    }

    static boolean wanted(String entry, String extraSuffix) {
        return Pins.pinned(entry) || extraSuffix != null && entry.endsWith(extraSuffix);
    }

    /**
     * Tier A for JustEnoughCharacters' {@code JechCoreMod}: the matched set, or throws {@link TierV.Reject} with the
     * reason. {@code access} reads the mod's private fields.
     */
    static String checkJech(Object p, Pins pins, TierV.Access access) throws TierV.Reject {
        Class<?> c = p.getClass();
        ClassLoader own = c.getClassLoader();
        String set;
        try {
            Map<String, String> entries = jarEntries(c, null);
            if (entries == null) {
                throw new TierV.Reject("coremod jar of " + c.getName() + " can't be read as a whole");
            }
            set = pins.matchEntries(JECH, entries);
        } catch (IOException e) {
            throw new TierV.Reject("coremod jar unreadable: " + e);
        }
        if (set == null) {
            throw new TierV.Reject("not an audited JustEnoughCharacters build (no pinned set matches the whole jar)");
        }
        Object targets = read(access, p, "targets");
        if (targets == null || targets.getClass() != java.util.HashSet.class) {
            throw new TierV.Reject("targets is " + (targets == null ? "null" : targets.getClass().getName()));
        }
        for (Object o : (Collection<?>) targets) {
            if (!(o instanceof String)) {
                throw new TierV.Reject("targets holds a " + (o == null ? "null" : o.getClass().getName()));
            }
        }
        Object tr = read(access, p, "transformer");
        if (tr == null || !tr.getClass().getName().equals(JECH_TRANSFORMER) || tr.getClass().getClassLoader() != own) {
            throw new TierV.Reject("transformer is " + (tr == null ? "null" : tr.getClass().getName()));
        }
        Object list = read(access, tr, "transformers");
        if (list == null || list.getClass() != java.util.ArrayList.class) {
            throw new TierV.Reject("transformers is " + (list == null ? "null" : list.getClass().getName()));
        }
        Object[] elements = ((List<?>) list).toArray();
        String bad = pins.checkElements(JECH, set, elements, own);
        if (bad != null) {
            throw new TierV.Reject("transformer element " + bad + " is not one of the audited providers");
        }
        for (Object e : elements) {
            for (Class<?> k = e.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    if (!f.getName().equals("targets")) {
                        continue;
                    }
                    Object v;
                    try {
                        v = java.lang.reflect.Modifier.isStatic(f.getModifiers())
                                ? (Object) access.lookup(k).unreflectGetter(f).invoke()
                                : (Object) access.lookup(k).unreflectGetter(f).invoke(e);
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                        throw new TierV.Reject("cannot read " + k.getName() + ".targets: " + t);
                    }
                    if (v == null || v.getClass().getClassLoader() != null || !v.getClass().getName().startsWith("java.util.")) {
                        throw new TierV.Reject(k.getName() + ".targets is " + (v == null ? "null" : v.getClass().getName()));
                    }
                }
            }
        }
        return set;
    }

    /** A declared instance field of {@code o}'s class or a superclass, through the access lookup. */
    static Object read(TierV.Access access, Object o, String name) throws TierV.Reject {
        for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getName().equals(name) && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    try {
                        return (Object) access.lookup(k).unreflectGetter(f).invoke(o);
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                        throw new TierV.Reject("cannot read " + k.getName() + "." + name + ": " + t);
                    }
                }
            }
        }
        throw new TierV.Reject("no field " + name + " in " + o.getClass().getName());
    }
}
