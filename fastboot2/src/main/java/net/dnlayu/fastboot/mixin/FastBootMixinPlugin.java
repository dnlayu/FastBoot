// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.mixin;

import net.dnlayu.fastboot.FastBootConfig;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Kill switch: {@code -Dfastboot.enabled=false} applies no mixin, so the game stays
 * class-for-class vanilla. With FastBoot enabled every release mixin applies, and each
 * injector is {@code require = 1}: a target that drifted is a load error, never a silent
 * no-op. The NeoForge 1.21.x jar adds NeoForgeLoadingOverlayMixin here (its target class
 * exists only there). On NeoForge this is also FastBoot's earliest code, where the
 * access-transformer cache is installed.
 */
public final class FastBootMixinPlugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {
        /*? if neoforge {*/
        if (FastBootConfig.ENABLED && client()) {
            net.dnlayu.fastboot.neoforge.AtTargetsCache.installOnce("mixin config load");
        }
        /*?}*/
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return FastBootConfig.ENABLED;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        if (!FastBootConfig.ENABLED || !client()) {
            return null;
        }
        return /*? if neoforge && <26.1 {*/List.of("neoforge.NeoForgeLoadingOverlayMixin")/*?} else {*//*null*//*?}*/;
    }

    /** The side Mixin applies the config's "client" list on; FastBoot does nothing anywhere else. */
    private static boolean client() {
        try {
            return MixinEnvironment.getCurrentEnvironment().getSide() == MixinEnvironment.Side.CLIENT;
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
