package net.dnlayu.fbval.mixin;

import net.dnlayu.fbval.Val;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Screen.init(Minecraft, int, int) up to 1.21.10, init(int, int) from 1.21.11 and in 26.x (require = 0). */
@Mixin(Screen.class)
public abstract class ScreenMixin {
    @Inject(method = {"init(Lnet/minecraft/client/Minecraft;II)V", "init(II)V"}, at = @At("HEAD"), remap = false)
    private void fbval$init(CallbackInfo ci) {
        Val.onScreenInit(this);
    }
}
