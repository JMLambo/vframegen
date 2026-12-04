package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * The OpenGL backend's state manager. Up to 26.3 its state was static; since 26.4 it belongs to the
 * OpenGL device, behind the frontend device (FrontendGpuDevice.backend → GlDevice.stateManager()).
 * Null on other backends, or when it can't be reached.
 */
public final class GlState {
    private GlState() {
    }

    public static Object manager() {
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device == null) return null;
            Object backend = device;
            for (Class<?> c = device.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField("backend");
                    f.setAccessible(true);
                    backend = f.get(device);
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (backend == null) return null;
            Method m = backend.getClass().getMethod("stateManager");
            m.setAccessible(true);
            return m.invoke(backend);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** Selects texture unit 0 again (a failed draw can leave an out-of-range unit selected). */
    public static void resetActiveTexture() {
        Object manager = manager();
        if (manager == null) return;
        try {
            Method m = manager.getClass().getMethod("_activeTexture", int.class);
            m.setAccessible(true);
            m.invoke(manager, 33984); // GL_TEXTURE0
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
    }
}
