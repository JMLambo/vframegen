package io.github.jmlambo.vframegen.mixin;

import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.opengl.GlPipelineRecompiler;
import com.mojang.renderpearl.backend.opengl.GlProgram;
import io.github.jmlambo.vframegen.ShaderPrep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/** The program ShaderPrep has linked already, instead of linking it again here. */
@Mixin(GlPipelineRecompiler.class)
public abstract class GlPipelineRecompilerMixin {
    @Inject(method = "compileProgram", at = @At("HEAD"), cancellable = true)
    private void vframegen$linked(BackendRenderPipeline.CreateInfo info, Map<BackendRenderPipeline.CreateInfo.Shader, String> shaders, CallbackInfoReturnable<GlProgram> cir) {
        int program = ShaderPrep.takeProgram();
        if (program == 0) return;
        GlProgram linked = GlProgramInvoker.vframegen$create(program, info.name());
        linked.setupBindGroupLayouts(info.uniforms());
        cir.setReturnValue(linked);
    }
}
