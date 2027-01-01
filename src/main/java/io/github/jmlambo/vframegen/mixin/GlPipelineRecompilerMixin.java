package io.github.jmlambo.vframegen.mixin;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.opengl.GlPipelineRecompiler;
import com.mojang.renderpearl.backend.opengl.GlProgram;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import io.github.jmlambo.vframegen.ShaderPrep;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/** The program ShaderPrep has linked already, instead of linking it again here. */
@Mixin(GlPipelineRecompiler.class)
public abstract class GlPipelineRecompilerMixin {
    @Shadow @Final private GlStateManager stateManager;

    @Inject(method = "compileProgram", at = @At("HEAD"), cancellable = true)
    private void vframegen$linked(CompiledRenderPipeline.CreateInfo info, Map<SpvModule, String> shaders, CallbackInfoReturnable<GlProgram> cir) {
        int program = ShaderPrep.takeProgram();
        if (program == 0) return;
        GlProgram linked = GlProgramInvoker.vframegen$create(program, info.name());
        linked.setupBindGroupLayouts(this.stateManager, info.uniforms());
        cir.setReturnValue(linked);
    }
}
