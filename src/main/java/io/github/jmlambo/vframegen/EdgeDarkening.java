package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

/**
 * How much a shader pack darkens the picture towards the sides of the screen (a vignette). Moving a real
 * frame's pixels moves that darkening with them, to places where it does not belong: the held item's old outline
 * showed as a step in brightness against a plain sky, and so did the end of a real frame's picture. Generated
 * frames take it off where a pixel is read and put it back for where it is shown (moveDarkening, reproject.fsh).
 *
 * <p>It is measured, not read from the pack: while the camera turns, the same places in two real frames are
 * compared (edgedarkening.fsh, read back later without waiting). The darkening looked for is
 * 1 - strength * r^2 * (1 - brightness), or without the brightness part; r^2 is the squared distance from the
 * middle of the screen, in screen widths and heights.
 */
final class EdgeDarkening {
    private static final int W = 32, H = 18;
    private static final int STRENGTHS = 16; // 0, 0.1 ... 1.5
    /** Compared pairs forgotten with each new measurement, so that a change of pack settings is noticed. */
    private static final double KEEP = 0.97;
    /** This sure (squared standard deviations) before it is used, and before it is dropped again. */
    private static final double SURE = 100, UNSURE = 40;
    private static final long EVERY_NS = 100_000_000L;
    private static final int UBO_SIZE = 2 * 64 + 16;

    private static GpuTexture target;
    private static GpuTextureView targetView;
    private static RenderPipeline pipeline;
    private static GpuBuffer ubo;
    private static boolean failed;
    private static int inFlight, generation;
    private static long lastNs;

    // Per kind (0: the same at any brightness, 1: dark places more) and strength: squared error so far.
    private static final double[][] errors = new double[2][STRENGTHS];
    private static double count;
    private static float wanted, used;
    private static int kind, usedKind;

    private EdgeDarkening() {
    }

    /** Strength for this generated frame (0: none), eased towards what was measured last. */
    static float strength() {
        // The two kinds are different curves: ease out of one before the other.
        float to = kind == usedKind ? wanted : 0f;
        used += (to - used) * 0.08f;
        if (Math.abs(to - used) < 0.002f) used = to;
        if (used == 0f) usedKind = kind;
        return used;
    }

    /** 1: dark places are darkened more (Complementary), 0: all the same. */
    static float byBrightness() {
        return usedKind;
    }

    /** No shader pack: nothing to undo (vanilla's vignette is drawn separately). */
    static void reset() {
        if (count == 0 && wanted == 0f && used == 0f) return;
        generation++;
        clear();
        wanted = used = 0f;
    }

    private static void clear() {
        for (double[] e : errors) java.util.Arrays.fill(e, 0);
        count = 0;
    }

