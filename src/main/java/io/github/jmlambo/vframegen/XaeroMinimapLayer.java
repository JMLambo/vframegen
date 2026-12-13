package io.github.jmlambo.vframegen;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.jmlambo.vframegen.mixin.PictureInPictureRendererAccessor;

import java.lang.ref.WeakReference;

/**
 * Xaero's minimap is drawn as a picture-in-picture: its own texture, then blitted into the GUI, with everything
 * drawn later (controller hints, other mods' widgets) over it. That texture is the map with nothing over it,
 * so generated frames can turn the map alone and leave what is over it where it is.
 */
public final class XaeroMinimapLayer {
    private static volatile WeakReference<Object> renderer = new WeakReference<>(null);

    private XaeroMinimapLayer() {
    }

    /** Called when Xaero prepares a minimap picture (the enlarged map's state is not the small map). */
    public static void prepared(Object rendererInstance, Object state) {
        if (state == null || state.getClass().getSimpleName().contains("Enlarged")) return;
        if (renderer.get() != rendererInstance) renderer = new WeakReference<>(rendererInstance);
    }

    /** The minimap's own picture, or null (not drawn yet, closed, or not readable). */
    static GpuTexture texture() {
        Object r = renderer.get();
        if (!(r instanceof PictureInPictureRendererAccessor a)) return null;
        GpuTexture t = a.vframegen$texture();
        return t != null && !t.isClosed() ? t : null;
    }

    static GpuTextureView view() {
        Object r = renderer.get();
        return r instanceof PictureInPictureRendererAccessor a ? a.vframegen$textureView() : null;
    }
}
