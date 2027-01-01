package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;

/**
 * The opaque particles of the frame being prepared, each with where the game draws it (ParticleEngineMixin,
 * QuadParticleGroupMixin, QuadParticleRenderStateMixin): flat squares that write depth. Taken by the frame that is
 * captured (FrameGenerator.captureParticles), so that a generated frame can draw each one where it is in between,
 * instead of guessing from the picture where it went. Render thread only: what a mod prepares on a thread of its own is left out.
 */
public final class ParticleQuads {
    static final int MAX = 4096;
    /** Per particle: which one it is, and its middle (relative to the camera), half size and rotation (quaternion). */
    static final int[] key = new int[MAX];
    static final float[] data = new float[MAX * 8];
    static int count;
    private static boolean recording;
    private static int current, nth;
    /** Particles out of view are asked where they are with this one: nothing of it is drawn. */
    public static final QuadParticleRenderState UNSEEN = new QuadParticleRenderState();

    private ParticleQuads() {
    }

    /** The particles of a new frame follow. */
    public static void start() {
        count = 0;
        current = 0;
        recording = FrameGenerator.INSTANCE.wantsParticles();
    }

    /** Whether one that is out of view is wanted as well: it can be in view in the next real frame. */
    public static boolean wantsUnseen() {
        return recording && count < MAX && RenderSystem.isOnRenderThread();
    }

    public static void begin(SingleQuadParticle particle) {
        if (!recording || !RenderSystem.isOnRenderThread()) return;
        current = System.identityHashCode(particle) | 1;
        nth = 0;
    }

    public static void end() {
        if (current != 0 && RenderSystem.isOnRenderThread()) current = 0;
    }

    /** A square of the current particle. (Some have more than one: the shriek of a sculk shrieker.) */
    public static void add(SingleQuadParticle.Layer layer, float x, float y, float z, float qx, float qy, float qz, float qw, float size) {
        if (current == 0 || layer.translucent() || count >= MAX || !(size > 0f) || !RenderSystem.isOnRenderThread()) return;
        int o = count * 8;
        key[count++] = current + 2 * nth++;
        data[o] = x;
        data[o + 1] = y;
        data[o + 2] = z;
        data[o + 3] = size;
        data[o + 4] = qx;
        data[o + 5] = qy;
        data[o + 6] = qz;
        data[o + 7] = qw;
    }
}
