// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.fabric;

import net.minecraft.client.gui.screens.LoadingOverlay;

import java.util.Map;

/**
 * Game-class lookups that work on Fabric 1.21.x, where the game runs on
 * intermediary names ({@code net.minecraft.class_425}).
 *
 * <p>The shared code names the hook target classes by their Mojang name, as plain
 * strings ({@code HookSelfCheck}). Loom remaps class references in bytecode but not
 * strings, so on Fabric those lookups would miss. Fabric's {@code MappingResolver}
 * cannot help either: at runtime it knows only the {@code official} and
 * {@code intermediary} namespaces, not Mojang's names. This class replaces the
 * strings with class literals, which Loom does remap.
 *
 * <p>Fabric only: the NeoForge nodes never compile this package, and the shared
 * code calls it through same-line Stonecutter conditions.
 */
public final class FabricNames {
    /** Mojang class name (as listed in HookSelfCheck) to the class, via remapped class literals. */
    private static final Map<String, Class<?>> HOOK_TARGETS = Map.of(
            "net.minecraft.client.gui.screens.LoadingOverlay", LoadingOverlay.class,
            "net.minecraft.client.main.Main", net.minecraft.client.main.Main.class);

    private FabricNames() {
    }

    /** The loaded class for a hook target named by its Mojang name. */
    public static Class<?> hookTarget(String mojangName) throws ClassNotFoundException {
        Class<?> target = HOOK_TARGETS.get(mojangName);
        if (target == null) {
            throw new ClassNotFoundException(mojangName + " (no Fabric mapping in FabricNames)");
        }
        return target;
    }
}
