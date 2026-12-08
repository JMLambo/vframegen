package io.github.jmlambo.vframegen;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * rrtt217's HDR mod: it converts each frame for an HDR swapchain (scRGB or HDR10 PQ) in a pass of its
 * own just before the game's blit to the screen. The present queue blits generated frames itself, so
 * they get the same pass here (one converter per source texture, with the uniforms the HDR mod used for
 * the last real frame) and the pending buffers hold the converted frame in the converter's format.
 * Everything is read by reflection; when anything is missing the present queue stays off for HDR
 * swapchains, as before.
 */
public final class HdrModCompat {
    private static boolean resolved, ok;
    // A conversion failed: generated frames go through the game's own path from then on.
    private static volatile boolean failed;
    private static Field gameRenderer, uiBrightness, eotfEmulate, primaries, transferFunction;
    private static Constructor<?> ctor;
    private static Method update, render, dstView, dstTexture, close, configHolder, getConfig;
    private static Class<?> configClass;
    private static Field forceDisable;
    private static final Map<GpuTextureView, Object> converters = new IdentityHashMap<>();

    private HdrModCompat() {}

    private static synchronized boolean resolve() {
        if (resolved) return ok;
        resolved = true;
        try {
            Class<?> mod = Class.forName("xyz.rrtt217.HDRMod.HDRMod");
            Class<?> r = Class.forName("xyz.rrtt217.HDRMod.core.color.ColorTransformRenderer");
            gameRenderer = mod.getField("PresentationColorTransformRenderer");
            uiBrightness = r.getField("currentUIBrightness");
            eotfEmulate = r.getField("currentEotfEmulate");
            primaries = r.getField("currentPrimaries");
            transferFunction = r.getField("currentTransferFunction");
            ctor = r.getConstructor(GpuTextureView.class, String.class);
            update = r.getMethod("updateColorTransformUniforms", float.class, float.class, int.class, int.class);
            render = r.getMethod("render");
            dstView = r.getMethod("getDstTextureView");
            dstTexture = r.getMethod("getDstTexture");
            close = r.getMethod("close");
            configClass = Class.forName("xyz.rrtt217.HDRMod.config.HDRModConfig");
            forceDisable = configClass.getField("forceDisableBeforeBlitPipeline");
            configHolder = Class.forName("me.shedaniel.autoconfig.AutoConfig").getMethod("getConfigHolder", Class.class);
            getConfig = configHolder.getReturnType().getMethod("getConfig");
            ok = true;
            VFrameGen.LOGGER.info("HDR mod found: generated frames get its HDR conversion on the present queue");
        } catch (ClassNotFoundException e) {
            ok = false;
        } catch (ReflectiveOperationException | RuntimeException e) {
            ok = false;
            VFrameGen.LOGGER.warn("HDR mod found but its converter could not be used; the present queue stays off on HDR swapchains", e);
        }
        return ok;
    }

    /** The HDR mod's converter of the real frames, once it has shown one, while its conversion is on. */
    private static Object game() {
        if (failed || !resolve()) return null;
        try {
            Object g = gameRenderer.get(null);
            if (g == null) return null;
            Object config = getConfig.invoke(configHolder.invoke(null, configClass));
            return forceDisable.getBoolean(config) ? null : g;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** True when the HDR mod is loaded and usable (it may not have converted a frame yet). */
    public static boolean available() {
        return resolve();
    }

    /** True when generated frames must go through the HDR mod's conversion before they are shown. */
    public static boolean active() {
        return game() != null;
    }

    /** Format the pending buffers need: the conversion's output, or the frame's own format without it. */
    public static GpuFormat pendingFormat(GpuFormat color) {
        Object g = game();
        if (g == null) return color;
        try {
            return ((GpuTexture) dstTexture.invoke(g)).getFormat();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return color;
        }
    }

    /**
     * Records the HDR mod's conversion of src (on the device's current command encoder, before the
     * caller's copy) and returns the converted view, or src itself when there is no conversion. Null
     * when the conversion failed: that frame must not be shown, and active() is false from then on.
     */
    public static GpuTextureView convert(GpuTextureView src) {
        Object g = game();
        if (g == null) return src;
        try {
            Object c = converters.get(src);
            if (c == null) {
                c = ctor.newInstance(src, "VFrameGen");
                converters.put(src, c);
            }
            update.invoke(c, uiBrightness.getFloat(g), eotfEmulate.getFloat(g), primaries.getInt(g), transferFunction.getInt(g));
            render.invoke(c);
            return (GpuTextureView) dstView.invoke(c);
        } catch (ReflectiveOperationException | RuntimeException e) {
            VFrameGen.LOGGER.warn("HDR mod conversion failed; generated frames go through the game's own path from now on", e);
            failed = true;
            return null;
        }
    }

    /** The source textures were remade (resize, format change): drop their converters. */
    public static void reset() {
        for (Object c : converters.values()) {
            try {
                close.invoke(c);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
            }
        }
        converters.clear();
    }
}
