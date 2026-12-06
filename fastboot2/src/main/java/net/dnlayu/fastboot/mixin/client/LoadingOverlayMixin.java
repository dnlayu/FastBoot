// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.mixin.client;

import net.dnlayu.fastboot.FastBootConfig;
import net.dnlayu.fastboot.HookSelfCheck;
import net.dnlayu.fastboot.StartupFade;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * Callback-safe startup fade skip (see {@link StartupFade}). FastBoot never removes the overlay:
 * after vanilla's completion block has run (callback, screen re-init, {@code fadeOutStart} set),
 * it moves {@code fadeOutStart} back 2 s for the startup overlay only, and vanilla's own removal
 * branch takes the overlay away on its next frame.
 *
 * <p>The completion block is in {@code render} on 1.21.1-1.21.8 and in {@code tick()} from 1.21.9
 * (and in 26.x); the one 1.21.x jar hooks both, a game has the block in exactly one of them, and
 * {@code require = 1} counts across the targets (1.21.1-1.21.8 have no {@code LoadingOverlay.tick}).
 * Fabric 1.21.x names {@code tick()} by its intermediary name {@code method_74217}, which the
 * 1.21.1 mappings cannot know. NeoForge 1.21.1-1.21.8's own overlay runs its completion in its
 * own {@code render}: NeoForgeLoadingOverlayMixin.
 */
@Mixin(LoadingOverlay.class)
public abstract class LoadingOverlayMixin implements StartupFade.Holder {
    @Shadow(remap = false)
    private long fadeOutStart;
    @Shadow(remap = false)
    @Final
    private ReloadInstance reload;
    @Shadow(remap = false)
    @Final
    private Minecraft minecraft;

    @Unique
    private StartupFade.Overlay fastboot$fade;

    @Override
    public StartupFade.Overlay fastboot$fadeState() {
        return fastboot$fade;
    }

    @Override
    public boolean fastboot$reloadFailed() {
        return reload.done().isCompletedExceptionally();
    }

    @Inject(method = "<init>", at = @At("RETURN"), remap = false, require = 1)
    private void fastboot$onCreated(Minecraft mc, ReloadInstance reloadInstance, Consumer<Optional<Throwable>> onFinish,
            boolean fadeIn, CallbackInfo ci) {
        // Bound to the initial reload: only an overlay built by Minecraft's constructor (directly or
        // through NeoForge's factory), not from inside an overlay's render/tick, can be the startup one.
        fastboot$fade = StartupFade.onOverlayCreated(fadeIn, Minecraft.class, net.minecraft.client.gui.screens.Overlay.class);
    }

    @Inject(method = {/*? if <26.1 {*/"render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V", /*?}*//*? if fabric && <26.1 {*//*"method_74217()V"*//*?} else {*/"tick()V"/*?}*/}, at = @At("HEAD"), remap = false, require = 1)
    private void fastboot$beforeCompletion(CallbackInfo ci) {
        StartupFade.Overlay state = fastboot$fade;
        if (state != null) {
            state.atHead(fadeOutStart);
        }
    }

    @Inject(method = {/*? if <26.1 {*/"render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V", /*?}*//*? if fabric && <26.1 {*//*"method_74217()V"*//*?} else {*/"tick()V"/*?}*/}, at = @At("RETURN"), remap = false, require = 1)
    private void fastboot$afterCompletion(CallbackInfo ci) {
        StartupFade.Overlay state = fastboot$fade;
        if (state == null) {
            return;
        }
        long now = fadeOutStart;
        if (state.completedAt(now)) {
            fadeOutStart = state.decide(now, FastBootConfig.skipStartupFade(),
                    fastboot$reloadFailed(),
                    /*? if <26.2 {*/minecraft.getOverlay()/*?} else {*//*minecraft.gui.overlay()*//*?}*/ == (Object) this);
        }
        if (StartupFade.takeSelfCheckTurn()) {
            HookSelfCheck.run();
        }
    }
}
