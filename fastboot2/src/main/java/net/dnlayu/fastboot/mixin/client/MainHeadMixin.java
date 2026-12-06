// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.mixin.client;

import net.dnlayu.fastboot.prefetch.Prefetch;
import net.minecraft.client.main.Main;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * FastBoot's own {@code Main.main} HEAD hook (design §3.6): where the main thread runs prefetch's set-up owning
 * nothing, and what makes Mixin's {@code transformedCount > 0} true for the freeze check. The handler only calls
 * {@link Prefetch#atMainHead}. {@code require = 0}: a failed injection only disables prefetch and never crashes;
 * mean prefetch is off, never a crash; the hook self-check line then shows the Main hook missing.
 */
@Mixin(Main.class)
public abstract class MainHeadMixin {
    @Inject(method = "main([Ljava/lang/String;)V", at = @At("HEAD"), remap = false, require = 0)
    private static void fastboot$mainHead(String[] args, CallbackInfo ci) {
        Prefetch.atMainHead(Main.class);
    }
}
