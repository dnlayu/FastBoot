// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.mixin.client.neoforge;

import net.dnlayu.fastboot.FastBootConfig;
import net.dnlayu.fastboot.HookSelfCheck;
import net.dnlayu.fastboot.StartupFade;
import net.dnlayu.fastboot.neoforge.v121.NeoForgeOverlayFade;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.loading.NeoForgeLoadingOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * NeoForge 1.21.x only (the 26.x nodes never compile or list it; NeoForge 26.x has no such class).
 *
 * <p>With the early loading window on, NeoForge 21.1-21.8 replace the startup overlay with
 * {@code NeoForgeLoadingOverlay}, whose {@code render} overrides vanilla's without calling it and
 * runs its own completion block on its own private {@code fadeOutStart} (set before the callback;
 * checked in 21.1.266, 21.3.100, 21.4.161, 21.5.101 and 21.8.57). The same HEAD/RETURN rule as
 * LoadingOverlayMixin applies to that field. NeoForge 21.10/21.11 dropped the field: their overlay
 * uses vanilla's {@code fadeOutStart}, completed by vanilla's {@code tick()} (LoadingOverlayMixin),
 * so here the lookup finds nothing and the hooks do nothing. Either way NeoForge's own removal
 * branch runs ({@code ProgressMeter.complete()}, {@code setOverlay(null)}, early display close).
 *
 * <p>The field is looked up by reflection, not {@code @Shadow}, because 21.10/21.11 lack it and a
 * missing shadow would fail the whole mixin there.
 */
@Mixin(NeoForgeLoadingOverlay.class)
public abstract class NeoForgeLoadingOverlayMixin {
    @Inject(method = "render", at = @At("HEAD"), remap = false, require = 1)
    private void fastboot$neoBeforeCompletion(CallbackInfo ci) {
        StartupFade.Overlay state = ((StartupFade.Holder) (Object) this).fastboot$fadeState();
        if (state != null && NeoForgeOverlayFade.hasOwnFade(NeoForgeLoadingOverlay.class)) {
            state.atHead(NeoForgeOverlayFade.get(this));
        }
    }

    @Inject(method = "render", at = @At("RETURN"), remap = false, require = 1)
    private void fastboot$neoAfterCompletion(CallbackInfo ci) {
        StartupFade.Overlay state = ((StartupFade.Holder) (Object) this).fastboot$fadeState();
        if (state == null || !NeoForgeOverlayFade.hasOwnFade(NeoForgeLoadingOverlay.class)) {
            return;
        }
        long now = NeoForgeOverlayFade.get(this);
        if (state.completedAt(now)) {
            long wanted = state.decide(now, FastBootConfig.skipStartupFade(),
                    ((StartupFade.Holder) (Object) this).fastboot$reloadFailed(),
                    Minecraft.getInstance().getOverlay() == (Object) this);
            if (wanted != now) {
                NeoForgeOverlayFade.set(this, wanted);
            }
        }
        if (StartupFade.takeSelfCheckTurn()) {
            HookSelfCheck.run();
        }
    }
}
