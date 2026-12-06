// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import net.dnlayu.fastboot.prefetch.cp.Helper;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * The privilege route ladder of path ML (design §7.2.1), run once on M0 at U1, owning nothing, before P exists. ML
 * launchers open {@code java.lang.invoke} only to {@code cpw.mods.securejarhandler}, so FastBoot obtains the JDK's
 * trusted lookup with the first rung that works:
 * <ol>
 *   <li><b>helper</b>: the CP {@code --add-opens} route ({@link Helper}), if a launcher happens to open the package to
 *       unnamed modules. Silent;</li>
 *   <li><b>ReflectionFactory</b> (the no-warning route): {@code sun.reflect.ReflectionFactory}'s
 *       {@code newConstructorForSerialization(Lookup.class, Lookup(Class, Class, int))} returns the JDK's own
 *       constructor made accessible inside {@code java.base}; {@code newInstance(Object.class, null, -1)} is a lookup
 *       with {@code IMPL_LOOKUP}'s three fields. No {@code sun.misc.Unsafe} method runs, so the JDK prints nothing;</li>
 *   <li><b>Unsafe</b> (fallback, C23): the JDK's parsed {@code --sun-misc-unsafe-memory-access} value and its
 *       once-per-JVM "warned" flag are read by plain reflection (no memory-access method, so no notice). Absent
 *       (21, 22), {@code ALLOW}, or {@code WARN} already warned: call silently. {@code WARN} not yet warned, or
 *       {@code DEBUG}: run {@code beforeNotice} (FastBoot's one friendly line, logged by {@code Prefetch}), then call;
 *       the JDK prints its notice right after. {@code DENY} or unreadable on 23+: skip the rung.</li>
 * </ol>
 * Every rung's result passes the shape check (C15) or the next rung is tried; any exception moves on. Java outside
 * 21-25 never reaches here (C1 runs first: the 26+ audit is pending). Never logs.
 */
public final class RouteLadder {
    public static final String HELPER = "helper";
    public static final String REFLECTION_FACTORY = "ReflectionFactory";
    public static final String UNSAFE = "Unsafe";

    /** Test hook: {@code -Dfastboot.test.mlRung=Unsafe} skips the earlier rungs (the forced-Unsafe arm of P1b). */
    static final String FORCE = "fastboot.test.mlRung";

    /** The ladder's outcome: the lookup (null = refuse) and what happened, for DEBUG and the tests. */
    public static final class Result {
        public MethodHandles.Lookup lookup;
        public String rung = "none";
        public final StringBuilder detail = new StringBuilder();
        /** The friendly line ran (the JDK was about to print its Unsafe notice). */
        public boolean friendlyLine;
        /** C23 state seen before the Unsafe rung: the option name ("absent" on 21/22) and the warned flag. */
        public String memoryAccess = "";
    }

    private RouteLadder() {
    }

    /** M0, U1: the trusted lookup through the first rung that works. {@code beforeNotice} may be null. */
    public static Result obtain(Runnable beforeNotice) {
        Result r = new Result();
        int feature = Runtime.version().feature();
        if (feature < 21 || feature > 25) {
            r.detail.append("C1: Java ").append(feature).append(" is not audited for path ML");
            return r;
        }
        String force = System.getProperty(FORCE, "");
        if (force.isEmpty() || force.equals(HELPER)) {
            try {
                if (accept(r, Helper.trustedLookup(), HELPER)) {
                    return r;
                }
            } catch (Exception | LinkageError e) {
                r.detail.append("helper: ").append(e).append("; ");
            }
        }
        if (force.isEmpty() || force.equals(REFLECTION_FACTORY)) {
            try {
                if (accept(r, viaReflectionFactory(), REFLECTION_FACTORY)) {
                    return r;
                }
            } catch (Exception | LinkageError e) {
                r.detail.append("ReflectionFactory: ").append(e).append("; ");
            }
        }
        if (force.isEmpty() || force.equals(UNSAFE)) {
            String option = memoryAccessOption();
            int warned = memoryAccessWarned();
            r.memoryAccess = option + (warned < 0 ? "" : warned == 1 ? ", warned" : ", not yet warned");
            boolean call;
            boolean notice;
            if (option.equals("absent") || option.equals("ALLOW")) {
                call = true;
                notice = false;
            } else if (option.equals("WARN")) {
                call = true;
                notice = warned != 1;
            } else if (option.equals("DEBUG")) {
                call = true;
                notice = true;
            } else {
                call = false; // DENY, unreadable, or an option FastBoot doesn't know
                notice = false;
            }
            if (!call) {
                r.detail.append("C23: Unsafe rung skipped (").append(r.memoryAccess).append("); ");
            } else {
                try {
                    if (notice && beforeNotice != null) {
                        r.friendlyLine = true;
                        beforeNotice.run();
                    }
                    if (accept(r, viaUnsafe(), UNSAFE)) {
                        return r;
                    }
                } catch (Exception | LinkageError e) {
                    r.detail.append("Unsafe: ").append(e).append("; ");
                }
            }
        }
        r.lookup = null;
        r.rung = "none";
        return r;
    }

    private static boolean accept(Result r, MethodHandles.Lookup l, String rung) {
        if (l != null && trusted(l)) {
            r.lookup = l;
            r.rung = rung;
            return true;
        }
        r.detail.append(rung).append(": ").append(l == null ? "unavailable" : "C15 shape check failed").append("; ");
        return false;
    }

    /** C15: the lookup is the JDK's trusted one (only a trusted lookup can resolve both members). */
    static boolean trusted(MethodHandles.Lookup l) {
        try {
            if (l.lookupClass() != Object.class || l.previousLookupClass() != null) {
                return false;
            }
            l.findVirtual(ClassLoader.class, "findLoadedClass", MethodType.methodType(Class.class, String.class));
            l.findVarHandle(Class.forName("java.lang.NamedPackage", false, null), "module", Module.class);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    static MethodHandles.Lookup viaReflectionFactory() throws Exception {
        Class<?> rfc = Class.forName("sun.reflect.ReflectionFactory", false, null);
        Object rf = rfc.getMethod("getReflectionFactory").invoke(null);
        Constructor<?> c = MethodHandles.Lookup.class.getDeclaredConstructor(Class.class, Class.class, int.class);
        Method m = rfc.getMethod("newConstructorForSerialization", Class.class, Constructor.class);
        Object made = m.invoke(rf, MethodHandles.Lookup.class, c);
        if (!(made instanceof Constructor)) {
            return null;
        }
        Object l = ((Constructor<?>) made).newInstance(Object.class, null, Integer.valueOf(-1));
        return l instanceof MethodHandles.Lookup ? (MethodHandles.Lookup) l : null;
    }

    static MethodHandles.Lookup viaUnsafe() throws Exception {
        Class<?> uc = Class.forName("sun.misc.Unsafe", false, null);
        Field uf = uc.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        Object u = uf.get(null);
        Field lf = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
        Object base = uc.getMethod("staticFieldBase", Field.class).invoke(u, lf);
        long off = ((Long) uc.getMethod("staticFieldOffset", Field.class).invoke(u, lf)).longValue();
        Object l = uc.getMethod("getObject", Object.class, long.class).invoke(u, base, Long.valueOf(off));
        return l instanceof MethodHandles.Lookup ? (MethodHandles.Lookup) l : null;
    }

    /** {@code sun.misc.Unsafe.MEMORY_ACCESS_OPTION} by plain reflection: "absent" (21, 22), its name, or "unreadable". */
    static String memoryAccessOption() {
        try {
            Field f = Class.forName("sun.misc.Unsafe", false, null).getDeclaredField("MEMORY_ACCESS_OPTION");
            f.setAccessible(true);
            Object v = f.get(null);
            return v instanceof Enum ? ((Enum<?>) v).name() : "unreadable";
        } catch (NoSuchFieldException e) {
            return "absent";
        } catch (Exception | LinkageError e) {
            return "unreadable";
        }
    }

    /** {@code sun.misc.Unsafe.memoryAccessWarned}: 1 true, 0 false, -1 absent or unreadable. */
    static int memoryAccessWarned() {
        try {
            Field f = Class.forName("sun.misc.Unsafe", false, null).getDeclaredField("memoryAccessWarned");
            f.setAccessible(true);
            return f.getBoolean(null) ? 1 : 0;
        } catch (Exception | LinkageError e) {
            return -1;
        }
    }
}
