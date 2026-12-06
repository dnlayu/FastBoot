package net.dnlayu.fbval.mixin;

import net.dnlayu.fbval.Val;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Overlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.2+: the overlay lives in Gui (no target before 26.2; require = 0). */
@Mixin(Gui.class)
public abstract class GuiMixin {
    @Inject(method = "setOverlay", at = @At("HEAD"), remap = false)
    private void fbval$setOverlay(Overlay next, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        Val.onSetOverlay(mc, Val.currentOverlay(mc), next);
    }
}