    /**
     * Compare real frames a and b, when the camera turned enough between them. bToA: position relative to b's
     * camera to a's clip space.
     */
    static void sample(CommandEncoder encoder, FrameSlot a, FrameSlot b, Matrix4f bToA, boolean reversedZ, boolean zeroToOne) {
        if (!due(a, b)) return;
        lastNs = System.nanoTime();
        GpuBuffer buffer = null;
        try {
            var device = RenderSystem.getDevice();
            if (target == null) {
                target = device.createTexture("VFrameGen edge darkening", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC,
                        GpuFormat.RGBA16_FLOAT, W, H, 1, 1);
                targetView = device.createTextureView(target);
                ubo = device.createBuffer(() -> "VFrameGen edge darkening uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, UBO_SIZE);
                BindGroupLayout.Builder layout = BindGroupLayout.builder();
                for (String tex : new String[]{"WorldA", "WorldB", "DepthB", "MaskA", "MaskB"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
                pipeline = RenderPipeline.builder()
                        .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/edgedarkening"))
                        .withVertexShader("core/screentriangle")
                        .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/edgedarkening"))
                        .withBindGroupLayout(layout.withUniform("EdgeProbe", UniformType.UNIFORM_BUFFER).build())
                        .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .build();
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                encoder.writeToBuffer(ubo.slice(), Std140Builder.onStack(stack, UBO_SIZE)
                        .putMat4f(new Matrix4f(b.proj).mul(b.viewRot).invert())
                        .putMat4f(bToA)
                        .putVec4(reversedZ ? 1f : 0f, zeroToOne ? 1f : 0f, 1f / b.worldView.getWidth(0), 1f / b.worldView.getHeight(0))
                        .get());
            }
            var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen edge darkening", Passes.color(targetView), targetView, Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass()));
                pass.setUniform("WorldA", a.worldView, linear);
                pass.setUniform("WorldB", b.worldView, linear);
                pass.setUniform("DepthB", b.depthView, nearest);
                pass.setUniform("MaskA", a.maskView, nearest);
                pass.setUniform("MaskB", b.maskView, nearest);
                pass.setUniform("EdgeProbe", ubo);
                pass.draw(3, 1, 0, 0);
            }
            buffer = device.createBuffer(() -> "VFrameGen edge darkening", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, (long) W * H * 8);
            GpuBuffer queued = buffer;
            int gen = generation;
            inFlight++;
            encoder.copyTextureToBuffer(target, queued, 0L, 0);
            RenderSystem.queueFencedTask(() -> finish(queued, gen));
        } catch (RuntimeException e) {
            if (buffer != null && inFlight == 0) buffer.close();
            failed = true;
            wanted = 0f;
            VFrameGen.LOGGER.warn("Could not measure the shader pack's edge darkening; generated frames keep it as it is", e);
        }
    }

    private static void finish(GpuBuffer buffer, int gen) {
        try (GpuBufferSlice.MappedView view = buffer.map(true, false)) {
            if (gen == generation) add(view.data().slice().order(ByteOrder.nativeOrder()));
        } catch (RuntimeException e) {
            failed = true;
            wanted = 0f;
            VFrameGen.LOGGER.warn("Could not read the shader pack's edge darkening; generated frames keep it as it is", e);
        } finally {
            buffer.close();
            inFlight--;
        }
    }

    /** Whether sample would measure these two now. */
    static boolean due(FrameSlot a, FrameSlot b) {
        return !failed && inFlight == 0 && System.nanoTime() - lastNs >= EVERY_NS && turned(a, b);
    }

    /** Less than this and the comparison is all noise; far more and little of the picture is in both. */
    private static boolean turned(FrameSlot a, FrameSlot b) {
        // The view's forward axis, in view space the third row of the rotation.
        double dot = a.viewRot.m02() * b.viewRot.m02() + a.viewRot.m12() * b.viewRot.m12() + a.viewRot.m22() * b.viewRot.m22();
        double degrees = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, dot))));
        return degrees > 0.7 && degrees < 20;
    }

    /** One small image of pairs (four half floats each). Package-private for checks without a game. */
    static void add(ByteBuffer data) {
        int n = 0;
        double[][] v = new double[W * H][];
        for (int i = 0; i < W * H; i++) {
            float lb = Float.float16ToFloat(data.getShort(i * 8)), la = Float.float16ToFloat(data.getShort(i * 8 + 2));
            float rb = Float.float16ToFloat(data.getShort(i * 8 + 4)), ra = Float.float16ToFloat(data.getShort(i * 8 + 6));
            if (!(lb > 0.02f && la > 0.02f && lb < 0.98f && la < 0.98f) || Math.abs(Math.log(lb / la)) > 0.25) continue;
            v[n++] = new double[]{lb, la, rb, ra};
        }
        if (n < 60) return;
        for (int c = 0; c < 2; c++) {
            for (int s = 0; s < STRENGTHS; s++) {
                double sum = 0, squares = 0;
                for (int i = 0; i < n; i++) {
                    double e = Math.log(undarkened(v[i][0], s * 0.1 * v[i][2], c) / undarkened(v[i][1], s * 0.1 * v[i][3], c));
                    sum += e;
                    squares += e * e;
                }
                // Without the mean: the whole picture getting brighter or darker (the pack's eye adaptation) is no edge.
                errors[c][s] = errors[c][s] * KEEP + squares - sum * sum / n;
            }
        }
        count = count * KEEP + n;
        decide();
    }

    /** The brightness before the darkening, whose result is l. q: strength times r^2. */
    private static double undarkened(double l, double q, int byBrightness) {
        if (q <= 1.0e-6) return l;
        if (byBrightness == 0) return l / (1 - Math.min(q, 0.95));
        double p = 1 - q; // l = x * (1 - q * (1 - x)), for x
        return (-p + Math.sqrt(p * p + 4 * q * l)) / (2 * q);
    }

    private static void decide() {
        if (count < 1500) return;
        int bestKind = 0, best = 0;
        for (int c = 0; c < 2; c++) {
            for (int s = 0; s < STRENGTHS; s++) {
                if (errors[c][s] < errors[bestKind][best]) {
                    bestKind = c;
                    best = s;
                }
            }
        }
        double least = errors[bestKind][best];
        double sure = (errors[0][0] - least) / Math.max(least / count, 1.0e-9);
        // Fainter than 0.2 cannot be seen, and small errors in the comparison add up to about 0.1.
        if (best < 2 || sure < (wanted > 0f ? UNSURE : SURE)) {
            if (wanted > 0f) VFrameGen.LOGGER.debug("Edge darkening: none");
            wanted = 0f;
            return;
        }
        double at = best;
        if (best < STRENGTHS - 1) { // the bottom of a parabola through the best three
            double l = errors[bestKind][best - 1], r = errors[bestKind][best + 1], bend = l - 2 * least + r;
            if (bend > 0) at += 0.5 * (l - r) / bend;
        }
        boolean first = wanted == 0f;
        kind = bestKind;
        wanted = (float) (at * 0.1);
        if (first) VFrameGen.LOGGER.info(String.format(java.util.Locale.ROOT,
                "The shader pack darkens the screen edges (strength %.2f%s): corrected in generated frames", wanted, kind == 1 ? ", dark places more" : ""));
    }

    /** For checks without a game. */
    static float measured() {
        return kind == 1 ? -wanted : wanted;
    }
}
