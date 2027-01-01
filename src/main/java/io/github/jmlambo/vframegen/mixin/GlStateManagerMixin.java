package io.github.jmlambo.vframegen.mixin;

import io.github.jmlambo.vframegen.TextureSlots;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * The game's OpenGL renderer keeps a list of the textures a draw reads, with room for 12. OpenGL 3.3 promises 16, and a
 * generated frame with the remembered scenery, or one drawn at the render scale, needs a 13th.
 */
@Pseudo
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlStateManager")
public abstract class GlStateManagerMixin {
    @ModifyArg(method = "<clinit>", at = @At(value = "INVOKE", target = "Ljava/util/stream/IntStream;range(II)Ljava/util/stream/IntStream;"), index = 1, require = 0)
    private static int vframegen$moreTextureSlots(int slots) {
        return TextureSlots.enlarge(slots);
    }
}
