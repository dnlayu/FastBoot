package net.dnlayu.fbprobe.mixin;

import net.dnlayu.fbprobe.LightProbe;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Priority 1100: runs after FastBoot's own Minecraft.tick TAIL hook (priority 1000) in the same tick. */
@Mixin(value = Minecraft.class, priority = 1100)
public abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("TAIL"), remap = false, require = 1)
    private void fbprobe$tick(CallbackInfo ci) {
        LightProbe.tick((Minecraft) (Object) this);
    }
}
