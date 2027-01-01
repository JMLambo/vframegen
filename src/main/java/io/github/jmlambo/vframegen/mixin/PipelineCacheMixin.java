package io.github.jmlambo.vframegen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import io.github.jmlambo.vframegen.ShaderPrep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Shaders loaded anew (F3 + T): the old texts stay until no compile in the background reads them. */
@Mixin(PipelineCache.class)
public abstract class PipelineCacheMixin {
    @WrapOperation(method = "close", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/pipeline/ShaderSource;close()V"))
    private void vframegen$closeWhenRead(ShaderSource source, Operation<Void> original) {
        ShaderPrep.closeWhenRead((PipelineCache) (Object) this, () -> original.call(source));
    }
}
