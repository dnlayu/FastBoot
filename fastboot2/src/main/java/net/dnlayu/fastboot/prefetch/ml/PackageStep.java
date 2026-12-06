// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import java.lang.invoke.MethodHandle;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/**
 * The package step of path ML. SecureJarHandler defines a package under
 * {@code synchronized (classLoader)}, which is not a leaf (any mod may hold the loader's monitor while it loads
 * classes). P runs SJH's own code, with the game's own arguments, as the LAST step of phase A, owning nothing:
 * <ul>
 *   <li>{@link #define}: if {@code target.getDefinedPackage(pkg(Y))} is null, SJH's package-private static
 *       {@code ProtectionDomainHelper.tryDefinePackage(target, Y, manifest, attrs, define)}. It re-checks under the
 *       monitor, so when P and a game thread race on the same package exactly one defines it and the other gets that
 *       {@code Package}. {@code manifest} is the module's own final {@code Jar.manifest} (the object the game passes,
 *       reached through the same {@code resolvedRoots} entry), {@code attrs} = {@link AttrFn} (the game's lambda
 *       {@code t -> manifest.getAttributes(t)} as a plain class), {@code define} = {@link DefFn} (the game's
 *       {@code this::definePackage}: SJH's private {@code ModuleClassLoader.definePackage(String[])}, whose seal base
 *       is always null). The same function with the same inputs gives the same {@code Package}: the six attributes, no
 *       sealing, the TCL as loader, its unnamed module until bound;</li>
 *   <li>{@link #bind}: after P's define, in phase B under L(Y), SJH's {@code trySetPackageModule(c.getPackage(),
 *       c.getModule())}, exactly what {@code ModuleClassLoader.readerToClass} does after its own define.</li>
 * </ul>
 * Inside the monitor P runs only JDK code on the exact JDK {@code Manifest}/{@code Attributes} classes (R4 fix 3,
 * checked at U6), FastBoot's two function classes and SJH's {@code definePackage(String[])} on an audited loader class
 * (C25), all linked on M0 by the U4 dry run: it waits only for CHM bins (leaves). Nothing that can stop or defer P sits
 * between this step and phase B (§7.6). No lambdas: the functions are plain classes (R4 finding 4).
 */
public final class PackageStep {
    private final MethodHandle tryDefinePackage;   // (Object, Object, Object, Object, Object) Object
    private final MethodHandle trySetPackageModule; // (Object, Object) void

    PackageStep(MethodHandle tryDefinePackage, MethodHandle trySetPackageModule) {
        this.tryDefinePackage = tryDefinePackage;
        this.trySetPackageModule = trySetPackageModule;
    }

    /** {@code Y.substring(0, Y.lastIndexOf('.'))}: SJH's own package-name function (Y is never in the unnamed package). */
    static String packageOf(String name) {
        int d = name.lastIndexOf('.');
        return d <= 0 ? null : name.substring(0, d);
    }

    /**
     * Phase A, last step, owning nothing: the package of {@code name} in {@code target} exists afterwards (defined by
     * whoever got the monitor first). Returns true when this call found it undefined (P ran SJH's step).
     */
    boolean define(ClassLoader target, String name, Manifest manifest, AttrFn attrs, DefFn def) throws Throwable {
        if (target.getDefinedPackage(packageOf(name)) != null) {
            return false;
        }
        Object p = (Object) tryDefinePackage.invokeExact((Object) target, (Object) name, (Object) manifest, (Object) attrs,
                (Object) def);
        return p != null;
    }

    /** Phase B, under L(Y), right after the define: SJH's own module binding of the class's package. */
    void bind(Class<?> defined) throws Throwable {
        trySetPackageModule.invokeExact((Object) defined.getPackage(), (Object) defined.getModule());
    }

    /**
     * U4 pre-warm (P3b, G3), on M0 after the dry run: both SJH handles and the define function's, through P's call
     * sites, changing nothing. {@code probe}'s package already exists in FastBoot's own {@code probeLoader} (the dry
     * run's package step defined it), so SJH's {@code tryDefinePackage} returns it before its monitor; the probe class's
     * package is already bound to its named module, so {@code trySetPackageModule} reads and returns; {@code def}
     * (on {@code probeLoader}) fails with the JDK's "already defined" check before any change.
     */
    void prewarm(ClassLoader probeLoader, String probe, Manifest manifest, AttrFn attrs, DefFn def, Class<?> defined)
            throws Throwable {
        Package pk = defined.getPackage();
        Module module = defined.getModule();
        for (int i = 0; i < net.dnlayu.fastboot.prefetch.core.Adapter.PREWARM_ROUNDS; i++) {
            Object p = (Object) tryDefinePackage.invokeExact((Object) probeLoader, (Object) probe, (Object) manifest,
                    (Object) attrs, (Object) def);
            trySetPackageModule.invokeExact((Object) pk, (Object) module);
        }
        def.prewarm(packageOf(probe));
    }

    /** The game's {@code t -> modroot.jar().getManifest().getAttributes(t)} (raw entries, {@code ModuleClassLoader:194}). */
    public static final class AttrFn implements Function<String, Attributes> {
        final Manifest manifest;

        AttrFn(Manifest manifest) {
            this.manifest = manifest;
        }

        @Override
        public Attributes apply(String t) {
            return manifest == null ? null : manifest.getAttributes(t);
        }
    }

    /** The game's {@code this::definePackage}: SJH's private {@code ModuleClassLoader.definePackage(String[])} on the loader. */
    public static final class DefFn implements Function<String[], Package> {
        final MethodHandle definePackage; // (Object, Object) Object, bound to nothing
        final ClassLoader loader;

        DefFn(MethodHandle definePackage, ClassLoader loader) {
            this.definePackage = definePackage;
            this.loader = loader;
        }

        @Override
        public Package apply(String[] args) {
            try {
                return (Package) (Object) definePackage.invokeExact((Object) loader, (Object) args);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** U4 pre-warm: {@code pkg} exists in {@link #loader} (FastBoot's probe loader), so each call fails unchanged. */
        void prewarm(String pkg) throws Throwable {
            String[] args = {pkg, null, null, null, null, null, null};
            for (int i = 0; i < net.dnlayu.fastboot.prefetch.core.Adapter.PREWARM_ROUNDS; i++) {
                try {
                    Package p = (Package) (Object) definePackage.invokeExact((Object) loader, (Object) args);
                    throw new IllegalStateException("pre-warm: package " + pkg + " was not defined yet");
                } catch (IllegalArgumentException expected) {
                    // ClassLoader.definePackage: "already defined"
                }
            }
        }
    }
}
