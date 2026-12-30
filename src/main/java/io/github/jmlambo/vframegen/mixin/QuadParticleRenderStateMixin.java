package io.github.jmlambo.vframegen.mixin;

import io.github.jmlambo.vframegen.ParticleQuads;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Where each particle is drawn (ParticleQuads). */
@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateMixin {
    @Inject(method = "add", at = @At("HEAD"), require = 0, cancellable = true)
    private void vframegen$add(SingleQuadParticle.Layer layer, float x, float y, float z, float qx, float qy, float qz, float qw,
                               float size, float u0, float u1, float v0, float v1, int color, int light, CallbackInfo ci) {
        ParticleQuads.add(layer, x, y, z, qx, qy, qz, qw, size);
        if ((Object) this == ParticleQuads.UNSEEN) ci.cancel();
    }
}
