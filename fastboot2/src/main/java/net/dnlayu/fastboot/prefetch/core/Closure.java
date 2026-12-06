// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.nio.charset.StandardCharsets;

/**
 * U4 (design §3.2; R4 finding 4): before P exists, M0 loads and initialises every class P can execute, so no class is
 * ever loaded through the game loader's full path (Mixin, transforms) on P.
 * <ul>
 *   <li>FastBoot's part is static: {@code prefetch/closure-<path>.txt} is generated at build time by
 *       {@code tools/prefetch/closure/ClosureTool.java}, which walks the constant pools from P's entry points
 *       ({@link PLoop} and the path's adapter) over FastBoot classes; CI fails when the shipped list differs from the
 *       walk, when the walk leaves {@code prefetch/**}, or when any class in {@code prefetch/**} uses
 *       {@code invokedynamic}.</li>
 *   <li>The JDK's part: every {@code Throwable} the define path can construct (§8 row 14 plus R4 finding 7's
 *       super-type checks), so no exception class is initialised on P.</li>
 * </ul>
 * One of the files allowed to call {@code Class.forName(name, true, loader)} (M0 only).
 */
public final class Closure {
    /** §8 row 14 and R4 finding 7, plus the exceptions P's own code and JDK jar/zip code can throw on P. */
    static final String[] JDK_CLASSES = {
            "java.lang.ClassFormatError", "java.lang.UnsupportedClassVersionError", "java.lang.LinkageError",
            "java.lang.NoClassDefFoundError", "java.lang.ClassCircularityError", "java.lang.SecurityException",
            "java.lang.IncompatibleClassChangeError", "java.lang.IllegalAccessError", "java.lang.VerifyError",
            "java.lang.ClassNotFoundException", "java.lang.IllegalArgumentException", "java.lang.IllegalStateException",
            "java.lang.NullPointerException", "java.lang.ClassCastException", "java.lang.IndexOutOfBoundsException",
            "java.lang.ArrayIndexOutOfBoundsException", "java.lang.StringIndexOutOfBoundsException",
            "java.lang.NegativeArraySizeException", "java.lang.ArithmeticException", "java.lang.InterruptedException",
            "java.lang.StackOverflowError", "java.lang.OutOfMemoryError", "java.lang.InternalError",
            "java.lang.invoke.WrongMethodTypeException", "java.util.ConcurrentModificationException",
            "java.util.NoSuchElementException", "java.io.IOException", "java.io.UncheckedIOException",
            "java.io.EOFException", "java.io.FileNotFoundException", "java.nio.file.NoSuchFileException",
            "java.util.zip.ZipException", "java.util.zip.DataFormatException", "java.util.jar.JarException",
            // P3b (G3 item 2): ConcurrentHashMap's contention and resize paths (P's own maps, the loaders' lock maps,
            // FML's statistics map) initialise these on first use; P3 saw CounterCell initialised on P (trivial, no
            // <clinit>). ThreadLocalRandom is the probe source of CounterCell striping.
            "java.util.concurrent.ConcurrentHashMap$CounterCell", "java.util.concurrent.ConcurrentHashMap$ForwardingNode",
            "java.util.concurrent.ConcurrentHashMap$ReservationNode", "java.util.concurrent.ConcurrentHashMap$TreeBin",
            "java.util.concurrent.ConcurrentHashMap$TreeNode", "java.util.concurrent.ThreadLocalRandom",
            // P's idle wait (Thread.sleep, JDK 21+) initialises the JFR sleep event class on first use
            "jdk.internal.event.ThreadSleepEvent"};

    private Closure() {
    }

    /** The resource name for a path kind. */
    public static String resource(String pathKind) {
        String key = pathKind.startsWith("ML") ? "ml" : pathKind.toLowerCase(java.util.Locale.ROOT);
        return "prefetch/closure-" + key + ".txt";
    }

    /**
     * M0 (ML, U6): initialise allow-listed component classes P runs through method handles (the game's ASM core and
     * tree packages for Ad9′'s parse), so a parse on P loads or initialises nothing. Null, or a refusal.
     */
    public static Refusal initialiseClasses(ClassLoader loader, java.util.List<String> names) {
        for (String name : names) {
            try {
                Class.forName(name, true, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                return Refusal.of(Refusal.Kind.INTERNAL, "component class " + name, "U4: " + e);
            }
        }
        return null;
    }

    /** The classes directly in package {@code dir} of a jar (no subpackages, no module-info). False if unreadable. */
    public static boolean classesIn(java.nio.file.Path jar, String dir, java.util.List<String> out) {
        if (jar == null) {
            return false;
        }
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile(), false)) {
            java.util.Enumeration<java.util.jar.JarEntry> es = jf.entries();
            while (es.hasMoreElements()) {
                String n = es.nextElement().getName();
                if (n.startsWith(dir) && n.endsWith(".class") && n.indexOf('/', dir.length()) < 0
                        && !n.endsWith("module-info.class") && !n.endsWith("package-info.class")) {
                    out.add(n.substring(0, n.length() - 6).replace('/', '.'));
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** M0: initialise FastBoot's static closure for this path and the JDK part. Null, or a refusal. */
    public static Refusal initialise(String pathKind, String[] extraJdkClasses) {
        byte[] raw = Env.ownResource(resource(pathKind));
        if (raw == null) {
            return Refusal.of(Refusal.Kind.INTERNAL, "closure list missing", "U4: " + resource(pathKind));
        }
        ClassLoader own = Closure.class.getClassLoader();
        String text = new String(raw, StandardCharsets.UTF_8);
        int count = 0;
        for (String line : text.split("\n")) {
            String name = line.trim();
            if (name.isEmpty() || name.startsWith("#")) {
                continue;
            }
            try {
                Class.forName(name, true, own);
                count++;
            } catch (ClassNotFoundException | LinkageError e) {
                return Refusal.of(Refusal.Kind.INTERNAL, "closure class " + name, "U4: " + e);
            }
        }
        if (count == 0) {
            return Refusal.of(Refusal.Kind.INTERNAL, "closure list empty", "U4: " + resource(pathKind));
        }
        String[][] lists = {JDK_CLASSES, extraJdkClasses == null ? new String[0] : extraJdkClasses};
        for (String[] list : lists) {
            for (String name : list) {
                try {
                    Class.forName(name, true, null);
                } catch (ClassNotFoundException | LinkageError e) {
                    return Refusal.of(Refusal.Kind.INTERNAL, "JDK class " + name, "U4: " + e);
                }
            }
        }
        return null;
    }
}
