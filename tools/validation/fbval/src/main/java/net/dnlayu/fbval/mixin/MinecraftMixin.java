package net.dnlayu.fbval.mixin;

import net.dnlayu.fbval.Val;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Overlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/**
 * Observation hooks on Minecraft (require = 0 everywhere: a target missing in some version only loses
 * that observation; fbval logs which ones ran). setOverlay is Minecraft's up to 26.1 (Gui's from 26.2,
 * GuiMixin). The private reloadResourcePacks(boolean, GameLoadCookie) takes Minecraft$GameLoadCookie on
 * 1.21.x and the top-level GameLoadCookie on 26.x; both descriptors are listed.
 */
@Mixin(value = Minecraft.class, priority = 1100)
public abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("TAIL"), remap = false)
    private void fbval$tick(CallbackInfo ci) {
        Val.tick((Minecraft) (Object) this);
    }

    @Inject(method = "runTick", at = @At("HEAD"), remap = false)
    private void fbval$frame(CallbackInfo ci) {
        Val.onFrame();
    }

    @Inject(method = "setOverlay", at = @At("HEAD"), remap = false)
    private void fbval$setOverlay(Overlay next, CallbackInfo ci) {
        Minecraft mc = (Minecraft) (Object) this;
        Val.onSetOverlay(mc, Val.currentOverlay(mc), next);
    }

    @Inject(method = "reloadResourcePacks()Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), remap = false)
    private void fbval$publicReloadHead(CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        Val.onPublicReloadHead();
    }

    @Inject(method = "reloadResourcePacks()Ljava/util/concurrent/CompletableFuture;", at = @At("RETURN"), remap = false)
    private void fbval$publicReload(CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        Val.onReloadReturned((Minecraft) (Object) this, cir.getReturnValue(), true);
    }

    @Inject(method = {
            "reloadResourcePacks(ZLnet/minecraft/client/Minecraft$GameLoadCookie;)Ljava/util/concurrent/CompletableFuture;",
            "reloadResourcePacks(ZLnet/minecraft/client/GameLoadCookie;)Ljava/util/concurrent/CompletableFuture;"},
            at = @At("RETURN"), remap = false)
    private void fbval$internalReload(CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        Val.onReloadReturned((Minecraft) (Object) this, cir.getReturnValue(), false);
    }
}
