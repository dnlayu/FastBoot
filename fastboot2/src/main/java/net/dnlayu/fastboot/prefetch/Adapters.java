// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch;

import net.dnlayu.fastboot.prefetch.core.Adapter;

/**
 * U1 path selection from the game loader's class hierarchy (design §3.2). Adapters are created by name so each jar
 * carries only its own (P2-PLAN §2: Fabric nodes exclude cp/ and ml/, NeoForge 26.x excludes k/ and ml/, NeoForge
 * 1.21.x excludes k/); a path whose adapter is not in this jar is "not available for this loader".
 */
final class Adapters {
    private Adapters() {
    }

    static Adapter create(ClassLoader game) throws ReflectiveOperationException {
        if (game == null) {
            return null;
        }
        for (Class<?> k = game.getClass(); k != null; k = k.getSuperclass()) {
            String adapter = adapterFor(k.getName());
            if (adapter != null) {
                try {
                    return (Adapter) Class.forName(adapter, false, Adapters.class.getClassLoader())
                            .getDeclaredConstructor().newInstance();
                } catch (ClassNotFoundException e) {
                    return null;
                }
            }
        }
        return null;
    }

    static String adapterFor(String loaderClass) {
        if (loaderClass.equals("net.fabricmc.loader.impl.launch.knot.KnotClassLoader")) {
            return "net.dnlayu.fastboot.prefetch.k.KnotPath";
        }
        if (loaderClass.equals("net.neoforged.fml.classloading.transformation.TransformingClassLoader")) {
            return "net.dnlayu.fastboot.prefetch.cp.CpPath";
        }
        if (loaderClass.equals("cpw.mods.modlauncher.TransformingClassLoader")) {
            return "net.dnlayu.fastboot.prefetch.ml.MlPath";
        }
        return null;
    }
}
