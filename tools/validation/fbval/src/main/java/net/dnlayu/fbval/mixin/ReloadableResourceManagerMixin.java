package net.dnlayu.fbval.mixin;

import net.dnlayu.fbval.Val;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ReloadableResourceManager.class)
public abstract class ReloadableResourceManagerMixin {
    @Inject(method = "createReload", at = @At("HEAD"), remap = false)
    private void fbval$createReload(CallbackInfoReturnable<ReloadInstance> cir) {
        Val.onCreateReload(this);
    }
}
