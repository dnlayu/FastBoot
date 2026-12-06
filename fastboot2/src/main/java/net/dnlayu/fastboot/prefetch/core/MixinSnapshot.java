// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * C4 (design §3.5): on M0, owning nothing, FastBoot enters the {@code MixinProcessor} monitor (the innermost of the
 * game's Mixin monitors on every path) and only reads fields and copies collections. The freeze holds when the phase
 * is DEFAULT, the processor's environment is the current one, at least one class was transformed (FastBoot's own
 * {@code Main} mixin guarantees it) and there is no error state; then the copy equals what Mixin selects for the
 * rest of the run (freeze lemma, FabricMC Mixin 0.14.0-0.17.5). Reflection only: no compile-time Mixin internals.
 */
public final class MixinSnapshot {
    public MixinReplica replica;
    public Refusal refusal;
    public int configs;

    private MixinSnapshot() {
    }

    public static MixinSnapshot take(Adapter adapter) throws Throwable {
        MixinSnapshot s = new MixinSnapshot();
        Object transformer = adapter.mixinTransformer();
        if (transformer == null) {
            s.refusal = Refusal.of(Refusal.Kind.MIXIN, "no Mixin transformer");
            return s;
        }
        ClassLoader ml = transformer.getClass().getClassLoader();
        Class<?> envClass = Class.forName("org.spongepowered.asm.mixin.MixinEnvironment", false, ml);
        // Every call and field read goes through the path's lookup (P2a open issue): on NeoForge, Mixin is a named
        // module whose internal packages are not exported, and the public API can hide behind non-public classes.
        Object current = call(adapter, envClass.getMethod("getCurrentEnvironment"), null);
        Object active = call(adapter, envClass.getMethod("getActiveTransformer"), current);
        if (active != transformer) {
            s.refusal = Refusal.of(Refusal.Kind.MIXIN, "another Mixin transformer is active",
                    "C5: active transformer " + (active == null ? "null" : active.getClass().getName()));
            return s;
        }
        Object level = call(adapter, envClass.getMethod("getCompatibilityLevel"), null);
        Class<?> features = Class.forName("org.spongepowered.asm.util.LanguageFeatures", false, ml);
        java.lang.reflect.Field miiField = features.getField("METHODS_IN_INTERFACES");
        int mii = (Integer) adapter.lookup(features).unreflectGetter(miiField).invoke();
        Method supports = level.getClass().getMethod("supports", int.class);
        boolean methodsInInterfaces = (Boolean) call(adapter, supports, level, Integer.valueOf(mii));

        Object processor = read(adapter, transformer, "processor");
        Set<String> targets = new HashSet<String>();
        List<String> packages = new java.util.ArrayList<String>();
        Set<String> nestHosts = new HashSet<String>();
        Set<String> accessors = new HashSet<String>();
        Set<String> synthetic = new HashSet<String>();
        String phase;
        boolean envCurrent;
        int count;
        boolean error;
        synchronized (processor) {
            Object penv = read(adapter, processor, "currentEnvironment");
            envCurrent = penv == current;
            Object ph = penv == null ? null : call(adapter, penv.getClass().getMethod("getPhase"), penv);
            phase = String.valueOf(ph);
            count = (Integer) read(adapter, processor, "transformedCount");
            error = (Boolean) read(adapter, processor, "errorState");
            for (Object cfg : (Collection<?>) read(adapter, processor, "configs")) {
                s.configs++;
                String pkg = (String) read(adapter, cfg, "mixinPackage");
                if (pkg != null && !pkg.isEmpty()) {
                    packages.add(pkg.replace('/', '.'));
                }
                addAll(targets, ((Map<?, ?>) read(adapter, cfg, "mixinMapping")).keySet());
            }
            for (Object cp : (Collection<?>) read(adapter, processor, "coprocessors")) {
                String n = cp.getClass().getName();
                if (n.equals("org.spongepowered.asm.mixin.transformer.MixinCoprocessorNestHost")) {
                    addAll(nestHosts, ((Map<?, ?>) read(adapter, cp, "nestHosts")).keySet());
                } else if (n.equals("org.spongepowered.asm.mixin.transformer.MixinCoprocessorAccessor")) {
                    if (methodsInInterfaces) {
                        addAll(accessors, ((Map<?, ?>) read(adapter, cp, "accessorMixins")).keySet());
                    }
                } else if (n.equals("org.spongepowered.asm.mixin.transformer.MixinCoprocessorSyntheticInner")) {
                    addAll(synthetic, (Collection<?>) read(adapter, cp, "syntheticInnerClasses"));
                } else if (!n.equals("org.spongepowered.asm.mixin.transformer.MixinCoprocessorPassthrough")) {
                    s.refusal = Refusal.of(Refusal.Kind.MIXIN, "unknown Mixin coprocessor", "C4: " + n);
                    return s;
                }
            }
        }
        if (!"DEFAULT".equals(phase) || !envCurrent || count <= 0 || error) {
            s.refusal = Refusal.of(Refusal.Kind.MIXIN, "not frozen", "C4: phase=" + phase + " envCurrent=" + envCurrent
                    + " transformedCount=" + count + " errorState=" + error);
            return s;
        }
        s.replica = new MixinReplica(targets, packages.toArray(new String[0]), nestHosts, accessors, synthetic);
        return s;
    }

    static void addAll(Set<String> to, Collection<?> from) {
        for (Object o : from) {
            to.add(String.valueOf(o).replace('/', '.'));
        }
    }

    /** A public method through the adapter's lookup on its declaring class (static when {@code recv} is null). */
    static Object call(Adapter adapter, Method m, Object recv, Object... args) throws Throwable {
        java.lang.invoke.MethodHandle h = adapter.lookup(m.getDeclaringClass()).unreflect(m);
        Object[] all;
        if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
            all = args;
        } else {
            all = new Object[args.length + 1];
            all[0] = recv;
            System.arraycopy(args, 0, all, 1, args.length);
        }
        return h.invokeWithArguments(all);
    }

    /** obj.name through the adapter's lookup (the field may be private in a non-exported package). */
    static Object read(Adapter adapter, Object obj, String name) throws Throwable {
        Field f = Handles.field(obj.getClass(), name);
        return adapter.lookup(f.getDeclaringClass()).unreflectGetter(f).invoke(obj);
    }
}
