package io.github.jmlambo.vframegen.mixin;

import io.github.jmlambo.vframegen.XaeroMinimapLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Remembers the renderer that draws Xaero's minimap (not the enlarged map) so its picture, with nothing of
 * the rest of the HUD over it, can be read when the frame is captured (XaeroMinimapLayer).
 */
@Pseudo
@Mixin(targets = "xaero.hud.minimap.render.MinimapPipRenderer", remap = false)
public abstract class XaeroMinimapPipMixin {
    @Inject(method = "prepare(Lxaero/hud/minimap/render/MinimapPipRenderState;Lnet/minecraft/client/renderer/state/gui/GuiRenderState;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;I)V",
            at = @At("RETURN"), require = 0)
    private void vframegen$prepared(@Coerce Object state, @Coerce Object guiState, @Coerce Object dispatcher, int scale, CallbackInfo ci) {
        XaeroMinimapLayer.prepared(this, state);
    }
}
