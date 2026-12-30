package io.github.jmlambo.vframegen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.jmlambo.vframegen.ParticleQuads;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Which particle the squares that follow belong to (ParticleQuads). */
@Mixin(QuadParticleGroup.class)
public abstract class QuadParticleGroupMixin {
    @WrapOperation(method = "extractRenderState", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/particle/SingleQuadParticle;extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V"))
    private void vframegen$particle(SingleQuadParticle particle, QuadParticleRenderState state, Camera camera, float partialTick, Operation<Void> original) {
        ParticleQuads.begin(particle);
        try {
            original.call(particle, state, camera, partialTick);
        } finally {
            ParticleQuads.end();
        }
    }

    @WrapOperation(method = "extractRenderState", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/culling/Frustum;pointInFrustum(DDD)Z"))
    private boolean vframegen$unseen(Frustum frustum, double x, double y, double z, Operation<Boolean> original,
                                     @Local SingleQuadParticle particle, @Local(argsOnly = true) Camera camera, @Local(argsOnly = true) float partialTick) {
        boolean seen = original.call(frustum, x, y, z);
        if (!seen && ParticleQuads.wantsUnseen()) {
            ParticleQuads.begin(particle);
            try {
                particle.extract(ParticleQuads.UNSEEN, camera, partialTick);
            } finally {
                ParticleQuads.end();
            }
        }
        return seen;
    }
}
