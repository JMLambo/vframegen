package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import io.github.jmlambo.vframegen.ShaderPrep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderSystem.class)
public abstract class RenderSystemMixin {
    @Inject(method = "shutdownRenderer", at = @At("HEAD"))
    private static void vframegen$stopCompiling(CallbackInfo ci) {
        ShaderPrep.shutdown();
    }
}
