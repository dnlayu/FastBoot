// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;

/**
 * The tier-A pin format (pins the whole nested coremod jar by SHA-256). Shared core
 * so the CP path (P2b) and the weekly upkeep job (P2d) read one format; P2a ships the format, the parser and the
 * checks, with an empty {@code prefetch/tier-a.txt}.
 * <pre>
 *   pin      &lt;id&gt;  &lt;nested jar name&gt;  &lt;coremod class (binary name)&gt;
 *   build    &lt;id&gt;  &lt;label&gt;  ... one line per audited build (the upkeep job's record)
 *   entry    &lt;id&gt;  &lt;set&gt;  &lt;entry name&gt;  &lt;sha256&gt;    every .class of the nested jar plus the services files
 *   element  &lt;id&gt;  &lt;set&gt;  &lt;binary class name&gt;           allowed runtime classes of the transformer elements
 *   target   &lt;id&gt;  &lt;set&gt;  &lt;binary class name&gt;           census: the classes the set's processors select (C18)
 * </pre>
 * A "set" is one audited file set (several builds can share one). A nested jar matches a set when its {@code .class}
 * entries and pinned non-class entries ({@code META-INF/services/...}) are exactly the set's entries with equal hashes:
 * no extra class, none missing, none different. Any change, however small, is a new set and needs a review (the
 * weekly job opens an issue). At runtime the element check requires every transformer element's runtime class to be
 * one of the set's element classes, defined by the coremod's own loader (third-party providers excluded).
 */
public final class Pins {
    public static final String RESOURCE = "prefetch/tier-a.txt";

    /** One pinned coremod. */
    public static final class Pin {
        public final String id;
        public final String nestedJar;
        public final String coremodClass;
        /** set -> (entry -> sha256). */
        final Map<String, Map<String, String>> sets = new LinkedHashMap<String, Map<String, String>>();
        /** set -> element class names. */
        final Map<String, Set<String>> elements = new HashMap<String, Set<String>>();
        /** set -> census of selected classes (NeoForge's own coremods, C18). */
        final Map<String, Set<String>> targets = new HashMap<String, Set<String>>();

        Pin(String id, String nestedJar, String coremodClass) {
            this.id = id;
            this.nestedJar = nestedJar;
            this.coremodClass = coremodClass;
        }
    }

    public final Map<String, Pin> pins = new LinkedHashMap<String, Pin>();

    public static Pins parse(String text) {
        Pins p = new Pins();
        for (String line : text.split("\n")) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t");
            if (f[0].equals("pin") && f.length >= 4) {
                p.pins.put(f[1], new Pin(f[1], f[2], f[3]));
            } else if (f[0].equals("entry") && f.length >= 5) {
                Pin pin = p.pins.get(f[1]);
                if (pin != null) {
                    Map<String, String> set = pin.sets.get(f[2]);
                    if (set == null) {
                        set = new HashMap<String, String>();
                        pin.sets.put(f[2], set);
                    }
                    set.put(f[3], f[4]);
                }
            } else if ((f[0].equals("element") || f[0].equals("target")) && f.length >= 4) {
                Pin pin = p.pins.get(f[1]);
                if (pin != null) {
                    Map<String, Set<String>> by = f[0].equals("element") ? pin.elements : pin.targets;
                    Set<String> s = by.get(f[2]);
                    if (s == null) {
                        s = new HashSet<String>();
                        by.put(f[2], s);
                    }
                    s.add(f[3]);
                }
            }
        }
        return p;
    }

    public static Pins load() {
        byte[] raw = Env.ownResource(RESOURCE);
        return parse(raw == null ? "" : new String(raw, StandardCharsets.UTF_8));
    }

    /** Whether an entry of the nested jar is covered by the whole-jar pin (classes and service files). */
    public static boolean pinned(String entry) {
        return entry.endsWith(".class") || entry.startsWith("META-INF/services/");
    }

    /**
     * Whole-jar check (R4 fix 1): the nested jar's bytes match one audited set exactly. Returns the set name, or
     * null when the jar is not an audited build.
     */
    public String matchJar(String id, byte[] nestedJarBytes) throws IOException {
        Pin pin = pins.get(id);
        if (pin == null) {
            return null;
        }
        Map<String, String> actual = new HashMap<String, String>();
        try (JarInputStream in = new JarInputStream(new ByteArrayInputStream(nestedJarBytes), false)) {
            JarEntry e;
            while ((e = in.getNextJarEntry()) != null) {
                if (!e.isDirectory() && pinned(e.getName())) {
                    if (actual.put(e.getName(), Sha256.hexOf(in.readAllBytes())) != null) {
                        return null; // a duplicate entry is never an audited build
                    }
                }
            }
        }
        return matchEntries(id, actual);
    }

    /**
     * Whole-jar check on already hashed entries ({@code entry -> sha256} for every pinned entry of the jar, see
     * {@link #pinned}): the set name, or null when no audited set equals it exactly.
     */
    public String matchEntries(String id, Map<String, String> actual) {
        Pin pin = pins.get(id);
        if (pin == null) {
            return null;
        }
        for (Map.Entry<String, Map<String, String>> set : pin.sets.entrySet()) {
            if (set.getValue().equals(actual)) {
                return set.getKey();
            }
        }
        return null;
    }

    /** The census of a set (C18), or null. */
    public Set<String> targets(String id, String set) {
        Pin pin = pins.get(id);
        return pin == null ? null : pin.targets.get(set);
    }

    /** The coremod class of a pin, or null. */
    public String coremodClass(String id) {
        Pin pin = pins.get(id);
        return pin == null ? null : pin.coremodClass;
    }

    /**
     * Element check (R4 fix 1, at M0): every transformer element's runtime class is one of the set's element classes
     * and was defined by {@code coremodLoader}. Returns null when all pass, else the first offending class name.
     */
    public String checkElements(String id, String set, Object[] elements, ClassLoader coremodLoader) {
        Pin pin = pins.get(id);
        Set<String> allowed = pin == null ? null : pin.elements.get(set);
        if (allowed == null) {
            return "<no element list>";
        }
        for (Object o : elements) {
            Class<?> c = o == null ? null : o.getClass();
            if (c == null || !allowed.contains(c.getName()) || c.getClassLoader() != coremodLoader) {
                return c == null ? "null" : c.getName();
            }
        }
        return null;
    }

    /** For the upkeep tooling: the pinned entries of a set, sorted. */
    public List<String> entries(String id, String set) {
        Pin pin = pins.get(id);
        List<String> out = new ArrayList<String>();
        if (pin != null && pin.sets.containsKey(set)) {
            out.addAll(pin.sets.get(set).keySet());
            java.util.Collections.sort(out);
        }
        return out;
    }
}
