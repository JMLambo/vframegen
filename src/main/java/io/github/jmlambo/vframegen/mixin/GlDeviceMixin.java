package io.github.jmlambo.vframegen.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import io.github.jmlambo.vframegen.ShaderPrep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

/** Takes the shaders of a pipeline that ShaderPrep compiles, to link them in the background. */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlDevice")
public abstract class GlDeviceMixin {
    @ModifyExpressionValue(method = "compilePipeline", require = 0, at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/backend/opengl/GlPipelineRecompiler;decompileShaders(Lcom/mojang/renderpearl/backend/api/BackendRenderPipeline$CreateInfo;)Ljava/util/Map;"))
    private Map<BackendRenderPipeline.CreateInfo.Shader, String> vframegen$sources(Map<BackendRenderPipeline.CreateInfo.Shader, String> shaders) {
        if (shaders != null) shaders.forEach((shader, source) -> ShaderPrep.sources(shader.module().type(), source));
        return shaders;
    }
}
