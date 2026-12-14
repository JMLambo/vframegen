package io.github.jmlambo.vframegen.mixin;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A picture-in-picture renderer's own picture (Xaero's minimap is drawn as one), before it is blitted into the GUI. */
@Mixin(PictureInPictureRenderer.class)
public interface PictureInPictureRendererAccessor {
    @Accessor("texture")
    GpuTexture vframegen$texture();

    @Accessor("textureView")
    GpuTextureView vframegen$textureView();
}
