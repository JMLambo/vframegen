package io.github.jmlambo.vframegen.mixin;

import io.github.jmlambo.vframegen.ParticleQuads;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A new frame's particles are collected (ParticleQuads). */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {
    @Inject(method = "extract", at = @At("HEAD"), require = 0)
    private void vframegen$start(CallbackInfo ci) {
        ParticleQuads.start();
    }
}
