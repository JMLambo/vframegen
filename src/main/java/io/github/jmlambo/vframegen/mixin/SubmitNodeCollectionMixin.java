package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import io.github.jmlambo.vframegen.HeldGlow;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** See-through quads of the held item (HeldGlow). */
@Mixin(SubmitNodeCollection.class)
public abstract class SubmitNodeCollectionMixin {
    @Inject(method = "submitCustomGeometry", at = @At("HEAD"), require = 0)
    private void vframegen$geometry(PoseStack poseStack, RenderType type, SubmitNodeCollector.CustomGeometryRenderer renderer, CallbackInfo ci) {
        HeldGlow.submitted(poseStack, type, renderer);
    }
}
