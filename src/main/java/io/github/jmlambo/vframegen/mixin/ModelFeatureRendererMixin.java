package io.github.jmlambo.vframegen.mixin;

import io.github.jmlambo.vframegen.EntityParts;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Which entity a model is drawn for, while its parts are drawn (EntityParts). */
@Mixin(ModelFeatureRenderer.class)
public abstract class ModelFeatureRendererMixin {
    @Inject(method = "prepareModel", at = @At("HEAD"), require = 0)
    private void vframegen$begin(ModelFeatureRenderer.Submit<?> submit, CallbackInfo ci) {
        EntityParts.begin(submit.state());
    }

    @Inject(method = "prepareModel", at = @At("RETURN"), require = 0)
    private void vframegen$end(ModelFeatureRenderer.Submit<?> submit, CallbackInfo ci) {
        EntityParts.end();
    }
}
