// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package fbtest;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * P3b (G3) test helper: every method handle reachable from an adapter through FastBoot's own objects (fields of
 * prefetch classes and arrays of them) must be customised after U4's pre-warm, i.e. the JDK already spun its
 * customised LambdaForm on M0 ({@code handle.form.customized == handle}). P invokes only such handles (ClosureTool
 * rules 6-7). Reads java.lang.invoke internals through a lookup with private access to {@code MethodHandle}.
 */
public final class Customised {
    private Customised() {
    }

    /** The JDK's trusted lookup (needs --add-opens java.base/java.lang.invoke=ALL-UNNAMED). */
    public static MethodHandles.Lookup implLookup() throws ReflectiveOperationException {
        Field f = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
        f.setAccessible(true);
        return (MethodHandles.Lookup) f.get(null);
    }

    /** "path (type)" of every reachable handle that is not customised; {@code count[0]} = handles seen. */
    public static List<String> uncustomised(Object root, MethodHandles.Lookup onMethodHandle, int[] count) throws Throwable {
        MethodHandle form = onMethodHandle.findGetter(MethodHandle.class, "form",
                Class.forName("java.lang.invoke.LambdaForm"));
        MethodHandle customised = onMethodHandle.unreflectGetter(
                Class.forName("java.lang.invoke.LambdaForm").getDeclaredField("customized"));
        List<String> out = new ArrayList<>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        ArrayDeque<Object[]> todo = new ArrayDeque<>();
        todo.add(new Object[] {root.getClass().getSimpleName(), root});
        while (!todo.isEmpty()) {
            Object[] e = todo.poll();
            String path = (String) e[0];
            Object o = e[1];
            if (o == null || seen.put(o, Boolean.TRUE) != null) {
                continue;
            }
            if (o instanceof MethodHandle mh) {
                count[0]++;
                Object f = form.invoke(mh);
                if (customised.invoke(f) != mh) {
                    out.add(path + " " + mh.type());
                }
                continue;
            }
            Class<?> c = o.getClass();
            if (c.isArray()) {
                if (!c.getComponentType().isPrimitive()) {
                    for (int i = 0; i < Array.getLength(o); i++) {
                        todo.add(new Object[] {path + "[" + i + "]", Array.get(o, i)});
                    }
                }
                continue;
            }
            if (!c.getName().startsWith("net.dnlayu.fastboot.prefetch.")) {
                continue;
            }
            for (Class<?> k = c; k != null && k.getName().startsWith("net.dnlayu.fastboot.prefetch."); k = k.getSuperclass()) {
                for (Field fd : k.getDeclaredFields()) {
                    if (Modifier.isStatic(fd.getModifiers()) || fd.getType().isPrimitive()) {
                        continue;
                    }
                    fd.setAccessible(true);
                    todo.add(new Object[] {path + "." + fd.getName(), fd.get(o)});
                }
            }
        }
        return out;
    }
}
