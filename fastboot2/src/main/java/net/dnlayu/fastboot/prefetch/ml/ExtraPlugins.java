// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.cp.TierV;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * C6 on ML (design §7.4), M0 only. ModLauncher offers a class to every boot-layer launch plugin that selects it. The
 * five audited plugins ({@code mixin}, {@code runtimedistcleaner}, {@code runtime_enum_extender},
 * {@code accesstransformer}, {@code slf4jfixer}) are recognised by name AND exact class by {@link MlPath}; any other
 * plugin must pass the strict tier-V verifier with ML's SPI ({@link TierV#verify} in the {@code ML} world: JVMS 5.4.6
 * selection of {@code handlesClass(Type, boolean, String)}, falling back through ModLauncher's own default to the
 * 2-argument method). Then M0 evaluates each such plugin through the SPI call
 * {@code handlesClass(Type.getObjectType(y), false, "classloading")} for every list entry and FastBoot's probe (C24):
 * a non-empty phase set, or an exception, excludes that entry (Ad6). More than half the list excluded: off.
 *
 * <p>Coremods, Java ({@code ICoreMod}) and JS alike, and mods' {@code ITransformationService}s are not plugins: they
 * register {@code ITransformer}s in ModLauncher's {@code TransformStore}, which indexes every target by class name
 * ({@code classNeedsTransforming}); {@link MlPath} excludes those names (Ad6) and watches the set's size (R-row).
 */
final class ExtraPlugins {
    static final String SPI = "cpw.mods.modlauncher.serviceapi.ILaunchPluginService";

    /** What the classification produced. */
    static final class Result {
        Refusal refusal;
        final Set<String> excluded = new HashSet<String>();
        final List<TierV.Row> rows = new ArrayList<TierV.Row>();
        final StringBuilder summary = new StringBuilder();
    }

    private ExtraPlugins() {
    }

    /** {@code extras}: plugin name -> plugin, for every plugin that is not one of the five audited ones. */
    static Result classify(Map<String, Object> extras, String[] eval, int listSize, MethodHandles.Lookup impl,
            TierV.Access access) throws Throwable {
        Result res = new Result();
        if (extras.isEmpty()) {
            return res;
        }
        List<Object> verified = new ArrayList<Object>();
        for (Map.Entry<String, Object> e : extras.entrySet()) {
            Object p = e.getValue();
            TierV.Result v = TierV.verify(p, TierV.ML, access);
            if (v.refusal != null) {
                res.refusal = Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, jarName(p.getClass()),
                        "C6 tier V (ML launch plugin " + e.getKey() + ", " + p.getClass().getName() + "): " + v.refusal);
                return res;
            }
            res.rows.addAll(v.rows);
            verified.add(p);
            res.summary.append(res.summary.length() == 0 ? "" : ", ").append(e.getKey()).append("=V");
        }
        Object first = verified.get(0);
        ClassLoader spiLoader = spiLoaderOf(first.getClass());
        if (spiLoader == null) {
            res.refusal = Refusal.of(Refusal.Kind.COMPONENT, "ModLauncher", "C6: launch plugin SPI not found");
            return res;
        }
        Class<?> spi = Class.forName(SPI, false, spiLoader);
        Class<?> type = Class.forName("org.objectweb.asm.Type", false, spiLoader);
        MethodHandle typeOf = impl.findStatic(type, "getObjectType", MethodType.methodType(type, String.class));
        MethodHandle handles = impl.findVirtual(spi, "handlesClass",
                MethodType.methodType(java.util.EnumSet.class, type, boolean.class, String.class));
        for (String y : eval) {
            Object t = typeOf.invoke(y.replace('.', '/'));
            for (Object p : verified) {
                boolean sel;
                try {
                    Object phases = handles.invoke(p, t, false, "classloading");
                    sel = !(phases instanceof Set) || !((Set<?>) phases).isEmpty();
                } catch (VirtualMachineError err) {
                    throw err;
                } catch (Throwable x) {
                    sel = true; // an exception for an entry excludes it (C24)
                }
                if (sel) {
                    res.excluded.add(y);
                }
            }
        }
        if (listSize > 0 && res.excluded.size() * 2 > listSize) {
            res.refusal = Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, "several mods", "C24: extra launch plugins select "
                    + res.excluded.size() + " of " + listSize + " list entries (more than half)");
        }
        return res;
    }

    /** The loader that defines ModLauncher's plugin SPI as the plugin class sees it (its superinterfaces). */
    static ClassLoader spiLoaderOf(Class<?> c) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Class<?> i : k.getInterfaces()) {
                ClassLoader l = findSpi(i);
                if (l != null) {
                    return l;
                }
            }
        }
        return null;
    }

    private static ClassLoader findSpi(Class<?> i) {
        if (i.getName().equals(SPI)) {
            return i.getClassLoader();
        }
        for (Class<?> j : i.getInterfaces()) {
            ClassLoader l = findSpi(j);
            if (l != null) {
                return l;
            }
        }
        return null;
    }

    static String jarName(Class<?> c) {
        try {
            String s = c.getProtectionDomain().getCodeSource().getLocation().getPath();
            return s.substring(s.lastIndexOf('/', s.length() - 2) + 1);
        } catch (RuntimeException e) {
            return c.getName();
        }
    }
}
