// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.neoforge;

import net.dnlayu.fastboot.FastBoot;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;

/**
 * NeoForge entry point, client only: FastBoot's hooks are client classes, so on a
 * dedicated server the mod is inert and says nothing. Every hook is a vanilla-class
 * mixin (see fastboot.mixins.json), so the NeoForge and Fabric jars run the same code;
 * the access-transformer cache is NeoForge's only extra (AtTargetsCache).
 */
@Mod(value = FastBoot.MOD_ID, dist = Dist.CLIENT)
public final class FastBootNeoForge {
    public FastBootNeoForge() {
        FastBoot.logStartup();
        // Normally already installed from the mixin plugin, before most classes load.
        AtTargetsCache.installOnce("mod construction");
    }
}
