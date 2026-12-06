package net.dnlayu.fbval.mixin;

import net.dnlayu.fbval.Val;
import net.minecraft.client.ResourceLoadStateTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ResourceLoadStateTracker.class)
public abstract class ResourceLoadStateTrackerMixin {
    @Inject(method = "finishReload", at = @At("HEAD"), remap = false)
    private void fbval$finishReload(CallbackInfo ci) {
        Val.onFinishReload();
    }
}
