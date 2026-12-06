package net.dnlayu.benchagent.mixin;

import net.dnlayu.benchagent.BenchAgent;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** When the audio device opens (loadLibrary) and when the first sound is actually handed to it. */
@Mixin(SoundEngine.class)
public abstract class SoundEngineMixin {
    @Shadow
    private boolean loaded;

    @Inject(method = "loadLibrary", at = @At("HEAD"))
    private void benchagent$loadStart(CallbackInfo ci) {
        BenchAgent.onSoundLoadStart();
    }

    @Inject(method = "loadLibrary", at = @At("TAIL"))
    private void benchagent$loadEnd(CallbackInfo ci) {
        BenchAgent.onSoundLoadEnd(loaded);
    }

    @Inject(method = "play", at = @At("HEAD"))
    private void benchagent$play(SoundInstance sound, CallbackInfo ci) {
        if (loaded) {
            BenchAgent.onSoundPlay(String.valueOf(sound.getLocation()));
        }
    }
}
