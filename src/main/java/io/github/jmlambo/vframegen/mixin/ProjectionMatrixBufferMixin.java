package io.github.jmlambo.vframegen.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import io.github.jmlambo.vframegen.HeldGlow;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The projection the hands are drawn with (HeldGlow): the last one before they are submitted. */
@Mixin(ProjectionMatrixBuffer.class)
public abstract class ProjectionMatrixBufferMixin {
    @Unique
    private static final Matrix4f vframegen$matrix = new Matrix4f();

    @Inject(method = "getBuffer(Lnet/minecraft/client/renderer/Projection;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;", at = @At("HEAD"), require = 0)
    private void vframegen$projection(Projection projection, CallbackInfoReturnable<GpuBufferSlice> cir) {
        HeldGlow.projection(projection.getMatrix(vframegen$matrix));
    }

    @Inject(method = "getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;", at = @At("HEAD"), require = 0)
    private void vframegen$matrix(Matrix4f matrix, CallbackInfoReturnable<GpuBufferSlice> cir) {
        HeldGlow.projection(matrix);
    }
}
