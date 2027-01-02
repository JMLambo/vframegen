package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * See-through quads drawn as part of the held item, such as the flame a hand animation mod puts on a torch. They leave no depth,
 * so the mask of the held item did not have them: in generated frames the flame went along with the world behind it, away from
 * the torch. Where they are on the screen, for lockmask.fsh.
 */
public final class HeldGlow {
    /** So many of them at most, each four corners (x, y; 0 to 1, y up). */
    static final int MAX = 16;
    /** Larger than this part of the screen it is no flame: a tint or a glow over everything stays as it is. */
    private static final float LARGEST = 0.45f;
    static final float[] QUADS = new float[MAX * 8];
    static int count;

    private static final Matrix4f PROJECTION = new Matrix4f(), CLIP = new Matrix4f();
    private static boolean collecting, failed;

    private HeldGlow() {
    }

    static void beginFrame() {
        count = 0;
        collecting = false;
    }

    /** The projection the game or a shader mod is about to draw with. */
    public static void projection(Matrix4f matrix) {
        PROJECTION.set(matrix);
    }

    /** From here on the hands and what they hold are submitted. (Twice a frame with a shader pack: the last time counts.) */
    public static void begin() {
        if (failed) return;
        CLIP.set(PROJECTION).mul(RenderSystem.getModelViewMatrixCopy());
        count = 0;
        collecting = true;
    }

    public static void end() {
        collecting = false;
    }

    public static void submitted(PoseStack poseStack, RenderType type, SubmitNodeCollector.CustomGeometryRenderer renderer) {
        if (!collecting || count >= MAX || !type.hasBlending()) return;
        try {
            CORNERS.at = 0;
            renderer.render(poseStack.last(), CORNERS);
        } catch (RuntimeException | LinkageError e) {
            failed = true;
            collecting = false;
            count = 0;
            VFrameGen.LOGGER.warn("Could not find see-through parts of the held item; they move with the world in generated frames", e);
        }
    }

    private static final Corners CORNERS = new Corners();

    private static final class Corners implements VertexConsumer {
        private final Vector4f corner = new Vector4f();
        private final float[] quad = new float[8];
        private int at;
        private boolean behind;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (at == 0) behind = false;
            CLIP.transform(corner.set(x, y, z, 1f));
            if (corner.w < 1.0e-4f) behind = true;
            quad[at * 2] = corner.x / corner.w * 0.5f + 0.5f;
            quad[at * 2 + 1] = corner.y / corner.w * 0.5f + 0.5f;
            if (++at < 4) return this;
            at = 0;
            if (behind || count >= MAX) return this;
            float minX = Float.MAX_VALUE, minY = minX, maxX = -minX, maxY = -minX;
            for (int i = 0; i < 4; i++) {
                minX = Math.min(minX, quad[i * 2]);
                maxX = Math.max(maxX, quad[i * 2]);
                minY = Math.min(minY, quad[i * 2 + 1]);
                maxY = Math.max(maxY, quad[i * 2 + 1]);
            }
            // (Written so that a broken number is left out as well.)
            if (!(maxX > 0f && minX < 1f && maxY > 0f && minY < 1f && maxX - minX < LARGEST && maxY - minY < LARGEST)) return this;
            System.arraycopy(quad, 0, QUADS, count++ * 8, 8);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }
}
