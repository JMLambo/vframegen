package io.github.jmlambo.vframegen;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.RenderPassLayouts;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Render pass layouts for the passes of the mod (26.4: a pass is opened with the layout of its
 * attachments, and pipelines are compiled for a subpass of it rather than for a color format).
 * One color attachment of the target's own format; the game's RGBA8 layout where it fits, so the
 * pipelines compiled for it are shared.
 */
public final class Passes {
    private static final Map<GpuFormat, RenderPassLayout> COLOR = new ConcurrentHashMap<>();

    private static final Map<GpuFormat, RenderPassLayout> COLOR_DEPTH = new ConcurrentHashMap<>();

    private Passes() {
    }

    public static RenderPassLayout color(GpuTextureView target) {
        return color(target.texture().getFormat());
    }

    /** A color attachment of the target's format and a D32_FLOAT depth attachment. */
    public static RenderPassLayout colorDepth(GpuFormat format) {
        return COLOR_DEPTH.computeIfAbsent(format, f -> RenderPassLayout.simple("VFrameGen depth " + f.name(), f, 1, GpuFormat.D32_FLOAT));
    }

    public static RenderPassLayout color(GpuFormat format) {
        if (format == GpuFormat.RGBA8_UNORM) return RenderPassLayouts.COLOR_ONLY;
        return COLOR.computeIfAbsent(format, f -> RenderPassLayout.simple("VFrameGen " + f.name(), f));
    }
}
