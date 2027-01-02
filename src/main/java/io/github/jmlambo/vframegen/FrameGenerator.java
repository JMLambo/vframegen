package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import io.github.jmlambo.vframegen.mixin.GameRendererAccessor;
import io.github.jmlambo.vframegen.mixin.MinecraftAccessor;
import io.github.jmlambo.vframegen.api.VFrameGenOverlays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.locks.LockSupport;

/**
 * Shows generated frames between real ones, built by reprojecting real frames.
 *
 * <p>Everything goes through Mojang's renderpearl API (textures, a render pipeline, the window
 * surface), so the same code runs on the Vulkan and the OpenGL backend. All methods run on the
 * render thread, called from the mixins in {@code io.github.jmlambo.vframegen.mixin}.
 *
 * <p><b>Interpolated mode</b> (default). Each real frame is held back for one game loop: at the end
 * of a loop, vanilla's present shows the held frame (A) and the one just finished (B) is held. The
 * frames between A and B are built from both. Nothing is drawn or submitted while the world (or a
 * shader pack) renders. On Vulkan they are handed to {@link PresentThread}, which shows each at
 * its time; otherwise they go out in the frame limiter's sleep (timed from a GPU fence on A), or at
 * the very start of the next loop, with the frame rate capped so there is room for them.
 * Needs three slots: A, B, and C, the frame being rendered.
 *
 * <p><b>Low-latency mode</b>. Nothing is held. Right after the camera for the coming real frame is
 * known, the last real frame is warped towards it and shown, then the real frame renders.
 */
public final class FrameGenerator {
    public static final FrameGenerator INSTANCE = new FrameGenerator();

    /**
     * With a shader pack that is not drawn by Iris, anything nearer than this (blocks) is taken to be the held item:
     * drawn with its depth squeezed, it reads far nearer than any block. (See lockedDepth.)
     */
    private static final float LOCKED_DISTANCE = 0.2f;
    /**
     * How far a shader pack smears the held item's colour into the world around it (depth of field with
     * chromatic aberration: up to 25 px at 1080p in Complementary and Euphoria Patches, and a little more
     * beside a bright item), as a share of the screen height.
     */
    private static final float PACK_REACH = 0.027f;
    // + entity count, and per source FrameSlot.MAX_ENTITIES x (box min, box max, motion).
    private static final int UBO_SIZE = 7 * 64 + 6 * 16 + 2 * FrameSlot.MAX_ENTITIES * 5 * 16 + 2 * 64 + 3 * 16 + 4 * 16 + 3 * 16;

    /** What vanilla's blit + present show at the end of this loop. */
    public enum Present { VANILLA, HELD }

    // --- GPU resources --------------------------------------------------------------------------
    // Output size (the window). With render scale, depth and the pre-hand image are smaller.
    private int width = -1;
    private int height = -1;
    private int renderWidth = -1;
    private int renderHeight = -1;
    private GpuFormat colorFormat;
    private GpuFormat depthFormat;
    private final FrameSlot[] slots = {new FrameSlot("slot 0"), new FrameSlot("slot 1"), new FrameSlot("slot 2")};
    private GpuTexture outTex;
    private GpuTextureView outView;
    private GpuBuffer ubo;
    /**
     * The entities' model parts (reproject.fsh FrameGenPartsA0/A1/B0/B1): 8 vec4 per part, 128 parts to a
     * block (16 KiB, the least an OpenGL driver must allow for one block), two blocks per source.
     */
    private final GpuBuffer[] partsUbo = new GpuBuffer[4];
    private static final String[] PARTS_UNIFORMS = {"FrameGenPartsA0", "FrameGenPartsA1", "FrameGenPartsB0", "FrameGenPartsB1"};
    private static final int PARTS_BLOCK_PARTS = 128;
    private static final int PARTS_UBO_SIZE = PARTS_BLOCK_PARTS * 8 * 16;
    private final ByteBuffer partsData = org.lwjgl.system.MemoryUtil.memAlloc(PARTS_UBO_SIZE).order(java.nio.ByteOrder.nativeOrder());
    private GpuBuffer maskUbo;
    private static final int MASK_UBO_SIZE = 2 * 16 + 64 + 4 * 16 + 16 + HeldGlow.MAX * 32;
    private RenderPipeline maskPipeline;
    // Motion blur (motionblur.fsh): its output, and the camera of the frame shown before.
    private GpuTexture blurTex;
    // Vulkan with a present queue: buffers generated frames wait in until due (PresentQueue).
    private final GpuTexture[] pendingTex = new GpuTexture[PresentQueue.SLOTS];
    private GpuTextureView blurView;
    private GpuBuffer blurUbo;
    private static final int BLUR_UBO_SIZE = 3 * 64 + 11 * 16 + FrameSlot.MAX_ENTITIES * 3 * 16;
    // Vanilla's vignette, taken from this real frame's GUI (drawn by motionblur.fsh).
    private static final Identifier VIGNETTE = Identifier.withDefaultNamespace("textures/misc/vignette.png");
    // vignetteOn is what shown frames use; vignetteNext is set while this loop's GUI is extracted,
    // and becomes vignetteOn when this loop's real frame is shown. Generated frames drawn at the
    // start of a loop (present thread off) keep the previous real frame's vignette.
    private boolean vignetteOn;
    private boolean vignetteNext;
    // A mod that caches the HUD in layers (Gnetum) draws the vignette on only some loops, so the
    // last vignette is kept this long instead of vanishing on the loops that skip it.
    private static final long VIGNETTE_HOLD_NS = 500_000_000L;
    private long vignetteLastNs;
    private int vignetteNextArgb;
    private boolean vignetteLogged;
    private float vignetteR, vignetteG, vignetteB;
    // The F3 crosshair, taken from the latest real frame's 3D HUD (drawn by motionblur.fsh).
    private boolean crosshairOn;
    private float crosshairFov = 70f;
    private int crosshairGuiScale = 1;
    private final Map<GpuFormat, RenderPipeline> blurPipelines = new HashMap<>();
    private final Vector3d prevShownPos = new Vector3d();
    private final Matrix4f prevShownViewRot = new Matrix4f();
    private final Matrix4f prevShownProj = new Matrix4f();
    private boolean prevShownValid;
    // The real frame the last generated frame was built from (its depth), and that frame's camera.
    private FrameSlot genSrc;
    private final Vector3d genPos = new Vector3d();
    // GPU time of the reprojection pass, from timestamp queries read back a few frames later.
    private final ArrayDeque<GpuQueryPool> gpuTimers = new ArrayDeque<>();
    private boolean gpuTimersUnsupported;
    private long gpuPassNs;
    private int gpuPassCount;
    // Smoothed GPU time of one generated frame (0: not measured yet), for adaptive mode's budget.
    private double gpuPassAvgNs;
    private int gpuPassStale; // timers still pending from before the last invalidate()
    // Smoothed render-thread time to hand one generated frame over (blit, submit, present). Small
    // while the GPU keeps up; when it is overloaded the hand-over waits for it, so this grows: the
    // copies, presents and other programs' GPU work (a screen recorder) the pass timer can't see.
    private double genWallAvgNs;
    // Smoothed time per generated frame that pacing held the next real frame back at the start of a
    // loop (0 for frames that went out during the limiter's sleep: that time was idle anyway). It
    // delays the real frame as much as drawing does, so the budget counts it: left out, a heavy
    // shader pack (no sleep to hide in, a long loop to wait in) took 65 real fps down to 30.
    private double genHoldAvgNs;

    // Last time either cost average got a sample; the budget decays them when none comes (below).
    private long costSampleNs;
    // No single sample may be worth more than this: a bad timestamp or a one-off stall (a world
    // loading) must not push the budget to "no generated frames" for long.
    private static final long COST_SAMPLE_MAX_NS = 50_000_000L;

    private void noteGenHold(long ns) {
        ns = Math.min(ns, COST_SAMPLE_MAX_NS);
        costSampleNs = System.nanoTime();
        genHoldAvgNs = genHoldAvgNs <= 0 ? ns : genHoldAvgNs + (ns - genHoldAvgNs) * 0.05;
    }

    private void noteGenWall(long ns) {
        ns = Math.min(ns, COST_SAMPLE_MAX_NS);
        costSampleNs = System.nanoTime();
        genWallAvgNs = genWallAvgNs <= 0 ? ns : genWallAvgNs + (ns - genWallAvgNs) * 0.05;
    }
    private final Map<String, RenderPipeline> pipelines = new HashMap<>();
    private boolean broken;

    // --- which slot is what -----------------------------------------------------------------------
    private FrameSlot shown;     // A: last real frame on screen
    private FrameSlot held;      // B: next real frame, not shown yet (interpolated mode)
    private FrameSlot building;  // C: the frame being rendered in this loop

    // --- the real frame being rendered right now ------------------------------------------------
    private long frameExtractNs;
    private boolean frameProjCaptured;
    private final Matrix4f frameProj = new Matrix4f();
    private boolean frameWorldDepthCaptured;
    // The camera view the world was drawn with under Aetherium (see captureOpaqueDepth).
    private final Matrix4f frameDrawnView = new Matrix4f();
    private boolean frameDrawnViewCaptured;
    /** The depth was taken before water and other translucents were drawn (captureOpaqueDepth). */
    private boolean frameOpaqueDepthCaptured;
    /** The depth was also taken before entities were drawn (captureTerrainDepth). */
    private boolean frameTerrainDepthCaptured;
    private boolean frameOwnBodyDrawn;
    private boolean frameHandCaptured;
    private boolean frameWorldCaptured;
    private Present present = Present.VANILLA;

    // --- pacing (interpolated mode) ----------------------------------------------------------------
    // After vanilla's present puts the held frame B on screen, the frames between A (= shown, B
    // before it) ... are shown while the game is not rendering the world: in the frame limiter's
    // sleep, or failing that at the very start of the next loop. Never while the world renders: a
    // shader pack is in the middle of its own work then.
    private boolean genPlanned;            // frames between shown and held still to show
    private int nextFrame;                 // next generated frame (1..M-1)
    private int frames;                    // M, the multiplier, fixed per pair of real frames
    private long genStartNs;               // when the real frame before them was on screen
    private long lastStartNs;
    private double realIntervalNs;         // average time between real frames reaching the screen
    private double realDoneLagNs;          // from vanilla's present() returning to the GPU finishing it
    private com.mojang.renderpearl.api.commands.GpuFence realFence;
    private long limiterExitNs;
    // Idle time in the last loop: the frame limiter's sleep (0 if it did not run) plus low-latency
    // pacing's own wait, which the limiter then did not have to sleep. Low-latency mode without
    // the present thread may spend at most this much of the loop pacing its generated frames.
    private long limiterEnterNs;
    private long loopStartNs;
    private long lastSleepNs;
    private long paceWaitedNs;
    private long idleNs;
    private boolean noAcquireAfterPresent;
    private boolean capture;

    // --- debug: estimated on-screen times (temporary) ---------------------------------------------
    // Real frames: when the GPU finished them (fence), else present() + the measured lag.
    // Generated frames: when presented (the GPU is otherwise idle then), but never before the real
    // frame ahead of them. Gaps between consecutive ones are logged once a second.
    private long lastScreenNs;
    private boolean lastScreenReal;
    private double gapRgSum, gapGrSum, gapScrMin = Double.MAX_VALUE, gapScrMax;
    private int gapRgN, gapGrN;
    private final int[] gapBuckets = new int[6]; // <4, 4-8, 8-12, 12-20, 20-30, >=30 ms

    private void screenEvent(long t, boolean real) {
        if (lastScreenNs != 0 && t >= lastScreenNs) {
            double g = (t - lastScreenNs) / 1e6;
            if (g < 250) {
                if (lastScreenReal && !real) { gapRgSum += g; gapRgN++; unevenRg += g; unevenRgN++; }
                if (!lastScreenReal && real) { gapGrSum += g; gapGrN++; unevenGr += g; unevenGrN++; }
                gapScrMin = Math.min(gapScrMin, g);
                gapScrMax = Math.max(gapScrMax, g);
                gapBuckets[g < 4 ? 0 : g < 8 ? 1 : g < 12 ? 2 : g < 20 ? 3 : g < 30 ? 4 : 5]++;
            }
        }
        lastScreenNs = Math.max(t, lastScreenNs);
        lastScreenReal = real;
        checkUneven(t);
    }

    // Without the present thread (OpenGL), generated frames can only go out on time when the GPU has
    // idle time between frames. With none they go out late, just before the next real frame (a
    // Radeon 660M: 24 ms after a real frame, then the real one 1.5 ms later), and motion judders
    // (moving mobs look torn; the screen can flicker in brightness). Judged on the gaps on screen:
    // an RTX 4050 on OpenGL missed the exact due times as often but its gaps were even (6.3 / 7.6 ms).
    // Said once per session, in the log.
    private double unevenRg, unevenGr;
    private int unevenRgN, unevenGrN, unevenWindows;
    private long unevenWindowStart;
    private boolean unevenWarned;

    private void checkUneven(long now) {
        if (unevenWarned) return;
        if (unevenWindowStart == 0) unevenWindowStart = now;
        if (now - unevenWindowStart < 5_000_000_000L) return;
        boolean bad = false;
        if (!presentThreadActive() && unevenRgN >= 50 && unevenGrN >= 50) {
            double rg = unevenRg / unevenRgN, gr = unevenGr / unevenGrN;
            bad = Math.max(rg, gr) > 3.0 * Math.max(0.1, Math.min(rg, gr));
            unevenWindows = bad ? unevenWindows + 1 : 0;
            if (unevenWindows >= 2) {
                unevenWarned = true;
                VFrameGen.LOGGER.warn("Generated frames cannot be shown evenly here: on screen, {} ms after a real frame, then {} ms "
                                + "until the next one ({} backend; the GPU has no time to spare between frames). Motion may judder, "
                                + "moving mobs may look torn and the screen may flicker in brightness. Frame generation is smoothest "
                                + "on Vulkan, where generated frames are shown from their own thread; on a GPU this busy, upscaling "
                                + "and anti-aliasing without frame generation may play better.",
                        String.format(Locale.ROOT, "%.1f", rg), String.format(Locale.ROOT, "%.1f", gr), backendName());
            }
        }
        if (!bad) unevenWindows = 0;
        unevenRg = unevenGr = 0;
        unevenRgN = unevenGrN = 0;
        unevenWindowStart = now;
    }

    private void logPacing() {
        if (gapRgN + gapGrN == 0 || !VFrameGen.config().debugPacingLog) {
            gapRgSum = gapGrSum = 0;
            gapRgN = gapGrN = 0;
            gapScrMin = Double.MAX_VALUE;
            gapScrMax = 0;
            java.util.Arrays.fill(gapBuckets, 0);
            return;
        }
        VFrameGen.LOGGER.info("[pacing debug] on-screen gaps: real->generated avg {} ms ({}), generated->real avg {} ms ({}), min {} max {} ms, buckets <4:{} 4-8:{} 8-12:{} 12-20:{} 20-30:{} 30+:{}",
                String.format(Locale.ROOT, "%.1f", gapRgN == 0 ? 0 : gapRgSum / gapRgN), gapRgN,
                String.format(Locale.ROOT, "%.1f", gapGrN == 0 ? 0 : gapGrSum / gapGrN), gapGrN,
                String.format(Locale.ROOT, "%.1f", gapScrMin), String.format(Locale.ROOT, "%.1f", gapScrMax),
                gapBuckets[0], gapBuckets[1], gapBuckets[2], gapBuckets[3], gapBuckets[4], gapBuckets[5]);
        gapRgSum = gapGrSum = 0;
        gapRgN = gapGrN = 0;
        gapScrMin = Double.MAX_VALUE;
        gapScrMax = 0;
        java.util.Arrays.fill(gapBuckets, 0);
    }

    // --- timing and stats -----------------------------------------------------------------------
    private long lastRealPresentNs;
    private double lastGenF;
    private final Vector3d lastGenPos = new Vector3d();
    private double emaLoopNs;
    private long lastAnyPresentNs;
    private long genCostNs;
    private boolean submittingGenerated;
    private long costSubmitNs, costPresentNs, costAcquireNs;
    private double gapSumMs;
    private double gapMaxMs;
    private int gapCount;
    private long statsStartNs;
    private int statsReal;
    private int statsGenerated;
    private long secStartNs;
    private int secReal;
    private int secGenerated;
    private int lastSecReal;
    private int lastSecGenerated;
    private final TreeMap<String, Integer> statsSkips = new TreeMap<>();
    private final StringBuilder captureLog = new StringBuilder();
    private boolean debugView;

    // --- scratch --------------------------------------------------------------------------------
    private final Matrix4f dstProj = new Matrix4f();
    private final Matrix4f dstViewRot = new Matrix4f();
    /**
     * Debug text (the F3 screen, or the always-on entries such as the fps line) is drawn from the top
     * left corner of the screen, a line each (the fps entry has two: the game's and VFrameGen's). Does
     * it reach the minimap's box (m: Compat.xaeroMinimapState, GUI units)? The F3 screen covers the
     * whole left column. Lines are counted generously (3 per entry), as the entries can have several.
     */
    private static boolean debugTextOverMinimap(float[] m) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.debugEntries.isOverlayVisible()) return true;
        int entries = mc.debugEntries.getCurrentlyEnabled().size();
        if (entries == 0) return false;
        float boxLeft = m[0] + (int) (20f * m[5]), boxTop = m[1] + (int) (5f * m[5]);
        return boxLeft < 330f && boxTop < 2f + 10f * (3 * entries + 1);
    }

    /** The camera's yaw (as the game's Camera reports it, degrees) at the frame being generated. */
    private float dstCamYaw;
    private final Matrix4f curProj = new Matrix4f();
    private final Quaternionf q0 = new Quaternionf();
    private final Quaternionf q1 = new Quaternionf();
    private final Quaternionf q2 = new Quaternionf();
    private final Vector4f v4 = new Vector4f();

    private FrameGenerator() {
    }

    public String backendName() {
        GpuDevice device = RenderSystem.tryGetDevice();
        return device == null ? "?" : device.getDeviceInfo().backendName();
    }

    /** Real and generated frames shown in the last full second, for the F3 screen. */
    public int realFps() {
        return lastSecReal;
    }

    public int generatedFps() {
        return lastSecGenerated;
    }

    /** Forget all kept frames, e.g. after a toggle, a settings change or a world change. */
    public void invalidate() {
        for (FrameSlot s : slots) {
            s.valid = false;
            s.hasFinal = false;
        }
        shown = null;
        held = null;
        building = null;
        genPlanned = false;
        memoryValid = false;
        // The auto cap's samples carry over between seconds; not across a pause or settings change.
        fitCount = missCount = roomySeconds = badSeconds = 0;
        stepCheckSeconds = capHoldSeconds = 0;
        capHoldNext = 30;
        missBeforeStep = -1;
        sliding = false;
        minSlackMs = Double.MAX_VALUE;
        // A settings change can change what a generated frame costs: measure it again.
        resetAdaptiveBudget();
    }

    /**
     * Forget what adaptive mode learned (the cost of a generated frame, the drop ceiling, the
     * carry). They are only updated while frames are generated, so a bad estimate (a spike while a
     * world loaded) that held generation near 1x was never corrected: adaptive mode stayed off
     * until a settings change called this.
     */
    private void resetAdaptiveBudget() {
        gpuPassAvgNs = 0;
        genWallAvgNs = 0;
        genHoldAvgNs = 0;
        gpuPassStale = gpuTimers.size();
        dropCeiling = FrameGenConfig.ADAPTIVE_MAX_MULTIPLIER;
        adaptiveCarry = 0;
    }

    // What adaptive mode's learned state belongs to: a new world or a mode switch starts it over.
    private java.lang.ref.WeakReference<Object> adaptiveLevel = new java.lang.ref.WeakReference<>(null);
    private FrameGenConfig.Mode adaptiveMode;


    /** Frames are shown by {@link PresentThread} (Vulkan): no cap, no sleeping on the render thread. */
    private boolean presentThreadActive() {
        return PresentThread.enabled() && "Vulkan".equalsIgnoreCase(backendName());
    }

    private boolean interpolated() {
        return VFrameGen.config().mode == FrameGenConfig.Mode.INTERPOLATED;
    }

    private boolean active() {
        return !broken && VFrameGen.config().enabled;
    }

    /**
     * Have vanilla recreate the swapchain at the next loop, as it does after a failed acquire.
     * (Invalid alone only stops acquiring and presenting: nothing would ever reconfigure it.)
     */
    /** The frames per real frame the Vulkan swapchain was last sized for; -1 before the first one (or on OpenGL). */
    public static volatile int surfaceFrames = -1;

    /** After a settings screen saved: drop generated frames, and resize the swapchain if the multiplier changed. */
    public static void afterConfigSaved(Minecraft mc) {
        INSTANCE.invalidate();
        if (surfaceFrames >= 0 && VFrameGen.config().maxFramesPerReal() != surfaceFrames) {
            recreateSurface(mc);
        }
    }

    public static void recreateSurface(Minecraft mc) {
        MinecraftAccessor acc = (MinecraftAccessor) mc;
        acc.vframegen$setSurfaceIsInvalid(true);
        acc.vframegen$setWindowSurfaceNeedsReconfiguring(true);
    }

    private void fail(RuntimeException e) {
        broken = true;
        invalidate();
        // A draw that failed while binding textures leaves the game's OpenGL texture unit selected out of
        // range, and the next texture upload of the game itself (text, say) crashed on it.
        try {
            if ("OpenGL".equalsIgnoreCase(backendName())) GlState.resetActiveTexture();
        } catch (Throwable ignored) {
        }
        VFrameGen.LOGGER.error("Frame generation failed and has been switched off for this session", e);
    }

    // =============================================================================================
    // Game loop hooks
    // =============================================================================================

    /** Start of a game loop (vanilla has acquired this loop's swapchain image). */
    public void loopStart(Minecraft mc) {
        StallProbe.loopStart();
        VsyncGuard.enforce(mc);
        PackBlurCheck.tick(mc);
        Compat.aetheriumFrameStart();
        // Vanilla skips its limiter at 260+ (unlimited, auto cap off): no sleep this time, so no
        // time to pace low-latency frames in either (the old estimate would delay real frames).
        if (loopStartNs != 0 && limiterExitNs < loopStartNs) lastSleepNs = 0;
        // A limiter that (almost) did not sleep: the loop had no idle time left, pacing's wait
        // included. Nothing next loop, which then measures the limiter's real sleep again.
        idleNs = lastSleepNs > 500_000L ? lastSleepNs + paceWaitedNs : 0;
        paceWaitedNs = 0;
        loopStartNs = System.nanoTime();
        frameProjCaptured = false;
        frameDrawnViewCaptured = false;
        frameWorldDepthCaptured = false;
        frameOpaqueDepthCaptured = false;
        beforeBlocksCaptured = false;
        packBeforeCaptured = packAfterCaptured = false;
        if (packCurveView != null && !Compat.irisShadersActive()) closePackScene();
        frameTerrainDepthCaptured = false;
        frameOwnBodyDrawn = false;
        NameTags.beginFrame();
        HeldGlow.beginFrame();
        frameHandCaptured = false;
        frameWorldCaptured = false;
        building = null;
        if (presentThreadActive() && PresentThread.takeSurfaceLost()) {
            recreateSurface(mc);
        }
        if (!active() || !interpolated() || !genPlanned || presentThreadActive()) return;
        // Generated frames that found no room in the frame limiter's sleep (no cap, or the game
        // could not keep it): show them now, before this loop records any world rendering.
        try {
            showGenerated(mc, true);
        } catch (RuntimeException e) {
            fail(e);
        }
        genPlanned = false;
    }

    /** The camera for the coming real frame has been extracted; it has not been rendered yet. */
    public void afterExtract(Minecraft mc) {
        StallProbe.mark("extract");
        frameExtractNs = System.nanoTime();
        // First-person Model draws it in first person; vanilla draws it in third person, where the camera
        // circles the player and its model (and name tag) stays put on screen like a held item.
        frameOwnBodyDrawn = (Compat.ownBodyDrawn() || !mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.isFirstPerson)
                && cameraEntityListed(mc.gameRenderer);
        if (!active() || interpolated()) return;
        try {
            generateLowLatency(mc);
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /**
     * Minecraft's frame limiter is about to sleep until the next loop may start. Nothing renders
     * now: the generated frames between the frame vanilla just put on screen and the held one go
     * out here, each at its time.
     */
    public void beforeLimiterSleep(Minecraft mc, int limit) {
        limiterEnterNs = System.nanoTime();
        if (!active() || !interpolated() || !genPlanned || presentThreadActive()) return;
        long nominal = 1_000_000_000L / Math.max(1, limit);
        long sleepEnd = limiterExitNs != 0 ? limiterExitNs + nominal : System.nanoTime();
        try {
            showGenerated(mc, false, sleepEnd);
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /**
     * The frame rate limit vanilla is about to apply. With frame generation on and no limit set,
     * real frames are capped at refresh rate / multiplier: generated frames need idle time.
     */
    private int lastAutoCap;
    // Adaptive auto cap: generated frames must fit in the idle time between real frames (the
    // limiter's sleep). Counted per second; the cap comes down while they do not, and goes back up
    // when there is room to spare.
    private int capAdjust;
    private int fitCount, missCount, roomySeconds, badSeconds;
    private double minSlackMs = Double.MAX_VALUE;
    private int capFloor = 30;
    // Checking a step down: seconds left, the late share before it, and a pause after a useless one.
    private int stepCheckSeconds, capHoldSeconds;
    private double missBeforeStep = -1;
    private int capHoldNext = 30;
    // Stepping down: the adjustment from before the first step, to go back to if it does not help.
    private boolean sliding;
    private int slideStartAdjust;

    private void adaptCap() {
        // Changing the cap resets vanilla's limiter and the pacing estimate (one hitch each time),
        // so it changes rarely: down after two bad seconds in a row, up after ten roomy ones.
        // The wait after a useless step runs on wall-clock seconds (this runs once a second). A step is
        // judged only once enough generated frames were counted (below), which on a slow GPU takes
        // several seconds per tick.
        if (capHoldSeconds > 0) capHoldSeconds--;
        int total = fitCount + missCount;
        if (total >= 10 && lastAutoCap > 0) {
            double missRate = (double) missCount / total;
            boolean bad = missCount * 5 > total; // more than 20% early or late
            // (Some slack measured: frames made at loop start have none.)
            boolean roomy = missCount == 0 && minSlackMs < Double.MAX_VALUE && minSlackMs > 4.0;
            badSeconds = bad ? badSeconds + 1 : 0;
            roomySeconds = roomy ? roomySeconds + 1 : 0;
            // Generated frames fit again: the way down so far is kept.
            if (!bad && stepCheckSeconds == 0) sliding = false;
            if (stepCheckSeconds > 0 && --stepCheckSeconds == 0 && missRate > missBeforeStep * 0.75) {
                // The last step down did not make generated frames fit (the GPU, not the idle
                // time, is the limit): it only cost real frames. Undo the whole way down since
                // generated frames last fit (keeping steps that only seemed to help, since the late
                // share is noisy, ratcheted it down), and wait before trying again. Without this a
                // GPU-bound system went all the way down to the floor.
                capAdjust = slideStartAdjust;
                // Longer each time it does not help (each change is a small hitch): 30 s up to 5 min.
                capHoldSeconds = capHoldNext;
                capHoldNext = Math.min(300, capHoldNext * 2);
                badSeconds = 0;
                sliding = false;
                if (VFrameGen.config().debugPacingLog) VFrameGen.LOGGER.info("Auto frame cap: lowering did not help ({}% -> {}% late), back up",
                        Math.round(missBeforeStep * 100), Math.round(missRate * 100));
            } else if (badSeconds >= 2) {
                if (capHoldSeconds == 0 && stepCheckSeconds == 0 && lastAutoCap - 2 >= capFloor) {
                    if (!sliding) slideStartAdjust = capAdjust;
                    sliding = true;
                    capAdjust += 2;
                    missBeforeStep = missRate;
                    stepCheckSeconds = 3; // judged on the third second at the new cap
                }
                badSeconds = 0;
            } else if (stepCheckSeconds == 0 && missBeforeStep >= 0 && capAdjust > 0 && capHoldSeconds == 0) {
                // A step that held: the next useless one waits the shortest time again.
                capHoldNext = 30;
                missBeforeStep = -1;
            }
            if (roomySeconds >= 10 && capAdjust > 0) {
                capAdjust -= 2;
                roomySeconds = 0;
            }
            fitCount = missCount = 0;
            minSlackMs = Double.MAX_VALUE;
        }
        // Fewer than ten generated frames this second (adaptive's GPU budget can allow only a few
        // on a slow GPU): keep counting into the next second, so the cap can still come back up.
    }

    /**
     * The refresh rate of the monitor the window is on, rounded up to a whole number (179.96 Hz
     * reads 180), or 60 if unknown. (Its current mode: the window's "active video mode" is the
     * fullscreen setting and read 60 Hz on a 120 Hz screen.)
     */
    public static int detectedRefreshHz(Minecraft mc) {
        float refresh = 0f;
        try {
            refresh = mc.getWindow().findBestMonitor().currentMode().getRefreshRate();
        } catch (RuntimeException ignored) {
        }
        if (!(refresh >= 30f)) return 60;
        // Up, but not past a rate that is whole up to rounding error (60.0001 stays 60).
        return (int) Math.ceil(refresh - 0.05f);
    }

    public int frameLimit(Minecraft mc, int limit) {
        if (limit < 260 || !active() || !VFrameGen.config().autoCap) return limit;
        // Both modes are capped: generated frames past what the display can show are wasted (and with
        // the present thread they queue up behind each other), and low-latency mode without the
        // present thread paces its generated frames in the limiter's idle time.
        if (mc.level == null || mc.isPaused()) return limit;
        float refresh = VFrameGen.config().displayHz > 0 ? VFrameGen.config().displayHz : detectedRefreshHz(mc);
        int m = Math.clamp(VFrameGen.config().multiplier, 2, FrameGenConfig.MAX_MULTIPLIER);
        // Adaptive: real frames never beyond the target (frame generation makes up the rest).
        int full = VFrameGen.config().adaptive ? VFrameGen.config().targetFps
                : Math.max(1, (int) Math.floor(refresh / m));
        capFloor = Math.min(full, Math.max(20, full / 2));
        // With the present thread no idle time is needed: just never make more frames than the
        // display can show (the extra ones would be dropped unevenly).
        // The idle-time adjustment is measured (and recovered) only while interpolated frames are
        // generated. With adaptive generation at 1 frame per real frame nothing measures it, so
        // drop it: otherwise a lowered cap could hold the real frame rate below the target forever.
        if (VFrameGen.config().adaptive && adaptiveMultiplier() <= 1.0 + 1.0e-6) {
            capAdjust = 0;
            // Nothing is being stepped any more: a pending check would otherwise restore the
            // adjustment that was just dropped.
            stepCheckSeconds = 0;
            sliding = false;
            missBeforeStep = -1;
        }
        // A screen that stops generation: no frames to make room for (the adjustment is kept for later).
        boolean screenBlocks = VFrameGen.config().disableWhileScreenOpen && mc.gui.screen() != null;
        // Fixed low latency only needs the cap while it generates (interpolated keeps it: changing
        // the cap is a hitch, and the held frame needs a steady rate).
        if (!interpolated() && !VFrameGen.config().adaptive && (screenBlocks || lowLatencyEffectBlocks(mc))) return limit;
        // The head inside a block stops both modes (see viewBlocked): without generated frames, a
        // fixed cap of refresh / multiplier would be all that is shown (15 fps at 60 Hz and 4x).
        if (!VFrameGen.config().adaptive && viewBlocked(mc)) return limit;
        int cap = presentThreadActive() || !interpolated() || screenBlocks ? full : Math.max(capFloor, full - capAdjust);
        if (!interpolated() && !VFrameGen.config().adaptive) {
            // Fixed low latency skips real frames older than maxRealFrameAgeMs: never cap below that
            // rate (with 25% margin), or a high multiplier on a low-refresh display would leave gaps.
            int ageMs = Math.max(1, VFrameGen.config().maxRealFrameAgeMs);
            cap = Math.max(cap, (int) Math.ceil(1250.0 / ageMs));
        }
        if (cap != lastAutoCap) {
            lastAutoCap = cap;
            if (VFrameGen.config().debugPacingLog) VFrameGen.LOGGER.info("Auto frame cap: {} real fps ({} Hz display / {}x, minus {} so generated frames fit)", cap, refresh, m, capAdjust);
        }
        return cap;
    }

    /** Nausea, a portal or the head inside a block: low-latency mode generates nothing (see generateLowLatency). */
    private static boolean lowLatencyEffectBlocks(Minecraft mc) {
        var level = mc.gameRenderer.gameRenderState().levelRenderState;
        PlayerRenderState player = level == null ? null : level.playerRenderState;
        return player != null && (player.nauseaEffectIntensity > 0 || player.portalEffectIntensity > 0 || viewBlocked(player));
    }

    private static boolean viewBlocked(Minecraft mc) {
        var level = mc.gameRenderer.gameRenderState().levelRenderState;
        return level != null && viewBlocked(level.playerRenderState);
    }

    /**
     * The player's head is inside a block, and the game covers the screen with it. Generated frames
     * are made from the image before that cover is drawn (GameRenderer.render3dHud), so they would
     * not have it.
     */
    private static boolean viewBlocked(PlayerRenderState player) {
        return player != null && player.blockOverlay != null;
    }

    /** The frame limiter's sleep is over: the next loop starts. */
    public void afterLimiterSleep() {
        limiterExitNs = System.nanoTime();
        if (limiterEnterNs != 0) {
            long slept = limiterExitNs - limiterEnterNs;
            // The latest sleep, not an average: when it shrinks, waiting longer would delay the real frame.
            if (slept >= 0 && slept < 250_000_000L) lastSleepNs = slept;
        }
    }

    private void showGenerated(Minecraft mc, boolean loopStart) {
        showGenerated(mc, loopStart, Long.MAX_VALUE);
    }

    /**
     * Show the generated frames between shown (A) and held (B) that are due by {@code until}.
     * loopStart: vanilla has acquired this loop's image (present, then acquire again for it), and
     * the frames are shown now even if late. Otherwise (the limiter sleep) one image is acquired
     * per frame and none is left acquired, or vanilla's next loop would not start.
     */
    private void showGenerated(Minecraft mc, boolean loopStart, long until) {
        GpuSurface surface = mc.windowSurface();
        if (!canInterpolate(mc, loopStart)) {
            genPlanned = false;
            return;
        }
        if (genStartNs == 0) {
            // When A (presented at the end of the last loop) really reached the screen: the GPU
            // finishes it well after present() returns, by many ms with a shader pack.
            long now = System.nanoTime();
            long wait = Math.min(until, now + 100_000_000L) - now;
            if (realFence != null && !loopStart && wait > 0 && realFence.awaitCompletion(wait)) {
                now = System.nanoTime();
                realDoneLagNs = ema(realDoneLagNs, now - lastRealPresentNs);
                genStartNs = now;
            } else {
                genStartNs = lastRealPresentNs + (long) realDoneLagNs;
            }
            screenEvent(genStartNs, true);
            if (lastStartNs != 0) {
                long d = genStartNs - lastStartNs;
                if (d > 0 && d < 250_000_000L) realIntervalNs = ema(realIntervalNs, d);
            }
            lastStartNs = genStartNs;
            if (!capture && DebugCapture.begin()) {
                capture = true;
                captureLog.setLength(0);
                captureLog.append(String.format(Locale.ROOT,
                        "mode=interpolated multiplier=%d real interval %.2f ms, A on screen %.2f ms after present() A->B ms=%.2f shaders=%s%n",
                        frames, realIntervalNs / 1e6, (genStartNs - lastRealPresentNs) / 1e6,
                        (held.extractNs - shown.extractNs) / 1e6, Compat.shaderPackActive()));
                DebugCapture.save(shown.finalImage, "0-real-A");
                saveCapturedFlow();
            }
            if (VFrameGen.config().debugFrameLog) DebugCapture.sequenceNote(String.format(Locale.ROOT, "previous real frame on screen %.2f ms after present(), interval %.2f ms",
                    (genStartNs - lastRealPresentNs) / 1e6, realIntervalNs / 1e6));
        }
        // Time between real frames: vanilla presents once per loop, so the loop period. (Measuring
        // it between pairs of frames that were generated between misses pairs that were skipped.)
        long interval = (long) (emaLoopNs > 0 ? emaLoopNs : realIntervalNs);
        boolean pace = VFrameGen.config().pacing == FrameGenConfig.Pacing.BALANCED;
        while (nextFrame < frames) {
            long due = genStartNs + interval * nextFrame / frames;
            // Not in this sleep: it goes out at the start of the next loop (judged there).
            if (!loopStart && due > until - 300_000L) return;
            if (!loopStart) minSlackMs = Math.min(minSlackMs, (until - due) / 1e6);
            long held = 0;
            if (pace) {
                // At the start of a loop, waiting holds the real frame back: only a little.
                long w0 = System.nanoTime();
                waitUntilAlways(loopStart ? Math.min(due, w0 + interval / (2L * frames)) : due);
                if (loopStart) held = System.nanoTime() - w0;
            }
            noteGenHold(held);
            // On time or not, wherever it went out: that is what the auto cap adapts to.
            long errNs = System.nanoTime() - due;
            if (errNs > -2_000_000L && errNs < 3_000_000L) fitCount++;
            else missCount++;
            if (!loopStart) {
                try {
                    surface.acquireNextTexture();
                } catch (SurfaceException e) {
                    recreateSurface(mc);
                    genPlanned = false;
                    return;
                }
            }
            noAcquireAfterPresent = !loopStart;
            boolean ok;
            try {
                ok = interpolateAndPresent(mc, surface, nextFrame / (double) frames, loopStart ? "loop start" : "limiter sleep");
            } catch (RuntimeException e) {
                if (!loopStart && surface.isAcquired()) {
                    try {
                        surface.present(); // never leave an image acquired here
                    } catch (RuntimeException ignored) {
                    }
                }
                throw e;
            } finally {
                noAcquireAfterPresent = false;
            }
            if (!ok) {
                genPlanned = false;
                return;
            }
            nextFrame++;
        }
        genPlanned = false;
        if (capture) {
            debugView = true;
            renderInterpolated((frames - 1) / (double) frames);
            debugView = false;
            DebugCapture.save(outTex, "8-debug-view");
            saveValidation();
        }
    }

    private static void waitUntilAlways(long target) {
        while (true) {
            long left = target - System.nanoTime();
            if (left <= 0) return;
            if (left > 1_500_000L) LockSupport.parkNanos(left - 1_000_000L);
            else Thread.onSpinWait();
        }
    }

    /**
     * Vanilla is about to blit its finished frame to the window. Keeps that frame, shows any
     * generated frames still due, and decides what vanilla's blit and present should show.
     *
     * @return the view vanilla should blit, or null to blit and present nothing this loop
     */
    public GpuTextureView beforeBlit(Minecraft mc, GpuTextureView vanillaView) {
        StallProbe.mark("world+gui");
        FrameSlot heldBefore = held, shownBefore = shown;
        GpuTextureView v = beforeBlit0(mc, vanillaView);
        GpuTextureView shownView = v;
        if (presentThreadActive()) PresentThread.setNext(PresentThread.Kind.REAL, 0, 0);
        // Signalled when the GPU has finished this loop's submission (the real frame and its blit).
        if (realFence != null) realFence.close();
        realFence = null;
        // (Low latency mode without a present thread has the next loop wait for it: generateLowLatency.)
        if (v != null && active() && (interpolated() || !presentThreadActive())) {
            try {
                realFence = RenderSystem.getDevice().createCommandEncoder().createFence();
            } catch (RuntimeException ignored) {
            }
        }
        if (!VFrameGen.config().debugFrameLog) {
            // (frame log off: nothing to record)
        } else if (v == null) {
            DebugCapture.sequenceFrame(null, "none", "nothing presented");
        } else if (present == Present.HELD && shown != null) {
            DebugCapture.sequenceFrame(shown.finalImage, "real", String.format(Locale.ROOT, "held frame, pos %.4f %.4f %.4f",
                    shown.pos.x, shown.pos.y, shown.pos.z));
        } else if (shownBefore != null && v == shownBefore.finalView) {
            DebugCapture.sequenceFrame(shownBefore.finalImage, "real-again", String.format(Locale.ROOT,
                    "previous frame shown again, pos %.4f %.4f %.4f", shownBefore.pos.x, shownBefore.pos.y, shownBefore.pos.z));
        } else {
            FrameSlot f = shown;
            DebugCapture.sequenceFrame(f != null ? f.finalImage : null, "real-direct", f == null ? "vanilla" : String.format(Locale.ROOT,
                    "newest frame directly, pos %.4f %.4f %.4f (held was %s)", f.pos.x, f.pos.y, f.pos.z, heldBefore == null ? "none" : "dropped"));
        }
        // This loop's GUI has been extracted: its vignette (or none) applies from this real frame on.
        long vignetteNow = System.nanoTime();
        if (vignetteNext) {
            vignetteOn = true;
            vignetteLastNs = vignetteNow;
            vignetteR = ((vignetteNextArgb >> 16) & 0xFF) / 255f;
            vignetteG = ((vignetteNextArgb >> 8) & 0xFF) / 255f;
            vignetteB = (vignetteNextArgb & 0xFF) / 255f;
        } else if (vignetteOn && vignetteNow - vignetteLastNs > VIGNETTE_HOLD_NS) {
            // Not drawn for a while: switched off, or the GUI is hidden.
            vignetteOn = false;
        }
        vignetteNext = false;
        return blurReal(shownView, vanillaView);
    }

    /** Motion blur for the real frame about to be shown (view): the slot it is, or vanilla's. */
    private GpuTextureView blurReal(GpuTextureView view, GpuTextureView vanillaView) {
        if (view == null || !active()) {
            prevShownValid = false;
            return view;
        }
        // Shown is the frame on screen now: the held one, or (vanilla view) the newest one.
        FrameSlot s = shown;
        if (s == null || !s.valid || (view != vanillaView && view != s.finalView)) {
            prevShownValid = false;
            return view;
        }
        try {
            return motionBlur(RenderSystem.getDevice().createCommandEncoder(), view, s, s.pos, s.viewRot, s.proj);
        } catch (RuntimeException e) {
            fail(e);
            return view;
        }
    }

    /**
     * Blur color (a frame about to be shown, for the camera pos / viewRot / proj) along the camera's
     * motion since the frame shown before it, using src's depth. Returns what to show: color itself
     * when blur is off or there is no previous frame to blur from.
     */
    private GpuTextureView motionBlur(CommandEncoder encoder, GpuTextureView color, FrameSlot src,
                                      Vector3d pos, Matrix4f viewRot, Matrix4f proj) {
        FrameGenConfig cfg = VFrameGen.config();
        boolean hadPrev = prevShownValid;
        Matrix4f prevViewProj = new Matrix4f(prevShownProj).mul(prevShownViewRot).translate(
                (float) (src.pos.x - prevShownPos.x), (float) (src.pos.y - prevShownPos.y), (float) (src.pos.z - prevShownPos.z));
        double jump = prevShownPos.distance(pos);
        long now = System.nanoTime();
        float shownDt = prevShownNs == 0 ? 0f : Math.min((now - prevShownNs) / 1.0e9f, 0.1f);
        prevShownNs = now;
        prevShownPos.set(pos);
        prevShownViewRot.set(viewRot);
        prevShownProj.set(proj);
        prevShownValid = true;
        // A teleport or respawn is not motion.
        boolean blur = cfg.motionBlur && hadPrev && jump <= cfg.maxCameraJumpBlocks;
        if ((!blur && !crosshairOn && !vignetteOn) || src == null || blurView == null) return color;
        if (!src.fixedMaskValid) {
            // An effect was switched on after this frame was captured (its mask is only drawn when
            // something reads it): draw it now, before this pass opens.
            if (!src.hasFinal) return color;
            try {
                buildFixedMask(src);
            } catch (RuntimeException e) {
                fail(e);
                return color;
            }
        }

        GpuDevice device = RenderSystem.getDevice();
        boolean zeroToOne = device.getDeviceInfo().isZZeroToOne();
        boolean reversedZ = ndcDepthAt(src.proj, 1.0f) > ndcDepthAt(src.proj, 100.0f);
        boolean handBuffer = src.hasHand && !Compat.shaderPackActive();
        boolean nearLock = (!handBuffer && src.firstPerson) || ownBodyLock(src);
        Matrix4f srcInvViewProj = new Matrix4f(src.proj).mul(src.viewRot).invert();
        Matrix4f curViewProj = new Matrix4f(proj).mul(viewRot).translate(
                (float) (src.pos.x - pos.x), (float) (src.pos.y - pos.y), (float) (src.pos.z - pos.z));
        try (MemoryStack stack = MemoryStack.stackPush()) {
            Std140Builder ub = Std140Builder.onStack(stack, BLUR_UBO_SIZE)
                    .putMat4f(srcInvViewProj).putMat4f(curViewProj).putMat4f(prevViewProj)
                    .putVec4(blur ? cfg.motionBlurStrength : 0f, reversedZ ? 1f : 0f, zeroToOne ? 1f : 0f, cfg.guiDiffThreshold)
                    .putVec4(1f / width, 1f / height, handBuffer ? 1f : 0f, nearLock ? 1f : 0f);
            putCrosshair(ub, viewRot);
            ub.putVec4(vignetteR, vignetteG, vignetteB, vignetteOn ? 1f : 0f);
            putBlurEntities(ub, src, shownDt, blur);
            ByteBuffer data = ub.get();
            encoder.writeToBuffer(blurUbo.slice(), data);
        }
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        // Before the pass: the first lookup loads (uploads) the texture, which can't happen inside one.
        GpuTextureView vignette = vignetteOn ? Minecraft.getInstance().getTextureManager().getTexture(VIGNETTE).textureView() : color;
        try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen motion blur", Passes.color(blurView), blurView, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(blurPipeline(colorFormat), pass.activeSubpass()));
            // Nearest, like the GUI / hand tests: a filtered tap next to the GUI would blend it in.
            pass.setUniform("Color", color, nearest);
            pass.setUniform("Fixed", src.fixedMaskView, nearest);
            pass.setUniform("Depth", src.depthView, nearest);
            pass.setUniform("Terrain", src.terrainDepthView, nearest);
            pass.setUniform("Vignette", vignette, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setUniform("MotionBlur", blurUbo);
            pass.draw(3, 1, 0, 0);
        }
        return blurView;
    }

    /**
     * Vanilla is about to draw the vignette with this color: true when this draws it instead
     * (frame gen on). Called while the GUI is extracted, every real frame with a vignette.
     */
    public boolean takeVignette(int argb) {
        if (!active()) return false;
        if (!vignetteLogged) {
            vignetteLogged = true;
            VFrameGen.LOGGER.info("Drawing the vignette on every shown frame");
        }
        vignetteNext = true;
        vignetteNextArgb = argb;
        return true;
    }

    /** Called at the start of each real frame's 3D HUD. */
    public void crosshairFrameStart() {
        crosshairOn = false;
    }

    /** Vanilla is about to draw the F3 crosshair: true when this draws it instead (frame gen on). */
    public boolean takeCrosshair(float hudFov, int guiScale) {
        if (!active()) return false;
        crosshairOn = true;
        crosshairFov = hudFov;
        crosshairGuiScale = guiScale;
        return true;
    }

    // Vanilla's crosshair: three axes from a point 1 block ahead, 0.01 * GUI scale long, turned by
    // the camera rotation (its rotateX / rotateY and mirrored scale are the view rotation), seen
    // through the 3D HUD projection.
    private static final float[][] CROSSHAIR_AXES = {{1f, 0f, 0f}, {0f, 1f, 0f}, {0f, 0f, 1f}};
    private static final float[][] CROSSHAIR_COLORS = {{1f, 0f, 0f}, {0f, 1f, 0f}, {0.5f, 0.5f, 1f}};

    private void putCrosshair(Std140Builder ub, Matrix4f viewRot) {
        if (!crosshairOn) {
            for (int i = 0; i < 7; i++) ub.putVec4(0f, 0f, 0f, 0f);
            return;
        }
        Matrix4f hudProj = new Matrix4f().perspective((float) Math.toRadians(crosshairFov), (float) width / height, 0.05f, 100f);
        Matrix3f rot = viewRot.normalize3x3(new Matrix3f());
        float len = 0.01f * crosshairGuiScale;
        Vector3f origin = new Vector3f(0f, 0f, -1f);
        Vector3f[] tips = new Vector3f[3];
        Integer[] order = {0, 1, 2};
        for (int i = 0; i < 3; i++) {
            float[] a = CROSSHAIR_AXES[i];
            tips[i] = rot.transform(new Vector3f(a[0], a[1], a[2])).mul(len).add(origin);
        }
        // Farthest first, so the nearest axis is drawn on top.
        java.util.Arrays.sort(order, (x, y) -> Float.compare(tips[x].z, tips[y].z));
        Vector4f o = hudProj.transform(new Vector4f(origin, 1f));
        ub.putVec4(o.x / o.w * 0.5f + 0.5f, o.y / o.w * 0.5f + 0.5f, 1f, 1f);
        for (int i : order) {
            Vector4f c = hudProj.transform(new Vector4f(tips[i], 1f));
            ub.putVec4(c.x / c.w * 0.5f + 0.5f, c.y / c.w * 0.5f + 0.5f, 0f, 0f);
        }
        for (int i : order) {
            float[] c = CROSSHAIR_COLORS[i];
            ub.putVec4(c[0], c[1], c[2], 1f);
        }
    }

    private long prevShownNs;

    /**
     * Moving entities, for motion blur: where each one's box is (relative to src's camera) and how
     * far it moved since the frame shown before. A mob the camera follows stays sharp.
     */
    private void putBlurEntities(Std140Builder ub, FrameSlot src, float dt, boolean on) {
        int n = on ? src.entityCount : 0;
        while (n > 0 && src.entityIds[n - 1] < 0) n--; // Kangetsu Lyrics' lines (last): not entities
        ub.putVec4(n, src.hasTerrainDepth ? 1f : 0f, 0f, 0f);
        for (int i = 0; i < FrameSlot.MAX_ENTITIES; i++) {
            if (i < n) {
                float ox = (float) (src.entityPos[i * 3] - src.pos.x);
                float oy = (float) (src.entityPos[i * 3 + 1] - src.pos.y);
                float oz = (float) (src.entityPos[i * 3 + 2] - src.pos.z);
                ub.putVec4(ox + src.entityBox[i * 6], oy + src.entityBox[i * 6 + 1], oz + src.entityBox[i * 6 + 2], 0f);
                ub.putVec4(ox + src.entityBox[i * 6 + 3], oy + src.entityBox[i * 6 + 4], oz + src.entityBox[i * 6 + 5], 0f);
                ub.putVec4(src.entityVel[i * 3] * dt, src.entityVel[i * 3 + 1] * dt, src.entityVel[i * 3 + 2] * dt, 0f);
            } else {
                ub.putVec4(0f, 0f, 0f, 0f).putVec4(0f, 0f, 0f, 0f).putVec4(0f, 0f, 0f, 0f);
            }
        }
    }

    private RenderPipeline blurPipeline(GpuFormat format) {
        return blurPipelines.computeIfAbsent(format, f -> RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/motionblur_" + f.name().toLowerCase(Locale.ROOT)))
                .withVertexShader("core/screentriangle")
                .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/motionblur"))
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withUniform("Color", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Fixed", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Depth", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Terrain", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Vignette", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("MotionBlur", UniformType.UNIFORM_BUFFER)
                        .build())
                .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .build());
    }

    /** Low latency: how much the pack darkens the screen edges, from two real frames in a row (renderPass has only one). */
    private void measureDarkening(FrameSlot a, FrameSlot b) {
        if (a == null || b == null || a == b || !a.usable() || !b.usable() || a.level != b.level || !Compat.shaderPackActive()
                // Not across a teleport or from inside a block (interpolated mode skips those as well).
                || a.viewBlocked || b.viewBlocked || a.pos.distance(b.pos) > VFrameGen.config().maxCameraJumpBlocks
                || VFrameGen.config().depthMode == FrameGenConfig.DepthMode.ROTATION_ONLY || !EdgeDarkening.due(a, b)) return;
        GpuDevice device = RenderSystem.getDevice();
        CommandEncoder encoder = device.createCommandEncoder();
        EdgeDarkening.sample(encoder, a, b, otherViewProj(b, a), ndcDepthAt(a.proj, 1.0f) > ndcDepthAt(a.proj, 100.0f),
                device.getDeviceInfo().isZZeroToOne());
        encoder.submit();
    }

    private GpuTextureView beforeBlit0(Minecraft mc, GpuTextureView vanillaView) {
        present = Present.VANILLA;
        try {
            FrameSlot finished = captureFinal(mc);
            if (!active()) {
                shown = finished;
                held = null;
                return vanillaView;
            }
            if (!interpolated()) {
                measureDarkening(shown, finished);
                shown = finished;
                held = null;
                endCapture(null);
                return vanillaView;
            }

            if (finished == null || !mayHold(mc, finished)) {
                // Menus, pauses, teleports: show the newest frame straight away, drop the held one.
                endCapture(null);
                shown = finished;
                held = null;
                return vanillaView;
            }
            // Always move forward: the held frame is next on screen whether or not frames can be
            // generated between it and the new one (canInterpolate checks that next loop). Going
            // back to the older frame here, after a generated frame past it, made the view jump back.
            if (held != null && held.usable()) {
                endCapture(held);
                FrameSlot b = held;
                shown = b;
                held = finished;
                present = Present.HELD;
                // Next: the frames between b and the new one, after b is on screen.
                genPlanned = true;
                genStartNs = 0;
                nextFrame = 1;
                frames = framesPerReal(finished.extractNs - b.extractNs);
                if (frames < 2) genPlanned = false; // the real frames already reach the target
                return b.finalView;
            }
            endCapture(null);
            if (shown == null || !shown.usable()) {
                shown = finished;
                held = null;
                return vanillaView;
            }
            // Start holding: show A once more (something must be presented, or vanilla skips the
            // next loop because the swapchain image is still acquired); the new frame shows next loop.
            held = finished;
            return shown.finalView;
        } catch (RuntimeException e) {
            fail(e);
            present = Present.VANILLA;
            return vanillaView;
        }
    }

    // Adaptive mode: frames shown per real frame, the smoothed time between real frames, and the
    // fraction of a frame carried over to the next pair.
    private int adaptiveFrames = 2;
    private double adaptiveIntervalNs;
    private double adaptiveCarry;

    /**
     * Frames shown per real frame (1 = none generated) for a real frame that took intervalNs: the
     * multiplier, or in adaptive mode what reaches the target frame rate. That is rarely a whole
     * number (3.3x, say), so each pair of real frames gets the whole part and the remainder is
     * carried over: 3, 3, 4, 3, ... averages exactly 3.3, and the frame rate shown is the target
     * instead of the next whole multiple above it.
     */
    // Adaptive mode's ceiling while generated frames are being dropped (drawn, then no swapchain
    // image when due): each one cost GPU time a real frame could have used and was never shown, so
    // asking for fewer gives real frames that time back at no loss on screen. Fractional, like the
    // multiplier itself (3.4x alternates 3 and 4): lowered a tenth while drops happen, raised a
    // tenth after half a second without any, so it settles just under where drops start.
    private double dropCeiling = FrameGenConfig.ADAPTIVE_MAX_MULTIPLIER;
    private long dropCeilingLoweredNs, dropCeilingRaisedNs;
    private static final double DROP_CEILING_STEP = 0.1;
    // At most one step down per quarter second (drops come in bursts; per pair it sank far too
    // fast), one step up per half second without drops.
    private static final long DROP_CEILING_LOWER_NS = 250_000_000L;
    private static final long DROP_CEILING_RAISE_NS = 500_000_000L;

    // Share of the time between real frames that generated frames may take on the GPU. The GPU
    // that draws them also draws the real frames, so where one costs as much as a few ms (a laptop
    // iGPU at 1080p), asking for more and more of them to reach the target only slowed the real
    // frames, which asked for even more: 60 real fps fell to 15. With this share the time between
    // real frames settles at most 1 / (1 - share) of what it was (real fps keeps 75% or more).
    // No floor: where even one generated frame per real frame is too much, only some pairs get
    // one (1.4x), down to none.
    private static final double GPU_BUDGET_SHARE = 0.25;

    /** The most frames per real frame whose generated frames fit in that GPU budget. */
    private double gpuBudgetCeiling() {
        // What one generated frame costs: its pass on the GPU, plus any wait to hand it over.
        // Without the GPU timer (timestamp queries unsupported) the cost is unknown: the hand-over
        // wait alone would undercount it, so no budget rather than a wrong one.
        if (gpuPassAvgNs <= 0 || adaptiveIntervalNs <= 0) return FrameGenConfig.ADAPTIVE_MAX_MULTIPLIER;
        double cost = gpuPassAvgNs + Math.max(0, genWallAvgNs) + Math.max(0, genHoldAvgNs);
        return Math.clamp(1.0 + GPU_BUDGET_SHARE * adaptiveIntervalNs / cost, 1.0, FrameGenConfig.ADAPTIVE_MAX_MULTIPLIER);
    }

    private double adaptiveCeiling() {
        long now = System.nanoTime();
        if (PresentThread.takeDropped() > 0) {
            if (now - dropCeilingLoweredNs > DROP_CEILING_LOWER_NS) {
                // From the ceiling itself: from the whole multiplier just used, one drop during a
                // 4 of a 4.6 average went straight to 3.9.
                dropCeiling = Math.max(2.0, dropCeiling - DROP_CEILING_STEP);
                dropCeilingLoweredNs = now;
            }
            dropCeilingRaisedNs = now;
        } else if (dropCeiling < FrameGenConfig.ADAPTIVE_MAX_MULTIPLIER && now - dropCeilingRaisedNs > DROP_CEILING_RAISE_NS) {
            dropCeiling = Math.min(FrameGenConfig.ADAPTIVE_MAX_MULTIPLIER, dropCeiling + DROP_CEILING_STEP);
            dropCeilingRaisedNs = now;
        }
        return dropCeiling;
    }

    private int framesPerReal(long intervalNs) {
        FrameGenConfig cfg = VFrameGen.config();
        if (!cfg.adaptive) return Math.clamp(cfg.multiplier, 2, FrameGenConfig.MAX_MULTIPLIER);
        net.minecraft.client.multiplayer.ClientLevel level = Minecraft.getInstance().level;
        if (level != adaptiveLevel.get() || cfg.mode != adaptiveMode) {
            adaptiveLevel = new java.lang.ref.WeakReference<>(level);
            adaptiveMode = cfg.mode;
            resetAdaptiveBudget();
        }
        // Nothing measures the cost while (almost) no frames are generated, so a high estimate
        // would hold them off for good: with no sample for a second, let it fade so they are tried.
        if (costSampleNs != 0 && System.nanoTime() - costSampleNs > 1_000_000_000L) {
            gpuPassAvgNs *= 0.98;
            genWallAvgNs *= 0.98;
            genHoldAvgNs *= 0.98;
        }
        double most = adaptiveCeiling();
        if (intervalNs > 0 && intervalNs < 250_000_000L) {
            adaptiveIntervalNs = adaptiveIntervalNs <= 0 ? intervalNs
                    : adaptiveIntervalNs + (intervalNs - adaptiveIntervalNs) * 0.1;
        }
        if (adaptiveIntervalNs <= 0) return adaptiveFrames;
        most = Math.min(most, gpuBudgetCeiling());
        double ideal = Math.clamp(cfg.targetFps * adaptiveIntervalNs / 1e9, 1.0, most);
        adaptiveCarry += ideal;
        adaptiveFrames = (int) Math.clamp(Math.floor(adaptiveCarry + 1.0e-6), 1, (int) Math.ceil(most));
        adaptiveCarry = Math.clamp(adaptiveCarry - adaptiveFrames, 0.0, 1.0);
        return adaptiveFrames;
    }

    /** Frames per real frame adaptive mode is averaging now (for the F3 screen and the stats). */
    public double adaptiveMultiplier() {
        FrameGenConfig cfg = VFrameGen.config();
        if (!cfg.adaptive || adaptiveIntervalNs <= 0) return 0;
        return Math.clamp(cfg.targetFps * adaptiveIntervalNs / 1e9, 1.0, Math.min(dropCeiling, gpuBudgetCeiling()));
    }

    /** True while a generated frame is being submitted (see VulkanTransientMemoryMixin). */
    public boolean submittingGenerated() {
        return submittingGenerated;
    }


    // =============================================================================================
    // Interpolated mode
    // =============================================================================================


    private boolean canInterpolate(Minecraft mc, boolean needAcquired) {
        FrameGenConfig cfg = VFrameGen.config();
        if (shown == null || held == null) { skip(shown == null ? "no-history" : "starting"); return false; }
        if (!shown.usable() || !held.usable()) { skip("no-history"); return false; }
        if (mc.level == null || shown.level != mc.level || held.level != mc.level) { skip("level"); return false; }
        if (mc.isPaused()) { skip("paused"); return false; }
        if (ShaderPrep.busy()) { skip("shaders"); return false; }
        if (cfg.disableWhileScreenOpen && mc.gui.screen() != null) { skip("screen"); return false; }
        if (needAcquired && !mc.windowSurface().isAcquired()) { skip("not-acquired"); return false; }
        if (!windowMatches(mc.gameRenderer)) { skip("size"); return false; }
        if (!continuous(shown, held)) { skip("jump"); return false; }
        if (shown.viewBlocked || held.viewBlocked) { skip("in-block"); return false; }
        return true;
    }

    /** May the frame that just finished be held back (instead of shown at once)? */
    private boolean mayHold(Minecraft mc, FrameSlot finished) {
        FrameGenConfig cfg = VFrameGen.config();
        // (ShaderPrep.busy: every time, it starts what was asked for.)
        String why = ShaderPrep.busy() ? "shaders" : !finished.usable() ? "no-history" : mc.isPaused() ? "paused"
                : cfg.disableWhileScreenOpen && mc.gui.screen() != null ? "screen" : mc.level == null || finished.level != mc.level ? "level" : null;
        if (why != null) skip(why);
        return why == null;
    }

    /** Close enough in time and camera to generate frames between. */
    private boolean continuous(FrameSlot a, FrameSlot b) {
        FrameGenConfig cfg = VFrameGen.config();
        long dt = b.extractNs - a.extractNs;
        if (dt <= 0 || dt > cfg.maxRealFrameAgeMs * 1_000_000L) return false;
        if (a.pos.distance(b.pos) > cfg.maxCameraJumpBlocks) return false;
        a.rotation(q0);
        b.rotation(q1);
        double turnDeg = Math.toDegrees(2.0 * Math.acos(Math.min(1.0, Math.abs(q0.dot(q1)))));
        return cfg.maxCameraTurnDegrees <= 0 || turnDeg <= cfg.maxCameraTurnDegrees;
    }


    private boolean interpolateAndPresent(Minecraft mc, GpuSurface surface, double f, String where) {
        if (capture) {
            captureLog.append(String.format(Locale.ROOT, "gen %d: f=%.3f at %s, %.2f ms after A was on screen%n",
                    nextFrame, f, where, (System.nanoTime() - genStartNs) / 1e6));
        }
        CommandEncoder encoder = renderInterpolated(f);
        boolean ok = presentGenerated(mc, surface, encoder, where);
        if (capture) DebugCapture.save(outTex, nextFrame + "-generated");
        return ok;
    }

    /**
     * Test frame for the capture: A warped all the way to B's camera, from A alone. With a correct
     * depth buffer and projection it matches B except where B sees what A could not.
     */
    private void saveValidation() {
        FrameSlot a = shown, b = held;
        if (a == null || b == null) return;
        Matrix4f aProj = new Matrix4f(a.proj), bProj = new Matrix4f(b.proj);
        dstViewRot.set(b.viewRot);
        dstCamYaw = b.camYaw;
        for (int v = 0; v < 2; v++) {
            a.proj.set(v == 0 ? a.projBob : a.projPlain);
            b.proj.set(v == 0 ? b.projBob : b.projPlain);
            dstProj.set(b.proj);
            renderPass(new Vector3d(b.pos), a, null, 0f);
            DebugCapture.save(outTex, v == 0 ? "7-A-warped-to-B-bob" : "7-A-warped-to-B-plain");
        }
        a.proj.set(aProj);
        b.proj.set(bProj);
        DebugCapture.save(b.world, "7-B-world");
        captureLog.append(String.format(Locale.ROOT, "A bob proj %s%nB bob proj %s%nA plain proj %s%n", a.projBob, b.projBob, a.projPlain));
        captureLog.append(String.format(Locale.ROOT, "A pos %.3f %.3f %.3f  B pos %.3f %.3f %.3f%nA proj %s%nB proj %s%n",
                a.pos.x, a.pos.y, a.pos.z, b.pos.x, b.pos.y, b.pos.z, a.proj, b.proj));
    }

    private CommandEncoder renderInterpolated(double f) {
        FrameSlot a = shown, b = held;
        Vector3d dstPos = new Vector3d(a.pos).lerp(b.pos, f);
        lastGenF = f;
        lastGenPos.set(dstPos);
        a.rotation(q0).slerp(b.rotation(q1), (float) f, q2);
        viewBetween(a.viewRot, b.viewRot, (float) f, q2, dstViewRot);
        dstCamYaw = a.camYaw + (float) f * net.minecraft.util.Mth.wrapDegrees(b.camYaw - a.camYaw);
        lerp(a.proj, b.proj, (float) f, dstProj);
        return renderPass(dstPos, a, b, (float) f);
    }

    /**
     * The camera's view matrix between two frames. It is not a pure rotation: view bobbing (and
     * the hurt shake) add a small offset, up and down as you walk. Taking only the rotation left
     * every generated frame without it, a few pixels above or below the real frames around it.
     */
    private static void viewBetween(Matrix4f a, Matrix4f b, float t, Quaternionf rot, Matrix4f out) {
        org.joml.Vector3f ta = a.getTranslation(new org.joml.Vector3f());
        org.joml.Vector3f tb = b.getTranslation(new org.joml.Vector3f());
        out.rotation(rot).setTranslation(ta.lerp(tb, t));
    }

    /** F8: the optical flow of the captured pair (A to B), the one its generated frames use, if measured. */
    private void saveCapturedFlow() {
        OpticalFlow.Pair pair = flowFor(shown, held);
        if (pair != null) DebugCapture.save(pair.forward, "9-optical-flow");
    }

    private void endCapture(FrameSlot nowShowing) {
        if (!capture) return;
        if (nowShowing != null) DebugCapture.save(nowShowing.finalImage, "9-real-B");
        DebugCapture.writeLog(captureLog.toString());
        DebugCapture.end();
        capture = false;
    }

    // =============================================================================================
    // Low-latency mode
    // =============================================================================================

    private void generateLowLatency(Minecraft mc) {
        FrameGenConfig cfg = VFrameGen.config();
        FrameSlot a = shown;
        if (a == null || !a.usable()) { skip("no-history"); return; }
        if (mc.level == null || mc.player == null || mc.level != a.level) { skip("level"); return; }
        if (mc.isPaused()) { skip("paused"); return; }
        if (ShaderPrep.busy()) { skip("shaders"); return; }
        if (cfg.disableWhileScreenOpen && mc.gui.screen() != null) { skip("screen"); return; }
        GpuSurface surface = mc.windowSurface();
        // The present queue draws into images of its own: only the other ways of presenting need this
        // loop's swapchain image. (Polydium acquires it only right before the blit, so it is never
        // there yet at this point.)
        // Decided once: the same answer must pick the path below, or a queue that went away in
        // between would blit to an image this loop never acquired.
        final boolean queue = presentThreadActive() && PresentQueue.ready();
        if (!queue && !surface.isAcquired()) { skip("not-acquired"); return; }

        GameRenderer gr = mc.gameRenderer;
        GameRenderState state = gr.gameRenderState();
        if (!state.shouldRenderLevel) { skip("no-level"); return; }
        if (!windowMatches(gr)) { skip("size"); return; }
        CameraRenderState cam = state.levelRenderState.cameraRenderState;
        PlayerRenderState player = state.levelRenderState.playerRenderState;
        if (cam == null || !cam.initialized || cam.isPanoramicMode) { skip("camera"); return; }
        if (player.nauseaEffectIntensity > 0 || player.portalEffectIntensity > 0) { skip("nausea"); return; }
        if (a.viewBlocked || viewBlocked(player)) { skip("in-block"); return; }

        long loopNs = frameExtractNs - a.extractNs;
        if (loopNs <= 0 || loopNs > cfg.maxRealFrameAgeMs * 1_000_000L) { skip("slow-frame"); return; }
        Vector3d curPos = new Vector3d(cam.pos.x, cam.pos.y, cam.pos.z);
        float curCamYaw = gr.mainCamera().yRot();
        if (curPos.distance(a.pos) > cfg.maxCameraJumpBlocks) { skip("jump"); return; }
        a.rotation(q0);
        cam.viewRotationMatrix.getNormalizedRotation(q1);
        double turnDeg = Math.toDegrees(2.0 * Math.acos(Math.min(1.0, Math.abs(q0.dot(q1)))));
        if (cfg.maxCameraTurnDegrees > 0 && turnDeg > cfg.maxCameraTurnDegrees) { skip("turn"); return; }

        currentProjection(gr, state, cam, curProj);
        int m = framesPerReal(loopNs);
        if (m < 2) { skip("target"); return; }
        // Generated frames go out before this loop's real frame renders, so every wait here delays
        // the real frame. It used to wait up to half a loop, which made the loop longer, which made
        // the next wait longer: real frames settled at about half their rate. Now:
        // - present thread (Vulkan): no waiting at all. The frames are drawn at once and handed
        //   over as generated frame k of m; the present thread shows each at its time after the
        //   last real frame reached the screen, like interpolated mode's.
        // - otherwise: wait only for as long as the frame limiter would have slept anyway.
        boolean presentThread = presentThreadActive();
        long budget = presentThread ? 0 : (long) Math.min(idleNs, emaLoopNs * 0.5);
        capture = DebugCapture.begin();
        if (capture) {
            captureLog.setLength(0);
            captureLog.append(String.format(Locale.ROOT, "mode=low-latency multiplier=%d loopMs=%.2f%n",
                    m, loopNs / 1e6));
            DebugCapture.save(a.finalImage, "0-real");
        }
        Vector3d dstPos = null;
        for (int k = 1; k < m; k++) {
            double f = k / (double) m;
            if (!presentThread && budget > 0 && cfg.pacing == FrameGenConfig.Pacing.BALANCED && emaLoopNs > 0) {
                long waited = waitUntil(lastRealPresentNs + (long) (emaLoopNs * f), budget);
                budget -= waited;
                paceWaitedNs += waited;
            }
            if (k == 1 && !presentThread && !queue && realFence != null) {
                // Where the GPU is the limit, handing the first generated frame over blocks until the GPU has
                // finished the last real frame. That wait is not the generated frame's cost (the next real
                // frame waits for it just the same), and counted as one it made adaptive mode think a
                // frame under 1 ms cost about 10 ms: 25 generated frames a second where 75% of the real
                // frame rate allows many more. Wait here, uncounted, so the hand-over below times only itself.
                try {
                    realFence.awaitCompletion(Math.min(loopNs, 50_000_000L));
                } catch (RuntimeException ignored) {
                    // (A fence that cannot be waited for only means this wait is counted, as before.)
                }
            }
            dstPos = new Vector3d(a.pos).lerp(curPos, f);
            q0.slerp(q1, (float) f, q2);
            viewBetween(a.viewRot, cam.viewRotationMatrix, (float) f, q2, dstViewRot);
            dstCamYaw = a.camYaw + (float) f * net.minecraft.util.Mth.wrapDegrees(curCamYaw - a.camYaw);
            lerp(a.proj, curProj, (float) f, dstProj);
            if (capture) {
                captureLog.append(String.format(Locale.ROOT, "gen %d: f=%.3f, %.2f ms after the last real frame%n",
                        k, f, (System.nanoTime() - lastRealPresentNs) / 1e6));
            }
            final Vector3d pos = dstPos;
            if (queue) {
                // Keep the present thread about one real frame's worth deep (see generateAfterPresent).
                if (PresentThread.queued() > m + 1) {
                    statsSkips.merge("queue-full", m - k, Integer::sum);
                    break;
                }
                if (!stageGenerated(mc, k, m, () -> renderPass(pos, a, null, 0f), "low latency")) {
                    statsSkips.merge("no-buffer", m - k, Integer::sum);
                    break;
                }
                continue;
            }
            if (presentThread) {
                // The present below gives this loop's image away and takes another for the real
                // frame: never wait for one, or the real frame waits for the generated frames.
                if (!PresentThread.imageFree()) {
                    statsSkips.merge("no-image", m - k, Integer::sum);
                    break;
                }
                PresentThread.setNext(PresentThread.Kind.GENERATED, k, m);
            }
            boolean ok = presentGenerated(mc, surface, renderPass(dstPos, a, null, 0f), "low latency");
            if (capture) DebugCapture.save(outTex, k + "-generated");
            if (!ok) break;
        }
        if (capture && dstPos != null) {
            debugView = true;
            renderPass(dstPos, a, null, 0f);
            debugView = false;
            DebugCapture.save(outTex, "8-debug-view");
        }
    }

    private void currentProjection(GameRenderer gr, GameRenderState state, CameraRenderState cam, Matrix4f out) {
        out.set(cam.projectionMatrix);
        PoseStack pose = new PoseStack();
        GameRendererAccessor acc = (GameRendererAccessor) gr;
        acc.vframegen$bobHurt(cam, pose);
        if (state.optionsRenderState.bobView) {
            acc.vframegen$bobView(cam, pose);
        }
        out.mul(pose.last().pose());
    }

    // =============================================================================================
    // Drawing and presenting
    // =============================================================================================

    /**
     * Pacing: wait until {@code target}, but only for as long as the render thread would have
     * been blocked on the GPU anyway (BALANCED), so real frames do not slow down.
     *
     * @return how long it waited, in ns
     */
    private long waitUntil(long target, long budget) {
        if (VFrameGen.config().pacing != FrameGenConfig.Pacing.BALANCED) return 0;
        long start = System.nanoTime();
        long wait = Math.min(target - start, budget);
        if (wait <= 0) return 0;
        long end = start + wait;
        while (true) {
            long left = end - System.nanoTime();
            if (left <= 0) break;
            if (left > 1_500_000L) {
                LockSupport.parkNanos(left - 1_000_000L);
            } else {
                Thread.onSpinWait();
            }
        }
        return System.nanoTime() - start;
    }

    /** @return false when no swapchain image could be acquired afterwards */
    private boolean presentGenerated(Minecraft mc, GpuSurface surface, CommandEncoder encoder, String where) {
        long t0 = System.nanoTime();
        try {
            return presentGenerated0(mc, surface, encoder, where);
        } finally {
            genCostNs += System.nanoTime() - t0;
        }
    }

    private boolean presentGenerated0(Minecraft mc, GpuSurface surface, CommandEncoder encoder, String where) {
        long t0 = System.nanoTime();
        if (VFrameGen.config().debugFrameLog) {
            DebugCapture.sequenceFrame(outTex, "gen", String.format(Locale.ROOT, "f=%.3f (%s) pos %.4f %.4f %.4f",
                    lastGenF, where, lastGenPos.x, lastGenPos.y, lastGenPos.z));
        }
        GpuTextureView shownView = genSrc != null ? motionBlur(encoder, outView, genSrc, genPos, dstViewRot, dstProj) : outView;
        surface.blitFromTexture(encoder, shownView);
        submittingGenerated = true;
        try {
            encoder.submit();
        } finally {
            submittingGenerated = false;
        }
        long t1 = System.nanoTime();
        surface.present();
        long t2 = System.nanoTime();
        costSubmitNs += t1 - t0;
        costPresentNs += t2 - t1;
        noteGenWall(t2 - t0);
        notePresent();
        screenEvent(System.nanoTime() + (gpuPassCount == 0 ? 1_000_000L : gpuPassNs / gpuPassCount), false);
        statsGenerated++;
        secGenerated++;
        // Count it in vanilla's FPS (F3 and anything that reads Minecraft.getFps()).
        MinecraftAccessor counter = (MinecraftAccessor) mc;
        counter.vframegen$setFrames(counter.vframegen$getFrames() + 1);
        if (noAcquireAfterPresent) return true;
        try {
            long t3 = System.nanoTime();
            surface.acquireNextTexture();
            costAcquireNs += System.nanoTime() - t3;
            return true;
        } catch (SurfaceException e) {
            // Same as vanilla: the surface is reconfigured next loop.
            recreateSurface(mc);
            return false;
        }
    }

    // Which pixels the first of an interpolated frame's two draws left for the second (reproject.fsh, FIRST).
    private GpuTexture leftTex;
    private GpuTextureView leftView;
    /** Its own for the LAYER pass where that reads the other, for how far away the mobs and particles in it are. */
    private GpuTexture layerLeftTex;
    private GpuTextureView layerLeftView;
    /** The world behind the translucent blocks as generated, for the LAYER pass to read: a copy of what it draws over. */
    private GpuTexture belowTex;
    private GpuTextureView belowView;

    private void closeLeft() {
        if (leftView != null) leftView.close();
        if (leftTex != null) leftTex.close();
        leftView = null;
        leftTex = null;
        if (layerLeftView != null) layerLeftView.close();
        if (layerLeftTex != null) layerLeftTex.close();
        layerLeftView = null;
        layerLeftTex = null;
        if (belowView != null) belowView.close();
        if (belowTex != null) belowTex.close();
        belowView = null;
        belowTex = null;
    }

    /** reprojectPass: draw the parts of moving mobs anew, in their in-between pose ("Follow mobs turning"). */
    private static final int MOB_STEP = 4;
    /** Before that, once for every two real frames: mark the pixels of those mobs in them (markSources). */
    private static final int MARK_STEP = 5;
    /** After the world: the mobs' edges, smooth, over what is behind them (MOBEDGE). */
    private static final int EDGE_STEP = 6;
    /** With MARK_STEP: mark the pixels of labels that move with the world ("Move any mod's world labels"). */
    private static final int LABEL_STEP = 7;
    /** The opaque particles, as MOB_STEP, MARK_STEP and EDGE_STEP. */
    private static final int BIT_STEP = 9, BIT_MARK_STEP = 10, BIT_RING_STEP = 11;
    /** The draw that measures how the light changed between the two real frames (LIGHTTILES in reproject.fsh). */
    private static final int LIGHT_STEP = 12;
    /** The soft edge of the held item, over the finished picture (HELDEDGE in reproject.fsh). */
    private static final int HELD_STEP = 13;
    /** What the scenery loses there first, each colour by its own share (HELDTAKE). */
    private static final int HELD_TAKE_STEP = 14;
    private static final BlendFunction TAKE_SHARE = new BlendFunction(BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_COLOR);

    private static boolean heldStep(int step) {
        return step == HELD_STEP || step == HELD_TAKE_STEP;
    }
    private static boolean bitStep(int step) {
        return step == BIT_STEP || step == BIT_MARK_STEP || step == BIT_RING_STEP;
    }
    /** Particles between a and b in bitsBuffer (putParticles). */
    private int bitsDrawn;
    private GpuBuffer bitsBuffer;
    private ByteBuffer bitsData;
    private int[] bitTable = new int[0];
    private boolean[] bitTaken = new boolean[0];

    /** Whether the frame that is prepared now needs its particles (ParticleQuads). */
    boolean wantsParticles() {
        return BITS && MOBS && active() && interpolated() && VFrameGen.config().entityRotation;
    }

    /**
     * Where each opaque particle is between a and b, into bitsBuffer (particles.vsh): it moves in a straight line. One that
     * only one of them has stays where it is. Returns how many.
     */
    private int putParticles(CommandEncoder encoder, FrameSlot a, FrameSlot b, float t) {
        int most = a.bitCount + b.bitCount;
        if (most == 0) return 0;
        if (bitsData == null || bitsData.capacity() < most * 96) {
            if (bitsBuffer != null) bitsBuffer.close();
            bitsBuffer = null;
            bitsData = ByteBuffer.allocateDirect(Math.clamp(most * 2, 512, 2 * ParticleQuads.MAX) * 96).order(java.nio.ByteOrder.nativeOrder());
        }
        if (bitsBuffer == null) {
            bitsBuffer = RenderSystem.getDevice().createBuffer(() -> "VFrameGen particles", GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST, bitsData.capacity());
        }
        int size = Integer.highestOneBit(Math.max(b.bitCount, 8)) * 4;
        if (bitTable.length < size) bitTable = new int[size];
        else java.util.Arrays.fill(bitTable, 0);
        int mask = bitTable.length - 1;
        for (int i = 0; i < b.bitCount; i++) {
            int at = b.bitKey[i] * 0x9E3779B9 >>> 7 & mask;
            while (bitTable[at] != 0) at = at + 1 & mask;
            bitTable[at] = i + 1;
        }
        if (bitTaken.length < b.bitCount) bitTaken = new boolean[b.bitCount * 2];
        else java.util.Arrays.fill(bitTaken, false);
        float cx = (float) (b.pos.x - a.pos.x), cy = (float) (b.pos.y - a.pos.y), cz = (float) (b.pos.z - a.pos.z);
        bitsData.clear();
        java.nio.FloatBuffer out = bitsData.asFloatBuffer();
        int n = 0;
        for (int i = 0; i < a.bitCount; i++) {
            int j = -1;
            for (int at = a.bitKey[i] * 0x9E3779B9 >>> 7 & mask; bitTable[at] != 0; at = at + 1 & mask) {
                if (b.bitKey[bitTable[at] - 1] == a.bitKey[i]) {
                    j = bitTable[at] - 1;
                    break;
                }
            }
            float[] d = a.bitData, e = b.bitData;
            int p = i * 8, q = j * 8;
            out.put(d, p, 8);
            if (j < 0) {
                out.put(0f).put(0f).put(0f).put(0f).put(0f).put(0f).put(0f).put(1f).put(d, p, 8);
            } else {
                bitTaken[j] = true;
                out.put(e, q, 8);
                out.put(d[p] + t * (e[q] + cx - d[p])).put(d[p + 1] + t * (e[q + 1] + cy - d[p + 1]))
                        .put(d[p + 2] + t * (e[q + 2] + cz - d[p + 2])).put(d[p + 3] + t * (e[q + 3] - d[p + 3]));
                pRot.set(d[p + 4], d[p + 5], d[p + 6], d[p + 7]).slerp(pNone.set(e[q + 4], e[q + 5], e[q + 6], e[q + 7]), t);
                out.put(pRot.x).put(pRot.y).put(pRot.z).put(pRot.w);
            }
            n++;
        }
        for (int j = 0; j < b.bitCount; j++) {
            if (bitTaken[j]) continue;
            float[] e = b.bitData;
            int q = j * 8;
            out.put(0f).put(0f).put(0f).put(0f).put(0f).put(0f).put(0f).put(1f).put(e, q, 8);
            out.put(e[q] + cx).put(e[q + 1] + cy).put(e[q + 2] + cz).put(e, q + 3, 5);
            n++;
        }
        encoder.writeToBuffer(bitsBuffer.slice(0, n * 96L), bitsData.limit(n * 96));
        return n;
    }

    /** Off with -Dvframegen.particles=false, to compare. */
    static boolean BITS = !"false".equals(System.getProperty("vframegen.particles"));
    /** Off with -Dvframegen.mobs=false, to compare. */
    static boolean MOBS = !"false".equals(System.getProperty("vframegen.mobs"));
    private boolean mobsDrawn;
    private int mobPartsA, mobPartsB;
    private long captures;
    /** Copies of the two real frames' masks with the mobs' pixels marked, which frames those are, and a depth buffer. */
    private final GpuTexture[] marked = new GpuTexture[2];
    private final GpuTextureView[] markedView = new GpuTextureView[2];
    private long markedA = -1, markedB = -1;
    private boolean markedMobs, markedBits, markedLabels;
    /** Whether the passes read those copies instead of the masks themselves. */
    private boolean marksReady;
    private GpuTexture markDepth;
    private GpuTextureView markDepthView;

    private void closeMarked() {
        for (int k = 0; k < 2; k++) {
            if (markedView[k] != null) markedView[k].close();
            if (marked[k] != null) marked[k].close();
            markedView[k] = null;
            marked[k] = null;
        }
        if (markDepthView != null) markDepthView.close();
        if (markDepth != null) markDepth.close();
        markDepthView = null;
        markDepth = null;
        markedA = markedB = -1;
    }

    /**
     * Marks the pixels on moving mobs and on labels in real frames a and b, for the passes that ask for them
     * (reproject.fsh, MOBMARKS and LABELMARKS). Once for the two, however many frames are generated between them.
     */
    private void markSources(CommandEncoder encoder, FrameSlot a, FrameSlot b, GpuSampler linear, GpuSampler nearest) {
        // (With the camera's direction the same in both, no label moved on screen with it.)
        boolean labels = b != null && VFrameGen.config().autoHudMotion && !(a.viewRot.equals(b.viewRot, 1.0e-7f) && a.proj.equals(b.proj, 1.0e-7f));
        marksReady = mobsDrawn || labels;
        if (!marksReady) return;
        int w = a.mask.getWidth(0), h = a.mask.getHeight(0);
        if (marked[0] == null || marked[0].getWidth(0) != w || marked[0].getHeight(0) != h) {
            closeMarked();
            GpuDevice device = RenderSystem.getDevice();
            for (int k = 0; k < 2; k++) {
                marked[k] = device.createTexture("VFrameGen marked mask " + k, GpuTexture.USAGE_RENDER_ATTACHMENT
                        | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
                markedView[k] = device.createTextureView(marked[k]);
            }
        }
        if (mobsDrawn && markDepth == null) {
            GpuDevice device = RenderSystem.getDevice();
            markDepth = device.createTexture("VFrameGen mob mask depth", GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, w, h, 1, 1);
            markDepthView = device.createTextureView(markDepth);
        }
        if (markedA == a.serial && markedB == b.serial && markedMobs == mobsDrawn && markedBits == bitsDrawn > 0 && markedLabels == labels) return;
        markedA = a.serial;
        markedB = b.serial;
        markedMobs = mobsDrawn;
        markedBits = bitsDrawn > 0;
        markedLabels = labels;
        for (int k = 0; k < 2; k++) {
            encoder.copyTextureToTexture((k == 0 ? a : b).mask, marked[k], 0, 0, 0, 0, 0, w, h);
            if (labels) {
                try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen labels", Passes.color(markedView[k]), markedView[k], Optional.empty())) {
                    if (markPass(pass, LABEL_STEP, a, b, linear, nearest)) pass.draw(3, 1, 3 * k, 0);
                }
            }
            int parts = !mobsDrawn ? 0 : k == 0 ? mobPartsA : mobPartsB;
            if (parts == 0 && (!mobsDrawn || bitsDrawn == 0)) continue;
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen mob mask", Passes.colorDepth(GpuFormat.RGBA8_UNORM),
                    markedView[k], Optional.empty(), markDepthView, OptionalDouble.of(0.0))) {
                if (parts > 0) {
                    if (markPass(pass, MARK_STEP, a, b, linear, nearest)) pass.draw(36 * parts, 1, k == 0 ? 0 : 36 * FrameSlot.MAX_PARTS, 0);
                }
                if (bitsDrawn > 0) {
                    if (markPass(pass, BIT_MARK_STEP, a, b, linear, nearest)) pass.draw(6 * bitsDrawn, 1, k == 0 ? 0 : 6 * 8192, 0);
                }
            }
        }
    }

    /** Some of the shaders for the frame being generated are not ready (ShaderPrep): nothing of it is to be shown or kept. */
    private boolean unprepared;

    // What a generated frame can do without, each with shaders of its own. Which of them come together changes all the time
    // (a mob, a particle or water comes into view), and a mix that was not there before takes seconds to compile, up to a
    // minute. No frames were generated for that long. Now they go on with the best mix that is ready, and for that a frame
    // with none of these (0) is made ready before anything else.
    private static final int MIX_MOBS = 1, MIX_PARTICLES = 2, MIX_MEMORY = 4, MIX_NEAR = 8, MIX_FLAT = 16, MIX_LIGHT = 32,
            MIX_BELOW = 64, MIX_FLOW = 128,
            MIX_ALL = 511; // (one more than all of them together: to try whatever there is)
    /** What the frame being generated may use. */
    private int mix = MIX_ALL;
    /** What the last frame that was not held back would have used, and the mixes that are ready, by what else the shaders depend on. */
    private int mixWanted;
    private final java.util.Map<String, java.util.Set<Integer>> mixesReady = new java.util.HashMap<>();
    /** A mix was not ready after all: none but the plainest until the wait is over. */
    private boolean mixPlainest;
    /** How often this frame was begun again with another mix. */
    private int mixTries;

    private boolean may(int what) {
        return (mix & what) != 0;
    }

    private int mixFor(String kind) {
        if (!ShaderPrep.ON) return MIX_ALL;
        java.util.Set<Integer> ready = mixesReady.get(kind);
        if (ready == null || !ready.contains(0) || mixTries > 1) return 0;
        if (!ShaderPrep.waiting()) {
            mixPlainest = false;
            return MIX_ALL;
        }
        int best = 0;
        if (!mixPlainest) {
            for (int one : ready) if ((one & ~mixWanted) == 0 && Integer.bitCount(one) > Integer.bitCount(best)) best = one;
        }
        return best;
    }

    /**
     * Whether the least that a frame of that kind needs is ready; what is not gets worked on, now or once nothing else is.
     * variant: 0 or 1, as in reprojectPass.
     */
    private boolean plainestReady(GpuFormat format, boolean layers, int variant, boolean now) {
        if (!ShaderPrep.ON) return true;
        // (OpenGL drivers stop the whole game while they link, and longer for several at once: one by one there.)
        now &= !"OpenGL".equalsIgnoreCase(backendName());
        boolean two = interpolated(), mobs = mobsDrawn, below = belowReady, ready = true;
        int bits = bitsDrawn;
        mobsDrawn = belowReady = false;
        bitsDrawn = 0;
        FrameSlot s = held != null ? held : shown;
        boolean map = s != null && mapLayersFit(variant, s, two ? s : null, false);
        for (int step : layers ? new int[]{1, 2, LAYER_STEP, FILL_STEP} : new int[]{1, 2}) {
            ready &= ShaderPrep.have(pipeline(format, two, variant, step, false, map, step <= 2, false, layers, false, false, false), Passes.colorDepth(format).subpass(0), now);
        }
        // (Part of every frame with a shader pack: without it the item's edge blinked until this was ready.)
        if (Compat.shaderPackActive() && !flatFailed && heldEdgeFits(two, 0)) {
            ready &= ShaderPrep.have(pipeline(format, two, variant, HELD_STEP, false, false, true, false, layers, false, false, false), Passes.color(format).subpass(0), now);
            ready &= ShaderPrep.have(pipeline(format, two, variant, HELD_TAKE_STEP, false, false, true, false, layers, false, false, false), Passes.color(format).subpass(0), now);
        }
        // (Not counted: only better next to the held item.)
        if (Compat.shaderPackActive()) plainMemory(format, two, variant, map, layers, now);
        // (The full-resolution pass on top of its upscale.)
        if (variant == 1) ready &= ShaderPrep.have(pipeline(format, two, 2, 0, false, s != null && mapLayersFit(2, s, two ? s : null, false), false, false, false, false, false, false), Passes.color(format).subpass(0), now);
        // (Not counted: it is the same one for every kind.)
        if (two && VFrameGen.config().autoHudMotion) ShaderPrep.have(pipeline(GpuFormat.RGBA8_UNORM, true, 0, LABEL_STEP, false, false, false, false, false, false, false, false), Passes.color(GpuFormat.RGBA8_UNORM).subpass(0), now);
        mobsDrawn = mobs;
        belowReady = below;
        bitsDrawn = bits;
        return ready;
    }

    /**
     * Whether the plainest frames can use the remembered scenery as well: one more shader, of the only step that reads it. Without it, torn
     * pieces of other scenery were next to the held item for as long as the rest took to compile, after every update.
     */
    private boolean plainMemory(GpuFormat format, boolean two, int variant, boolean mapLayers, boolean layers, boolean now) {
        return !memoryFailed && memoryFits(two, variant, false, mapLayers)
                && ShaderPrep.have(pipeline(format, two, variant, 2, false, mapLayers, true, true, layers, false, false, false), Passes.colorDepth(format).subpass(0), now);
    }

    /**
     * Whether to keep this frame's translucent blocks apart. Water or glass coming into view, or going, asks for other shaders:
     * until those are ready it stays as it was, if that is ready.
     */
    private boolean apart(boolean wanted) {
        boolean ready = kindReady(wanted, true);
        boolean apart = ready || !kindReady(!wanted, false) ? wanted : !wanted;
        // (What was waited for may belong to what this frame is not any more.)
        if (ready || apart != wanted) ShaderPrep.goOn();
        return apart;
    }

    /** At the render scale, or else at full resolution (see renderPass). */
    private boolean kindReady(boolean layers, boolean now) {
        boolean ready = false;
        if (generateAtRenderScale(interpolated())) ready = plainestReady(colorFormat, layers, 1, now);
        return ready | plainestReady(colorFormat, layers, 0, now);
    }

    /** In the menus, before there is a world: what the first generated frames need. Every tick, render thread. */
    void prepareShaders(Minecraft mc) {
        if (!active() || !ShaderPrep.ON || mc.level != null || mc.gui.overlay() != null) return;
        // (Not on OpenGL: see plainestReady. Loading the world froze for half as long again.)
        if ("OpenGL".equalsIgnoreCase(backendName())) return;
        GpuTexture color = mc.gameRenderer.mainRenderTarget().getColorTexture();
        if (color == null) return;
        boolean scaled = VFrameGen.config().dynamicRenderScale || generateAtRenderScale(interpolated());
        for (int variant = 0; variant < (scaled ? 2 : 1); variant++) {
            for (boolean layers : new boolean[]{true, false}) plainestReady(color.getFormat(), layers, variant, true);
        }
        ShaderPrep.busy(); // (starts them)
    }

    private int mixUsed() {
        return (mobsDrawn ? MIX_MOBS : 0) | (bitsDrawn > 0 ? MIX_PARTICLES : 0) | (memoryReady ? MIX_MEMORY : 0) | (nearReady ? MIX_NEAR : 0)
                | (flatReady[0] ? MIX_FLAT : 0) | (lightReady ? MIX_LIGHT : 0) | (belowReady ? MIX_BELOW : 0) | (flow != null ? MIX_FLOW : 0);
    }

    /** Whether that pipeline is ready, and set. False: there is nothing to draw with yet. */
    private boolean use(RenderPass pass, RenderPipeline pipeline) {
        // (A mix that stands in for another is only used if all of it is ready.)
        CompiledRenderPipeline ready = mix == 0 || mix == MIX_ALL ? ShaderPrep.get(pipeline, pass.activeSubpass()) : ShaderPrep.peek(pipeline, pass.activeSubpass());
        if (ready == null) {
            unprepared = true;
            return false;
        }
        pass.setPipeline(ready);
        return true;
    }

    private boolean markPass(RenderPass pass, int step, FrameSlot a, FrameSlot b, GpuSampler linear, GpuSampler nearest) {
        boolean layers = step == BIT_MARK_STEP && layersOf(a, b);
        if (!use(pass, pipeline(GpuFormat.RGBA8_UNORM, true, 0, step, false, false, false, false, layers, false, false, false))) return false;
        bindSource(pass, "A", a, a.maskView, false, linear, nearest);
        bindSource(pass, "B", b, b.maskView, false, linear, nearest);
        if (layers) {
            // (Which of them are under water: in the place of a texture that this step does not read.)
            pass.setUniform("NoHandA", a.layerDepthView, nearest);
            pass.setUniform("NoHandB", b.layerDepthView, nearest);
        }
        pass.setUniform("FrameGen", ubo);
        for (int m = 0; m < 4; m++) pass.setUniform(PARTS_UNIFORMS[m], partsUbo[m]);
        if (bitStep(step)) pass.setUniform("Bits", bitsBuffer);
        return true;
    }

    /** The search for a generated frame, into target: variant 0 or 1 (reprojectPass), in two draws. */
    private void searchPasses(CommandEncoder encoder, GpuTextureView target, int variant, FrameSlot a, FrameSlot b,
                              GpuSampler linear, GpuSampler nearest) {
        int w = target.getWidth(0), h = target.getHeight(0);
        if (leftTex == null || leftTex.getWidth(0) != w || leftTex.getHeight(0) != h) {
            closeLeft();
            GpuDevice device = RenderSystem.getDevice();
            leftTex = device.createTexture("VFrameGen pixels left", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.D32_FLOAT, w, h, 1, 1);
            leftView = device.createTextureView(leftTex);
        }
        if (mobsDrawn && layerLeftTex == null && layersOf(a, b)) {
            GpuDevice device = RenderSystem.getDevice();
            layerLeftTex = device.createTexture("VFrameGen translucent pixels left", GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, w, h, 1, 1);
            layerLeftView = device.createTextureView(layerLeftTex);
        }
        // Moving mobs first: the world, built without them, is then only worked out where none is in front of it.
        markSources(encoder, a, b, linear, nearest);
        nearReady = may(MIX_NEAR) && markNear(encoder, a, b, nearest);
        flatReady[0] = may(MIX_FLAT) && moveFlat(encoder, 0, w, h, a, b, nearest);
        lightReady = may(MIX_LIGHT) && flatReady[0] && b != null && measureLight(encoder, a, b, linear, nearest);
        flatReady[1] = may(MIX_FLAT) && layersOf(a, b) && !debugView && moveFlat(encoder, 1, w, h, a, b, nearest);
        if (mobsDrawn) reprojectPass(encoder, target, variant, MOB_STEP, a, b, linear, nearest);
        reprojectPass(encoder, target, variant, 1, a, b, linear, nearest);
        reprojectPass(encoder, target, variant, 2, a, b, linear, nearest);
        // Translucent blocks, over the world behind them.
        belowReady = may(MIX_BELOW) && layersOf(a, b) && !debugView && belowFits(b != null, mapLayersFit(variant, a, b, false));
        if (belowReady) {
            if (belowTex == null) {
                GpuDevice device = RenderSystem.getDevice();
                belowTex = device.createTexture("VFrameGen world behind translucent", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, colorFormat, w, h, 1, 1);
                belowView = device.createTextureView(belowTex);
            }
            encoder.copyTextureToTexture(target.texture(), belowTex, 0, 0, 0, 0, 0, w, h);
        }
        if (layersOf(a, b) && !debugView) reprojectPass(encoder, target, variant, LAYER_STEP, a, b, linear, nearest);
        // (After those: what is right next to a mob, taken from the finished picture, has the ice behind the mob in it.)
        if (mobsDrawn) reprojectPass(encoder, target, variant, EDGE_STEP, a, b, linear, nearest);
        if (!debugView && Compat.shaderPackActive()) heldEdge(encoder, target, variant, a, b, linear, nearest);
    }

    /** One reprojection draw into target. step: 0 every pixel in one draw, 1 and 2 the first and second of two. variant: 0 full resolution, 1 at the render scale (LOWRES), 2 the full-resolution GUI pass on top of its upscale (COMPOSITE). */
    private void reprojectPass(CommandEncoder encoder, GpuTextureView target, int variant, int step, FrameSlot a, FrameSlot b,
                               GpuSampler linear, GpuSampler nearest) {
        java.util.function.Supplier<String> name = () -> variant == 1 ? "VFrameGen (render scale)" : variant == 2 ? "VFrameGen (full-resolution GUI)" : "VFrameGen";
        boolean layer = step == LAYER_STEP, drawn = layer && b != null && mobsDrawn, edge = step == EDGE_STEP, mob = step == MOB_STEP || edge;
        try (RenderPass pass = step == 0 ? encoder.createRenderPass(name, Passes.color(target), target, Optional.empty())
                : encoder.createRenderPass(name, Passes.colorDepth(colorFormat), target, Optional.empty(), drawn ? layerLeftView : leftView, layer || (mob && !edge) ? OptionalDouble.of(0.0) : OptionalDouble.empty())) {
            if (layer) markLayer(pass, a, b, nearest);
            // The flow textures only where they are used: the full-resolution pass after a render-scale frame
            // never reads them, and without a flow they would only be placeholders (2 of the 12 slots
            // the game's own OpenGL renderer has).
            boolean flowTex = b != null && variant != 2 && flow != null && !layer && !mob;
            boolean mapLayers = mapLayersFit(variant, a, b, flowTex);
            boolean memory = step != 1 && !mob && memoryReady && (!layer || pictureValid) && memoryFits(b != null, variant, flowTex, mapLayers);
            boolean smooth = variant != 2 && !layer && !mob;
            boolean near = smooth && nearReady && nearFits(b != null, flowTex, mapLayers);
            boolean flat = (step == 1 || layer) && variant != 2 && flatReady[layer ? 1 : 0] && flatFits(b != null, flowTex, mapLayers, memory, near, drawn, layer && belowReady);
            // (In both of the two draws of the world or in none: they would not match.)
            boolean light = (step == 1 || step == 2) && variant != 2 && lightReady && flatFits(true, flowTex, mapLayers, memoryReady, near, true, false);
            boolean layers = variant != 2 && layersOf(a, b);
            RenderPipeline bits = mob && bitsDrawn > 0 ? pipeline(colorFormat, true, variant, edge ? BIT_RING_STEP : BIT_STEP, false, mapLayers, false, false, layers, false, false, false) : null;
            RenderPipeline fill = layer ? pipeline(colorFormat, b != null, variant, FILL_STEP, flowTex, mapLayers, smooth, memory, layers, near, flat, false) : null;
            if (!use(pass, pipeline(colorFormat, b != null, variant, step, flowTex, mapLayers, smooth, memory, layers, near, flat, light))) {
                // (Asked for now as well: then they all get ready at the same time.)
                if (mix != 0 && mix != MIX_ALL) return;
                if (bits != null) ShaderPrep.get(bits, pass.activeSubpass());
                if (fill != null) ShaderPrep.get(fill, pass.activeSubpass());
                return;
            }
            // The render scale can change by itself: what that needs is ready before it does.
            if (variant != 2 && !unprepared && mix == 0 && VFrameGen.config().dynamicRenderScale) {
                // (The plainest at once, before the big ones: it takes the scale down in the first seconds most of all.)
                ShaderPrep.ahead(pipeline(colorFormat, b != null, 1 - variant, step, false, mapLayers, smooth, false, layers, false, false, false), pass.activeSubpass());
                if (fill != null) ShaderPrep.ahead(pipeline(colorFormat, b != null, 1 - variant, FILL_STEP, false, mapLayers, smooth, false, layers, false, false, false), pass.activeSubpass());
                if (variant == 0 && step == 1) ShaderPrep.ahead(pipeline(colorFormat, b != null, 2, 0, false, mapLayersFit(2, a, b, false), false, false, false, false, false, false), pass.activeSubpass());
            } else if (variant != 2 && !unprepared && VFrameGen.config().dynamicRenderScale) {
                ShaderPrep.inCase(pipeline(colorFormat, b != null, 1 - variant, step, flowTex, mapLayers, smooth, memory, layers, near, flat, light), pass.activeSubpass());
                if (bits != null) ShaderPrep.inCase(pipeline(colorFormat, true, 1 - variant, edge ? BIT_RING_STEP : BIT_STEP, false, mapLayers, false, false, layers, false, false, false), pass.activeSubpass());
                if (fill != null) ShaderPrep.inCase(pipeline(colorFormat, b != null, 1 - variant, FILL_STEP, flowTex, mapLayers, smooth, memory, layers, near, flat, false), pass.activeSubpass());
            }
            if (light) pass.setUniform("Light", lightView[1], linear);
            if (flat) pass.setUniform("Map", flatMapView[layer ? 1 : 0], nearest);
            if (memory) pass.setUniform("Memory", layer ? pictureView[memoryAt] : memoryView[memoryAt], linear);
            if (near) pass.setUniform("Near", nearView, nearest);
            if (drawn) pass.setUniform("Drawn", leftView, nearest);
            if (layer && belowReady) pass.setUniform("Below", belowView, nearest);
            boolean marks = marksReady && b != null;
            bindSource(pass, "A", a, marks ? markedView[0] : a.maskView, layer, linear, nearest);
            if (mapLayers) {
                pass.setUniform("PicA", a.mapLayerView, nearest);
                if (b != null) pass.setUniform("PicB", b.mapLayerView, nearest);
            }
            if (b != null) {
                bindSource(pass, "B", b, marks ? markedView[1] : b.maskView, layer, linear, nearest);
                if (flowTex) {
                    pass.setUniform("FlowA", flow.backwardView, linear);
                    pass.setUniform("FlowB", flow.forwardView, linear);
                }
            }
            if (variant == 2) pass.setUniform("Upscaled", upView, nearest);
            pass.setUniform("FrameGen", ubo);
            for (int k = 0; k < 4; k++) pass.setUniform(PARTS_UNIFORMS[k], partsUbo[k]);
            if (mob) {
                // The boxes of the parts in a, then those in b (mobparts.vsh).
                if (mobPartsA > 0) pass.draw(36 * mobPartsA, 1, 0, 0);
                if (mobPartsB > 0) pass.draw(36 * mobPartsB, 1, 36 * FrameSlot.MAX_PARTS, 0);
                if (bits != null && use(pass, bits)) {
                    pass.setUniform("Bits", bitsBuffer);
                    if (variant != 2 && layersOf(a, b)) {
                        // (As in markPass.)
                        pass.setUniform("TerrainA", a.layerDepthView, nearest);
                        pass.setUniform("TerrainB", b.layerDepthView, nearest);
                    }
                    pass.draw(6 * bitsDrawn, 1, 0, 0);
                }
            } else {
                pass.draw(3, 1, 0, 0);
            }
            if (layer) {
                // What is hidden in every real frame (with flat pieces: all that is not on one): only the pixels the first
                // draw left. The same textures.
                if (use(pass, fill)) pass.draw(3, 1, 0, 0);
            }
        }
    }

    // The world behind the held item, remembered from earlier real frames (scenememory.fsh), in the camera of
    // the real frame it was last brought up to. Two textures: one is read while the other is drawn.
    private static final int MEMORY_UBO_SIZE = 4 * 64 + 2 * 16;
    private final GpuTexture[] memoryTex = new GpuTexture[2];
    private final GpuTextureView[] memoryView = new GpuTextureView[2];
    // The same with the translucent blocks in it, for what the held item hides of them (LAYER in reproject.fsh).
    private final GpuTexture[] pictureTex = new GpuTexture[2];
    private final GpuTextureView[] pictureView = new GpuTextureView[2];
    /** Whether pictureTex was drawn along with memoryTex the last time. */
    private boolean pictureValid;
    private RenderPipeline picturePipeline;
    private int memoryAt;
    private boolean memoryValid, memoryReady, memoryFailed;
    private long memoryNs, memoryDrawnNs;
    /** With the camera still, the memory is redrawn this often (the world can change). */
    private static final long MEMORY_REFRESH_NS = 200_000_000L;
    /** What was remembered outlives a hitch this long: dropped, the held item left a ragged patch right after it. */
    private static final long MEMORY_GAP_NS = 10_000_000_000L;
    private java.lang.ref.WeakReference<ClientLevel> memoryLevel = new java.lang.ref.WeakReference<>(null);
    private net.minecraft.world.level.material.FogType memoryInside;
    private final Vector3d memoryPos = new Vector3d();
    private final Matrix4f memoryViewProjRot = new Matrix4f();
    private RenderPipeline memoryPipeline, memoryLightPipeline;
    /** How the light on the remembered scenery changed since the last real frame: small, so that it is smooth. */
    private GpuTexture memoryLightTex;
    private GpuTextureView memoryLightView;
    private GpuBuffer memoryUbo;

    // Where things close to the camera went (neartiles.vsh), for the search in reproject.fsh.
    private GpuTexture nearTex, nearDepth;
    private GpuTextureView nearView, nearDepthView;
    private RenderPipeline nearPipeline;
    private boolean nearReady, nearFailed, nearEmpty;
    /** Whether the camera moved or turned between the last two real frames. */
    private boolean cameraMoved;

    /** One more texture, next to the memory's. */
    private static boolean nearFits(boolean twoSources, boolean flowTex, boolean mapLayers) {
        int slots = (twoSources ? TextureSlots.GENERATED_FRAME : TextureSlots.GENERATED_FRAME / 2) + (flowTex ? 2 : 0)
                + (mapLayers ? twoSources ? 2 : 1 : 0) + 2;
        int count = TextureSlots.room();
        return count == Integer.MAX_VALUE || slots <= Math.min(count, 16);
    }

    /** Pixels of a real frame a tile is wide, as in neartiles.vsh. */
    private static int nearTile(int height) {
        return Math.max(8, (height + 134) / 135);
    }

    /**
     * Draws where the things close to the camera in real frames a and b (null: only a) are in the generated frame. The
     * camera only turning, or still, there is nothing to draw: the search finds everything by itself. False: not to be used.
     */
    private boolean markNear(CommandEncoder encoder, FrameSlot a, FrameSlot b, GpuSampler nearest) {
        if (nearFailed) return false;
        int w = a.terrainDepth.getWidth(0), h = a.terrainDepth.getHeight(0), tile = nearTile(h);
        int across = (w + tile - 1) / tile, up = (h + tile - 1) / tile;
        boolean still = a.pos.distanceSquared(genPos) < 1.0e-6 && (b == null || b.pos.distanceSquared(genPos) < 1.0e-6);
        try {
            if (nearTex == null || nearTex.getWidth(0) != 2 * across || nearTex.getHeight(0) != up) {
                closeNear();
                GpuDevice device = RenderSystem.getDevice();
                nearTex = device.createTexture("VFrameGen near things", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                        GpuFormat.RGBA16_FLOAT, 2 * across, up, 1, 1);
                nearView = device.createTextureView(nearTex);
                nearDepth = device.createTexture("VFrameGen near things depth", GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, 2 * across, up, 1, 1);
                nearDepthView = device.createTextureView(nearDepth);
            }
            if (still && nearEmpty) return true;
            if (nearPipeline == null) {
                nearPipeline = RenderPipeline.builder()
                        .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/neartiles"))
                        .withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/neartiles"))
                        .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/neartiles"))
                        .withBindGroupLayout(BindGroupLayout.builder().withUniform("TerrainA", UniformType.COMBINED_IMAGE_SAMPLER)
                                .withUniform("TerrainB", UniformType.COMBINED_IMAGE_SAMPLER).withUniform("FrameGen", UniformType.UNIFORM_BUFFER).build())
                        .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, true))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .withCull(false)
                        .build();
            }
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen near things", Passes.colorDepth(GpuFormat.RGBA16_FLOAT), nearView,
                    Optional.of(new org.joml.Vector4f(0f)), nearDepthView, OptionalDouble.of(0.0))) {
                if (!still) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(nearPipeline, pass.activeSubpass()));
                    // (Without the depth from before the mobs, the whole picture's.)
                    FrameSlot second = b != null ? b : a;
                    pass.setUniform("TerrainA", a.hasTerrainDepth ? a.terrainDepthView : a.depthView, nearest);
                    pass.setUniform("TerrainB", second.hasTerrainDepth ? second.terrainDepthView : second.depthView, nearest);
                    pass.setUniform("FrameGen", ubo);
                    pass.draw(6 * across * up * (b != null ? 2 : 1), 1, 0, 0);
                }
            }
            nearEmpty = still;
            return true;
        } catch (RuntimeException | LinkageError e) {
            nearFailed = true;
            VFrameGen.LOGGER.warn("Could not find out where things close to the camera went; thin ones can break up in fast motion", e);
            return false;
        }
    }

    // Where the flat pieces of the real frames are in the generated frame (flatmap.vsh): of the world, and of it with the
    // translucent blocks. Pixels on them need no search (SIMPLE in reproject.fsh).
    private final GpuTexture[] flatMap = new GpuTexture[2];
    private final GpuTextureView[] flatMapView = new GpuTextureView[2];
    private GpuTexture flatDepth;
    private GpuTextureView flatDepthView;
    private final boolean[] flatReady = new boolean[2];
    private boolean flatFailed;
    private RenderPipeline flatMapPipeline;
    private final RenderPipeline[] flatTilesPipeline = new RenderPipeline[4];

    /** Whether the draw has a texture slot left for the map, after all the others it reads. */
    private static boolean flatFits(boolean twoSources, boolean flowTex, boolean mapLayers, boolean memory, boolean near, boolean drawn, boolean below) {
        int slots = (twoSources ? TextureSlots.GENERATED_FRAME : TextureSlots.GENERATED_FRAME / 2) + (flowTex ? 2 : 0)
                + (mapLayers ? twoSources ? 2 : 1 : 0) + (memory ? 1 : 0) + (near ? 1 : 0) + (drawn ? 1 : 0) + (below ? 1 : 0) + 1;
        int count = TextureSlots.room();
        return count == Integer.MAX_VALUE || slots <= Math.min(count, 16);
    }

    /** Whether what moves by itself in s can be told from the world. */
    private static boolean flatKnown(FrameSlot s) {
        return s.hasTerrainDepth || s.entityCount == 0;
    }

    /**
     * Moves the flat pieces of real frames a and b (null: only a) to where they are in the generated frame, w x h.
     * which: 0 the world, 1 with the translucent blocks. False: not to be used.
     */
    private boolean moveFlat(CommandEncoder encoder, int which, int w, int h, FrameSlot a, FrameSlot b, GpuSampler nearest) {
        if (flatFailed || debugView || !flatKnown(a) || (b != null && !flatKnown(b))) return false;
        try {
            GpuDevice device = RenderSystem.getDevice();
            if (flatDepth == null || flatDepth.getWidth(0) != w || flatDepth.getHeight(0) != h) {
                closeFlatMaps();
                flatDepth = device.createTexture("VFrameGen flat pieces depth", GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, w, h, 1, 1);
                flatDepthView = device.createTextureView(flatDepth);
            }
            if (flatMap[which] == null) {
                flatMap[which] = device.createTexture("VFrameGen flat pieces " + which, GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                        GpuFormat.RGBA16_FLOAT, w, h, 1, 1);
                flatMapView[which] = device.createTextureView(flatMap[which]);
            }
            findFlat(encoder, which, a, false, nearest);
            if (b != null) findFlat(encoder, which, b, true, nearest);
            if (flatMapPipeline == null) {
                BindGroupLayout.Builder layout = BindGroupLayout.builder();
                for (String tex : new String[]{"DepthA", "DepthB", "TilesA", "TilesB"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
                flatMapPipeline = RenderPipeline.builder()
                        .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/flatmap"))
                        .withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/flatmap"))
                        .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/flatmap"))
                        .withBindGroupLayout(layout.withUniform("FrameGen", UniformType.UNIFORM_BUFFER).build())
                        .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, true))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .withCull(false)
                        .build();
            }
            FrameSlot second = b != null ? b : a;
            int tiles = a.flatTiles[which].getWidth(0) * a.flatTiles[which].getHeight(0);
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen flat pieces", Passes.colorDepth(GpuFormat.RGBA16_FLOAT), flatMapView[which],
                    Optional.of(new org.joml.Vector4f(0f)), flatDepthView, OptionalDouble.of(0.0))) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(flatMapPipeline, pass.activeSubpass()));
                pass.setUniform("DepthA", which == 1 ? a.layerDepthView : a.depthView, nearest);
                pass.setUniform("DepthB", which == 1 ? second.layerDepthView : second.depthView, nearest);
                pass.setUniform("TilesA", a.flatTilesView[which], nearest);
                pass.setUniform("TilesB", second.flatTilesView[which], nearest);
                pass.setUniform("FrameGen", ubo);
                pass.draw(6 * tiles * (b != null ? 2 : 1), 1, 0, 0);
            }
            return true;
        } catch (RuntimeException | LinkageError e) {
            flatFailed = true;
            VFrameGen.LOGGER.warn("Could not move flat pieces of the picture as a whole; every pixel is searched for instead, which is slower", e);
            return false;
        }
    }

    /** Finds the flat pieces of real frame s (flattiles.fsh), once: every generated frame from it uses the same. */
    private void findFlat(CommandEncoder encoder, int which, FrameSlot s, boolean second, GpuSampler nearest) {
        GpuTexture depth = which == 1 ? s.layerDepth : s.depth;
        int w = depth.getWidth(0), h = depth.getHeight(0), tile = nearTile(h);
        s.ensureFlat(which, (w + tile - 1) / tile, (h + tile - 1) / tile);
        if (s.flatNs[which] == s.extractNs && s.extractNs != 0) return;
        int kind = which * 2 + (second ? 1 : 0);
        if (flatTilesPipeline[kind] == null) {
            BindGroupLayout.Builder layout = BindGroupLayout.builder();
            for (String tex : which == 1 ? new String[]{"Depth", "Other", "Mask", "Ground"} : new String[]{"Depth", "Other", "Mask"}) {
                layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
            }
            RenderPipeline.Builder builder = RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/flattiles" + kind))
                    .withVertexShader("core/screentriangle")
                    .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/flattiles"))
                    .withBindGroupLayout(layout.withUniform("FrameGen", UniformType.UNIFORM_BUFFER).build())
                    .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
            if (which == 1) builder.withShaderDefine("LAYER");
            if (second) builder.withShaderDefine("SECOND");
            flatTilesPipeline[kind] = builder.build();
        }
        try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen flat tiles", Passes.color(s.flatTilesView[which]), s.flatTilesView[which], Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(flatTilesPipeline[kind], pass.activeSubpass()));
            pass.setUniform("Depth", which == 1 ? s.layerDepthView : s.depthView, nearest);
            pass.setUniform("Other", which == 1 ? s.layerView : s.terrainDepthView, nearest);
            pass.setUniform("Mask", s.maskView, nearest);
            if (which == 1) pass.setUniform("Ground", s.terrainDepthView, nearest);
            pass.setUniform("FrameGen", ubo);
            pass.draw(3, 1, 0, 0);
        }
        s.flatNs[which] = s.extractNs;
    }

    /** Where between a (0) and b (1) the frame being generated is. */
    private float generatedAt;

    /** Whether the draw in heldEdge has texture slots for all it reads. */
    private static boolean heldEdgeFits(boolean twoSources, int more) {
        int slots = (twoSources ? TextureSlots.GENERATED_FRAME : TextureSlots.GENERATED_FRAME / 2) + 2 + more, room = TextureSlots.room();
        return room == Integer.MAX_VALUE || slots <= Math.min(room, 16);
    }

    private RenderPipeline heldPipeline(FrameSlot a, FrameSlot b, int variant, int step, boolean glow) {
        return pipeline(colorFormat, b != null, variant, step, false, false, true, glow, layersOf(a, b), false, false, false);
    }

    /** Lays the held item's soft edge over the generated frame, only in the tiles around it (heldtiles.vsh). */
    private void heldEdge(CommandEncoder encoder, GpuTextureView target, int variant, FrameSlot a, FrameSlot b, GpuSampler linear, GpuSampler nearest) {
        if (flatFailed || !heldEdgeFits(b != null, 0)) return;
        FrameSlot shown = b != null && generatedAt >= 0.5f ? b : a; // (the item is that frame's)
        // (Not only when the flat pieces are moved as well: then the edge was gone in every generated frame without them,
        // such as while their shaders were not ready, or without the depth from before the entities.)
        try {
            findFlat(encoder, 0, shown, shown != a, nearest);
        } catch (RuntimeException | LinkageError e) {
            flatFailed = true;
            VFrameGen.LOGGER.warn("Could not find the held item's edge; it stays hard in generated frames", e);
            return;
        }
        try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen held item's edge", Passes.color(target), target, Optional.empty())) {
            // (With a flame or such on it, what is remembered behind that as well: once that is ready, and as long as it has a slot.)
            boolean glow = shown.glows > 0 && memoryReady && heldEdgeFits(b != null, 1);
            RenderPipeline take = heldPipeline(a, b, variant, HELD_TAKE_STEP, glow), add = heldPipeline(a, b, variant, HELD_STEP, glow);
            if (glow && (!ShaderPrep.have(add, pass.activeSubpass(), true) | !ShaderPrep.have(take, pass.activeSubpass(), true))) {
                glow = false;
                take = heldPipeline(a, b, variant, HELD_TAKE_STEP, false);
                add = heldPipeline(a, b, variant, HELD_STEP, false);
            }
            // (Both or neither: one alone is a dark or a far too bright edge.)
            if (!use(pass, add)) return;
            for (RenderPipeline draw : new RenderPipeline[]{take, add}) {
                if (!use(pass, draw)) return;
                pass.setUniform("HeldTiles", shown.flatTilesView[0], nearest);
                pass.setUniform("HeldDepth", shown.depthView, nearest);
                if (glow) pass.setUniform("Memory", memoryView[memoryAt], nearest);
                bindSource(pass, "A", a, a.maskView, false, linear, nearest);
                if (b != null) bindSource(pass, "B", b, b.maskView, false, linear, nearest);
                pass.setUniform("FrameGen", ubo);
                for (int k = 0; k < 4; k++) pass.setUniform(PARTS_UNIFORMS[k], partsUbo[k]);
                pass.draw(6 * shown.flatTiles[0].getWidth(0) * shown.flatTiles[0].getHeight(0), 1, 0, 0);
            }
        }
    }

    // How the light on the world changed from real frame a to b (LIGHTTILES), a pixel a tile, and the same carried on to what
    // only one of the two sees (lightspread.fsh).
    private final GpuTexture[] lightTex = new GpuTexture[3];
    private final GpuTextureView[] lightView = new GpuTextureView[3];
    private RenderPipeline lightSpreadPipeline;
    // How far that change has come by the generated frame (lightgone.fsh), and the same made even.
    private final RenderPipeline[] lightGonePipeline = new RenderPipeline[2];
    private boolean lightReady, lightFailed;

    /** Measures how the light changed between a and b, on the flat pieces both see. False: not to be used. */
    private boolean measureLight(CommandEncoder encoder, FrameSlot a, FrameSlot b, GpuSampler linear, GpuSampler nearest) {
        if (lightFailed || !flatFits(true, false, false, false, false, false, false)) return false;
        int w = a.flatTiles[0].getWidth(0), h = a.flatTiles[0].getHeight(0);
        try {
            if (lightTex[0] == null || lightTex[0].getWidth(0) != w || lightTex[0].getHeight(0) != h) {
                closeLight();
                GpuDevice device = RenderSystem.getDevice();
                for (int i = 0; i < 3; i++) {
                    lightTex[i] = device.createTexture("VFrameGen light change " + i, GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                            GpuFormat.RGBA16_FLOAT, w, h, 1, 1);
                    lightView[i] = device.createTextureView(lightTex[i]);
                }
            }
            if (lightSpreadPipeline == null) {
                lightSpreadPipeline = RenderPipeline.builder()
                        .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/lightspread"))
                        .withVertexShader("core/screentriangle")
                        .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/lightspread"))
                        .withBindGroupLayout(BindGroupLayout.builder().withUniform("Light", UniformType.COMBINED_IMAGE_SAMPLER).build())
                        .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .build();
            }
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen light change", Passes.color(lightView[0]), lightView[0], Optional.empty())) {
                if (!use(pass, pipeline(GpuFormat.RGBA16_FLOAT, true, 0, LIGHT_STEP, false, false, true, false, layersOf(a, b), false, true, false))) return true;
                pass.setUniform("Map", flatMapView[0], nearest);
                bindSource(pass, "A", a, a.maskView, false, linear, nearest);
                bindSource(pass, "B", b, b.maskView, false, linear, nearest);
                pass.setUniform("FrameGen", ubo);
                for (int k = 0; k < 4; k++) pass.setUniform(PARTS_UNIFORMS[k], partsUbo[k]);
                pass.draw(3, 1, 0, 0);
            }
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen light change around", Passes.color(lightView[1]), lightView[1], Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(lightSpreadPipeline, pass.activeSubpass()));
                pass.setUniform("Light", lightView[0], nearest);
                pass.draw(3, 1, 0, 0);
            }
            for (int i = 0; i < 2; i++) {
                boolean smooth = i == 1;
                if (lightGonePipeline[i] == null) {
                    BindGroupLayout.Builder layout = BindGroupLayout.builder().withUniform("Light", UniformType.COMBINED_IMAGE_SAMPLER);
                    if (!smooth) for (String tex : new String[]{"Map", "DepthA", "DepthB"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
                    RenderPipeline.Builder builder = RenderPipeline.builder()
                            .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, smooth ? "pipeline/lightgone_smooth" : "pipeline/lightgone"))
                            .withVertexShader("core/screentriangle")
                            .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/lightgone"))
                            .withBindGroupLayout(layout.withUniform("FrameGen", UniformType.UNIFORM_BUFFER).build())
                            .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
                    if (smooth) builder.withShaderDefine("SMOOTH");
                    lightGonePipeline[i] = builder.build();
                }
                GpuTextureView to = lightView[smooth ? 1 : 2];
                try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen light change so far", Passes.color(to), to, Optional.empty())) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(lightGonePipeline[i], pass.activeSubpass()));
                    pass.setUniform("Light", lightView[smooth ? 2 : 1], smooth ? nearest : linear);
                    if (!smooth) {
                        pass.setUniform("Map", flatMapView[0], nearest);
                        pass.setUniform("DepthA", a.depthView, nearest);
                        pass.setUniform("DepthB", b.depthView, nearest);
                    }
                    pass.setUniform("FrameGen", ubo);
                    pass.draw(3, 1, 0, 0);
                }
            }
            return true;
        } catch (RuntimeException | LinkageError e) {
            lightFailed = true;
            VFrameGen.LOGGER.warn("Could not measure how the light changed between two frames; moving shadows can jump on what is close", e);
            return false;
        }
    }

    private void closeLight() {
        for (int i = 0; i < 3; i++) {
            if (lightView[i] != null) lightView[i].close();
            if (lightTex[i] != null) lightTex[i].close();
            lightView[i] = null;
            lightTex[i] = null;
        }
    }

    private void closeFlatMaps() {
        closeLight();
        for (int i = 0; i < 2; i++) {
            if (flatMapView[i] != null) flatMapView[i].close();
            if (flatMap[i] != null) flatMap[i].close();
            flatMapView[i] = null;
            flatMap[i] = null;
        }
        if (flatDepthView != null) flatDepthView.close();
        if (flatDepth != null) flatDepth.close();
        flatDepthView = null;
        flatDepth = null;
    }

    private void closeNear() {
        for (GpuTextureView v : new GpuTextureView[]{nearView, nearDepthView}) if (v != null) v.close();
        for (GpuTexture t : new GpuTexture[]{nearTex, nearDepth}) if (t != null) t.close();
        nearView = nearDepthView = null;
        nearTex = nearDepth = null;
        nearEmpty = false;
    }

    /** belowTex is up to date and the draw has a slot left for it (counted with the memory's and, with mobs, the depth's). */
    private boolean belowReady;

    private boolean belowFits(boolean twoSources, boolean mapLayers) {
        int slots = (twoSources ? TextureSlots.GENERATED_FRAME : TextureSlots.GENERATED_FRAME / 2) + (mapLayers ? twoSources ? 2 : 1 : 0)
                + 1 + (twoSources && mobsDrawn ? 1 : 0) + 1;
        int count = TextureSlots.room();
        return count == Integer.MAX_VALUE || slots <= Math.min(count, 16);
    }

    /** The memory is one more texture: only where the draw has a slot left (OpenGL promises 16). */
    private static boolean memoryFits(boolean twoSources, int variant, boolean flowTex, boolean mapLayers) {
        if (variant == 2) return false; // the full-resolution pass only puts the GUI and the item back
        int slots = (twoSources ? TextureSlots.GENERATED_FRAME : TextureSlots.GENERATED_FRAME / 2) + (flowTex ? 2 : 0)
                + (mapLayers ? twoSources ? 2 : 1 : 0) + 1;
        int count = TextureSlots.room();
        return count == Integer.MAX_VALUE || slots <= Math.min(count, 16);
    }

    /**
     * Brings the memory up to real frame a, once per real frame. Where the held item is part of the picture
     * (a shader pack; without one the world behind it is known, FrameSlot.noHand), and with mobs around, for
     * what is behind them. False: none to use.
     */
    private boolean updateMemory(CommandEncoder encoder, FrameSlot a, boolean fromNoHand, float darkening, float darkeningKind) {
        boolean mobs = MOBS && a.entityCount > 0 && a.hasTerrainDepth && (interpolated() || Compat.ownBodyDrawn() || !a.firstPerson);
        boolean wanted = !memoryFailed && (mobs || !(a.hasHand && !Compat.shaderPackActive())) && (a.firstPerson || ownBodyLock(a));
        if (!wanted) {
            memoryValid = false;
            return false;
        }
        if (memoryValid && memoryNs == a.extractNs) return true;
        try {
            GpuDevice device = RenderSystem.getDevice();
            // (Only the one drawn into now: what is in the other still counts after the render scale changed.)
            int to = 1 - memoryAt;
            memorySized(device, to, memoryTex, memoryView, "VFrameGen remembered scenery");
            if (memoryTex[memoryAt] == null) memorySized(device, memoryAt, memoryTex, memoryView, "VFrameGen remembered scenery");
            if (memoryUbo == null) {
                memoryUbo = device.createBuffer(() -> "VFrameGen remembered scenery uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, MEMORY_UBO_SIZE);
            }
            if (memoryPipeline == null) memoryPipeline = memoryPipeline(0);
            if (memoryLightPipeline == null) memoryLightPipeline = memoryPipeline(2);
            if (memoryLightTex == null) {
                memoryLightTex = device.createTexture("VFrameGen light on remembered scenery", GpuTexture.USAGE_RENDER_ATTACHMENT
                        | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA16_FLOAT, 64, 36, 1, 1);
                memoryLightView = device.createTextureView(memoryLightTex);
            }
            // Without a shader pack the layer has what is behind the held item.
            // Between two real frames next to nothing is hidden in both, and what is around it does as well.
            boolean picture = a.layered && Compat.shaderPackActive() && !interpolated();
            if (picture) {
                memorySized(device, to, pictureTex, pictureView, "VFrameGen remembered picture");
                if (pictureTex[memoryAt] == null || !pictureValid) memorySized(device, memoryAt, pictureTex, pictureView, "VFrameGen remembered picture");
            }
            if (picture && picturePipeline == null) picturePipeline = memoryPipeline(1);
            // After a teleport, a pause or another world, what it holds is somewhere else.
            FrameGenConfig cfg = VFrameGen.config();
            boolean keep = memoryValid && memoryLevel.get() == a.level && memoryInside == a.inside && a.extractNs > memoryNs
                    && a.extractNs - memoryNs < MEMORY_GAP_NS && a.pos.distance(memoryPos) <= cfg.maxCameraJumpBlocks;
            Matrix4f viewProjRot = new Matrix4f(a.proj).mul(a.viewRot);
            // The camera stood still: what it holds is still right, and drawing it again would cost for nothing.
            if (keep && pictureValid == picture && a.extractNs - memoryDrawnNs < MEMORY_REFRESH_NS && a.pos.distanceSquared(memoryPos) < 1.0e-10
                    && viewProjRot.equals(memoryViewProjRot, 1.0e-6f)) {
                memoryNs = a.extractNs;
                return true;
            }
            boolean reversedZ = ndcDepthAt(a.proj, 1.0f) > ndcDepthAt(a.proj, 100.0f);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                encoder.writeToBuffer(memoryUbo.slice(), Std140Builder.onStack(stack, MEMORY_UBO_SIZE)
                        .putMat4f(new Matrix4f(memoryViewProjRot).invert())
                        .putMat4f(new Matrix4f(viewProjRot).translate((float) (memoryPos.x - a.pos.x),
                                (float) (memoryPos.y - a.pos.y), (float) (memoryPos.z - a.pos.z)))
                        .putMat4f(new Matrix4f(viewProjRot).invert())
                        .putMat4f(memoryViewProjRot)
                        .putVec4(reversedZ ? 1f : 0f, device.getDeviceInfo().isZZeroToOne() ? 1f : 0f, memoryTex[memoryAt].getWidth(0), memoryTex[memoryAt].getHeight(0))
                        .putVec4(keep ? 1f : 0f, a.hasTerrainDepth ? 1f : 0f, darkening, darkeningKind)
                        .get());
            }
            GpuSampler linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            if (picture && !pictureValid) {
                // Nothing in it yet (alpha -1).
                encoder.createRenderPass(() -> "VFrameGen remembered picture", Passes.color(pictureView[memoryAt]), pictureView[memoryAt],
                        Optional.of(new org.joml.Vector4f(0f, 0f, 0f, -1f))).close();
            }
            // (First how the light on it has changed, in a small picture.)
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen light on remembered scenery", Passes.color(memoryLightView), memoryLightView, Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(memoryLightPipeline, pass.activeSubpass()));
                pass.setUniform("World", fromNoHand ? a.noHandView : a.worldView, linear);
                pass.setUniform("Depth", a.depthView, nearest);
                pass.setUniform("Mask", a.maskView, nearest);
                pass.setUniform("Terrain", a.terrainDepthView, nearest);
                pass.setUniform("Prev", memoryView[memoryAt], linear);
                pass.setUniform("SceneMemory", memoryUbo);
                pass.draw(3, 1, 0, 0);
            }
            for (int k = 0; k < (picture ? 2 : 1); k++) {
                boolean second = k == 1;
                GpuTextureView[] views = second ? pictureView : memoryView;
                try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen remembered scenery", Passes.color(views[to]), views[to], Optional.empty())) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(second ? picturePipeline : memoryPipeline, pass.activeSubpass()));
                    pass.setUniform("World", fromNoHand && !second ? a.noHandView : a.worldView, linear);
                    pass.setUniform("Depth", a.depthView, nearest);
                    pass.setUniform("Mask", a.maskView, nearest);
                    pass.setUniform("Terrain", a.terrainDepthView, nearest);
                    pass.setUniform("Prev", views[memoryAt], linear);
                    pass.setUniform("Light", memoryLightView, linear);
                    if (second) pass.setUniform("Surface", a.layerDepthView, nearest);
                    pass.setUniform("SceneMemory", memoryUbo);
                    pass.draw(3, 1, 0, 0);
                }
            }
            memoryAt = to;
            pictureValid = picture;
            memoryNs = a.extractNs;
            memoryDrawnNs = a.extractNs;
            memoryLevel = new java.lang.ref.WeakReference<>(a.level);
            memoryInside = a.inside;
            memoryPos.set(a.pos);
            memoryViewProjRot.set(viewProjRot);
            memoryValid = true;
            return true;
        } catch (RuntimeException e) {
            memoryFailed = true;
            memoryValid = false;
            VFrameGen.LOGGER.warn("Remembered scenery failed; it stays off", e);
            return false;
        }
    }

    /** kind: 0 the scenery, 1 the finished picture, 2 how the light on it changed. */
    private static RenderPipeline memoryPipeline(int kind) {
        BindGroupLayout.Builder layout = BindGroupLayout.builder();
        for (String tex : new String[]{"World", "Depth", "Mask", "Terrain", "Prev"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
        if (kind != 2) layout.withUniform("Light", UniformType.COMBINED_IMAGE_SAMPLER);
        if (kind == 1) layout.withUniform("Surface", UniformType.COMBINED_IMAGE_SAMPLER);
        RenderPipeline.Builder builder = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, kind == 0 ? "pipeline/scenememory" : kind == 1 ? "pipeline/scenememory_picture" : "pipeline/scenememory_light"))
                .withVertexShader("core/screentriangle")
                .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/scenememory"))
                .withBindGroupLayout(layout.withUniform("SceneMemory", UniformType.UNIFORM_BUFFER).build())
                .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
        if (kind == 1) builder.withShaderDefine("PICTURE");
        if (kind == 2) builder.withShaderDefine("LIGHT");
        return builder.build();
    }

    private void memorySized(GpuDevice device, int k, GpuTexture[] tex, GpuTextureView[] view, String name) {
        if (tex[k] != null && tex[k].getWidth(0) == renderWidth && tex[k].getHeight(0) == renderHeight) return;
        if (view[k] != null) view[k].close();
        if (tex[k] != null) tex[k].close();
        tex[k] = device.createTexture(name, GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA16_FLOAT, renderWidth, renderHeight, 1, 1);
        view[k] = device.createTextureView(tex[k]);
    }

    // Generated frames at the render scale: the search (most of their GPU time) runs on the render
    // scale's pixels, the result is upscaled like a real frame, and a cheap full-resolution pass puts
    // the GUI and held item back on top, sharp.
    private GpuTexture lowTex, upTmpTex, upTex;
    private GpuTextureView lowView, upTmpView, upView;
    private int lowW, lowH, upW, upH;
    private GpuFormat lowFormat;

    private boolean generateAtRenderScale(boolean twoSources) {
        if (renderWidth >= width && renderHeight >= height) return false;
        // With two real frames its last pass reads 13 textures, one more than the game's own OpenGL renderer has
        // slots for (one real frame, low-latency mode: 7).
        if (twoSources && !TextureSlots.fitsUpscaled()) return false;
        FrameGenConfig cfg = VFrameGen.config();
        return cfg.upscaler != FrameGenConfig.Upscaler.TEMPORAL
                || cfg.generatedUpscaler != FrameGenConfig.GeneratedUpscaler.FULL_RESOLUTION;
    }

    /** Edge-adaptive or bicubic, the same as the real frames (Temporal: the generated-frame setting). */
    private static boolean generatedEdgeAdaptive() {
        FrameGenConfig cfg = VFrameGen.config();
        return switch (cfg.upscaler) {
            case BICUBIC -> false;
            case EDGE_ADAPTIVE -> true;
            case TEMPORAL -> cfg.generatedUpscaler != FrameGenConfig.GeneratedUpscaler.BICUBIC;
        };
    }

    private void ensureLowRes(GpuDevice device) {
        int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
        if (lowTex == null || lowW != renderWidth || lowH != renderHeight || lowFormat != colorFormat) {
            if (lowView != null) lowView.close();
            if (lowTex != null) lowTex.close();
            lowTex = device.createTexture("VFrameGen generated (render scale)", usage | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC, colorFormat, renderWidth, renderHeight, 1, 1);
            lowView = device.createTextureView(lowTex);
            lowW = renderWidth;
            lowH = renderHeight;
        }
        if (upTex == null || upW != width || upH != height || lowFormat != colorFormat) {
            if (upTmpView != null) upTmpView.close();
            if (upTmpTex != null) upTmpTex.close();
            if (upView != null) upView.close();
            if (upTex != null) upTex.close();
            upTmpTex = device.createTexture("VFrameGen generated upscale", usage, colorFormat, width, height, 1, 1);
            upTmpView = device.createTextureView(upTmpTex);
            upTex = device.createTexture("VFrameGen generated upscaled", usage | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC, colorFormat, width, height, 1, 1);
            upView = device.createTextureView(upTex);
            upW = width;
            upH = height;
        }
        lowFormat = colorFormat;
    }

    /**
     * Draw the frame for camera dstPos / dstViewRot / dstProj into outTex, from source a alone, or
     * from a and b blended at t (interpolated mode).
     */
    private CommandEncoder renderPass(Vector3d dstPos, FrameSlot a, FrameSlot b, float t) {
        // The camera went through the surface of water in between: nothing in one of the two looks like it does in the
        // other, and mixed they showed both at once. Each half of the way is made from the frame on its side alone.
        if (b != null && a.inside != b.inside) {
            a = b = t < 0.5f ? a : b;
            // (Its place too: the water is so close to the eye there that the smallest step up or down tore it.)
            dstPos = a.pos;
        }
        FrameGenConfig cfg = VFrameGen.config();
        GpuDevice device = RenderSystem.getDevice();
        CommandEncoder encoder = device.createCommandEncoder();
        boolean zeroToOne = device.getDeviceInfo().isZZeroToOne();
        boolean shaderPack = Compat.shaderPackActive();
        boolean useDepth = switch (cfg.depthMode) {
            case DEPTH -> true;
            case ROTATION_ONLY -> false;
            // Shader packs keep a real depth buffer (verified with Iris + Complementary), so AUTO
            // reprojects with depth too.
            case AUTO -> true;
        };
        boolean reversedZ = ndcDepthAt(a.proj, 1.0f) > ndcDepthAt(a.proj, 100.0f);

        Matrix4f dstViewProjRot = new Matrix4f(dstProj).mul(dstViewRot);
        Matrix4f dstInvViewProjRot = new Matrix4f(dstViewProjRot).invert();
        FrameSlot bb = b != null ? b : a;
        // Motion blur takes depth from the frame that builds most of the picture.
        genSrc = b != null && t >= 0.5f ? b : a;
        genPos.set(dstPos);
        boolean lowRes = generateAtRenderScale(b != null);
        // (The render scale has just gone down, and the shaders for that are not ready: at full resolution until they are.)
        if (lowRes && !plainestReady(colorFormat, layersOf(a, b), 1, true) && plainestReady(colorFormat, layersOf(a, b), 0, false)) lowRes = false;

        String mixKind = colorFormat.name() + (b != null) + lowRes + layersOf(a, b);
        mix = mixFor(mixKind);
        ShaderPrep.basic = mix == 0;

        GpuQueryPool timer = startGpuTimer(device, encoder);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            Std140Builder ub = Std140Builder.onStack(stack, UBO_SIZE).putMat4f(dstInvViewProjRot);
            putSource(ub, a, dstViewProjRot, dstPos);
            putSource(ub, bb, dstViewProjRot, dstPos);
            ub.putVec4(cfg.guiDiffThreshold, cfg.debugTint ? 1f : 0f, cfg.sharpness, debugView ? 1f : 0f)
                    .putVec4(reversedZ ? 1f : 0f, zeroToOne ? 1f : 0f, 1f / width, 1f / height);
            putFlags(ub, a, shaderPack, useDepth, zeroToOne);
            putFlags(ub, bb, shaderPack, useDepth, zeroToOne);
            // y: "Follow mobs turning" (entityRotation) also keeps mobs in one piece (reproject.fsh, flowResidual).
            // zw: the pack's darkening towards the screen edges, which must not move with the pixels.
            if (!shaderPack) EdgeDarkening.reset();
            float darkening = shaderPack ? EdgeDarkening.strength() : 0f, darkeningKind = EdgeDarkening.byBrightness();
            generatedAt = t;
            ub.putVec4(t, cfg.entityRotation ? 1f : 0f, darkening, darkeningKind);
            // Moving entities: only between two real frames (interpolated), where both positions are known.
            int countA = b != null ? putEntities(null, a, b, t, dstViewProjRot, dstPos) : 0;
            int countB = b != null ? putEntities(null, b, a, 1f - t, dstViewProjRot, dstPos) : 0;
            ub.putVec4(countA, countB, a.hasTerrainDepth ? 1f : 0f, (b != null ? b : a).hasTerrainDepth ? 1f : 0f);
            boolean parts = cfg.entityRotation && b != null;
            partsOut = parts ? partsA : null;
            java.util.Arrays.fill(partSlotA, -1);
            partsUsed = 0;
            putEntities(ub, a, b, t, dstViewProjRot, dstPos);
            mobPartsA = partsUsed;
            partsOut = parts ? partsB : null;
            partsUsed = 0;
            putEntities(ub, b != null ? b : a, b != null ? a : null, 1f - t, dstViewProjRot, dstPos);
            mobPartsB = partsUsed;
            // (Either will do: a lone mob that was off the screen in one of the two is only in the other.)
            bitsDrawn = may(MIX_PARTICLES) && parts && MOBS && useDepth && a.hasTerrainDepth && b.hasTerrainDepth ? putParticles(encoder, a, b, t) : 0;
            mobsDrawn = may(MIX_MOBS) && MOBS && mobPartsA + mobPartsB + bitsDrawn > 0 && useDepth && a.hasTerrainDepth && b.hasTerrainDepth;
            partsOut = null;
            flow = may(MIX_FLOW) && b != null && VFrameGen.config().opticalFlow && TextureSlots.fitsFlow() ? flowFor(a, b) : null;
            // Not kept up where the pass that searches has no texture slot left to read it.
            int searchPass = lowRes ? 1 : 0;
            if (b != null && shaderPack && useDepth) EdgeDarkening.sample(encoder, a, b, otherViewProj(b, a), reversedZ, zeroToOne);
            memoryReady = (may(MIX_MEMORY) || mix == 0 && shaderPack && plainMemory(colorFormat, b != null, searchPass, mapLayersFit(searchPass, a, b, false),
                    layersOf(a, b), !"OpenGL".equalsIgnoreCase(backendName()))) && memoryFits(b != null, searchPass, flow != null, mapLayersFit(searchPass, a, b, flow != null))
                    && updateMemory(encoder, a, (lowRes && cfg.upscaler != FrameGenConfig.Upscaler.TEMPORAL) || layersOf(a, b), darkening, darkeningKind);
            ub.putMat4f(otherViewProj(a, bb)).putMat4f(otherViewProj(bb, a));
            // A flow texel times (fw, fh) is a uv offset.
            float fw = flow != null ? flow.pixelsPerUnit / flow.width : 0f, fh = flow != null ? flow.pixelsPerUnit / flow.height : 0f;
            // Forward and backward flow may disagree by a pixel (of the measured image) and still be trusted.
            ub.putVec4(flow != null ? 1f : 0f, 1f, fw, fh);
            // Measured with the camera turning and nothing else moving: below 2.5 pixels (or with the two
            // directions more than a pixel apart) the flow moved 1-7% of the screen that depth already
            // had right; above it, 0.05%, while burning mobs' fire was still followed.
            ub.putVec4(2.5f, 48f, flow != null ? flow.width : 0f, flow != null ? flow.height : 0f);
            ub.putVec4(lowRes ? (float) renderWidth / width : 1f,
                    lowRes && cfg.upscaler != FrameGenConfig.Upscaler.TEMPORAL ? 1f : 0f,
                    TemporalUpscaler.wanted() ? 1f : 0f, cfg.autoHudMotion ? 1f : 0f);
            putMinimap(ub, a);
            putMinimap(ub, bb);
            putMapLayer(ub, a);
            putMapLayer(ub, bb);
            // Both sources and all their depth textures are made in one size (FrameSlot.create).
            ub.putVec4(a.depth.getWidth(0), a.depth.getHeight(0), 0f, 0f);
            ByteBuffer data = ub.get();
            encoder.writeToBuffer(ubo.slice(), data);
            // The parts (only the ones in use carry meaning; the rest are never read).
            for (int k = 0; k < 4; k++) {
                int inBlock = Math.min((k < 2 ? mobPartsA : mobPartsB) - (k & 1) * PARTS_BLOCK_PARTS, PARTS_BLOCK_PARTS);
                if (inBlock <= 0) continue;
                partsData.clear();
                partsData.asFloatBuffer().put(k < 2 ? partsA : partsB, (k & 1) * PARTS_BLOCK_PARTS * 32, inBlock * 32);
                encoder.writeToBuffer(partsUbo[k].slice(0, inBlock * 128L), partsData.limit(inBlock * 128));
            }
        }

        GpuSampler linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        if (lowRes) {
            ensureLowRes(device);
            searchPasses(encoder, lowView, 1, a, b, linear, nearest);
            // Anti-aliased before the upscale (on the render scale's pixels, half the cost or less):
            // the real frames get it after theirs, but without it the generated frames' edges came out
            // jagged next to the real frames' smooth ones, and distant detail flickered.
            AntiAliasing.applyGenerated(lowTex, lowView);
            RenderScale.upscaleGenerated(encoder, lowView, renderWidth, renderHeight, upTmpView, upView,
                    width, height, colorFormat, generatedEdgeAdaptive());
            reprojectPass(encoder, outView, 2, 0, a, b, linear, nearest);
        } else {
            searchPasses(encoder, outView, 0, a, b, linear, nearest);
        }
        if (timer != null) encoder.writeTimestamp(timer, 1);
        ShaderPrep.basic = false;
        java.util.Set<Integer> mixes = mixesReady.computeIfAbsent(mixKind, k -> new java.util.HashSet<>());
        if (mix == MIX_ALL) mixWanted = mixUsed();
        if (!unprepared) {
            mixes.add(mixUsed());
            if (mix == 0) mixes.add(0);
        } else {
            unprepared = false;
            markedA = markedB = -1;
            genSrc = null;
            if (mix == 0) {
                // The real frame once more in its place. (Until these are ready there are only real frames: canInterpolate.)
                mixes.clear();
                encoder.copyTextureToTexture(a.finalImage, outTex, 0, 0, 0, 0, 0, width, height);
            } else {
                // This very frame again, with what is ready.
                if (mix != MIX_ALL) mixPlainest = true;
                encoder.submit();
                mixTries++;
                try {
                    return renderPass(dstPos, a, b, t);
                } finally {
                    mixTries--;
                }
            }
        }
        return encoder;
    }

    /**
     * Xaero's rotating minimap in source s, turned to the output's yaw: its centre and half size
     * (output pixels, y up; w = 1 when on), then the turn (radians) and the radius around the
     * centre (the player arrow) kept as it is. Measured: the map turns on screen by exactly the
     * camera's yaw change (Camera.yRot, the angle Xaero draws it with, not the view matrix's:
     * mods that roll or offset the view change that), about its centre.
     */
    private static boolean minimapOn(FrameSlot s) {
        float[] m = s.minimap;
        return VFrameGen.config().xaeroMinimapRotation && s.hasMinimap && m[8] < 0.5f && m[9] < 0.5f && s.guiScale > 0
                && MinimapProbe.fresh();
    }

    /** Where the minimap picture of source s is on screen (see FrameSlot.mapLayer); empty when it is not turned. */
    private static void putMapLayer(Std140Builder ub, FrameSlot s) {
        if (s.hasMapLayer && minimapOn(s)) ub.putVec4(s.mapRect[0], s.mapRect[1], s.mapRect[2], s.mapRect[3]);
        else ub.putVec4(0f, 0f, 0f, 0f);
    }

    /**
     * How many pixels the minimap picture sits inside the box edge: Xaero's frame is drawn in screen pixels that
     * follow the minimap scale only, not the GUI scale. Measured from dumps of the picture: scale 2 gives 18 px at
     * GUI scale 2 (box 75 units) and 18 px at GUI scale 3 (box 98 units), so 9 px per minimap scale. The old
     * 4.5 * scale GUI units was right only at GUI scale 2 and left a ring of un-turned map at GUI scale 3.
     */
    static float minimapFrameInsetPx(float[] m) {
        return 9f * m[5];
    }

    private void putMinimap(Std140Builder ub, FrameSlot s) {
        float[] m = s.minimap;
        boolean on = minimapOn(s);
        // (Not the minimap's, only put in with it: how high the camera is within its block. Still water is known by that.)
        float high = (float) (s.pos.y - Math.floor(s.pos.y));
        if (!on) {
            ub.putVec4(0f, 0f, 0f, 0f).putVec4(0f, 0f, 0f, high);
            return;
        }
        // MinimapPipRenderState: x0 = x - 20 * scale, y0 = y - 5 * scale, x1 = x + boxSize + 20 * scale.
        float x = m[0] + (int) (20f * m[5]), y = m[1] + (int) (5f * m[5]);
        float box = m[2] - x - (int) (20f * m[5]);
        float gs = s.guiScale;
        float cx = (x + box * 0.5f) * gs, cyDown = (y + box * 0.5f) * gs;
        float half = box * 0.5f * gs - minimapFrameInsetPx(m);
        float turn = (float) Math.toRadians(net.minecraft.util.Mth.wrapDegrees(dstCamYaw - s.camYaw));
        ub.putVec4(cx, height - cyDown, half, 1f).putVec4(turn, 3f * m[5] * gs, m[10], high);
    }

    /**
     * Entities of source {@code src} that also are in {@code other}: their box (relative to src's
     * camera) and how far they move from src to the output frame, a fraction {@code f} of the way to
     * other. Written to ub when it isn't null (always all MAX_ENTITIES entries, unused ones empty).
     * Returns how many there are. Root motion only: works the same for any model or animation mod
     * (EMF/ETF, Fresh Animations), since the model itself is never looked at.
     *
     * <p>Per entity: box min (w: its screen motion x, source to output, in uv), box max (w: y),
     * motion, and its screen rectangle in the output frame. The shader starts an extra search
     * from (output pixel - screen motion) inside that rectangle: an entity that moved farther than
     * its own width would otherwise not be found at all.
     */
    private int putEntities(Std140Builder ub, FrameSlot src, FrameSlot other, float f, Matrix4f dstViewProjRot, Vector3d dstPos) {
        int n = 0;
        Matrix4f srcViewProj = entSrcViewProj;
        Matrix4f dstViewProj = entDstViewProj;
        srcViewProj.set(src.proj).mul(src.viewRot);
        dstViewProj.set(dstViewProjRot).translate(
                (float) (src.pos.x - dstPos.x), (float) (src.pos.y - dstPos.y), (float) (src.pos.z - dstPos.z));
        if (other != null) {
            // Those without model parts first: the shader has to know of a dropped item before the leg it lies against.
            // Then mobs that move, then mobs that stand still, and last the lines of lyrics and waypoint labels (lyricAt
            // looks at the last one to know whether there are any).
            boolean restingMobs = VFrameGen.config().entityRotation && src.hasTerrainDepth;
            for (int at = 0; at < src.entityCount * 4 && n < FrameSlot.MAX_ENTITIES; at++) {
                int i = at % src.entityCount, round = at / src.entityCount;
                boolean mob = src.partCount[i] > 0;
                if (src.entityIds[i] < 0 ? round != 3 : round != (mob ? 1 : 0) && (round != 2 || !restingMobs || !src.entityLiving[i])) continue;
                int j = indexOf(other, src.entityIds[i]);
                if (j < 0) continue;
                double dx = other.entityPos[j * 3] - src.entityPos[i * 3];
                double dy = other.entityPos[j * 3 + 1] - src.entityPos[i * 3 + 1];
                double dz = other.entityPos[j * 3 + 2] - src.entityPos[i * 3 + 2];
                // A line of Kangetsu Lyrics (id below zero): drawn as GUI, so it is moved on screen even
                // when it stays put in the world (the camera moved).
                boolean lyric = src.entityIds[i] < 0;
                // ...a waypoint label of Xaero's Minimap (ids below the lyric lines' range): fixed size on screen.
                boolean label = src.entityIds[i] < -0x40000000;
                // Body rotation too (setting entityRotation, experimental): it turns the mob as well.
                // A turn of more than 90 degrees between two real frames is a snap (spawn, teleport, a mod
                // resetting the body), not a motion to follow: it is left out instead of spinning the mob.
                float turnDeg = net.minecraft.util.Mth.wrapDegrees(other.entityYaw[j] - src.entityYaw[i]);
                float turn = VFrameGen.config().entityRotation && !lyric && Math.abs(turnDeg) <= 90f
                        ? (float) Math.toRadians(turnDeg) : 0f;
                double moved2 = dx * dx + dy * dy + dz * dz;
                // (A mob that stands still can turn its head, or breathe.)
                boolean still = !lyric && moved2 < 1.0e-8 && Math.abs(turn) < 1.0e-4f && partsStill(src, i, other, j);
                // (Listed all the same next to a mob, or in front of one: without it, a dropped item in a mob's box moved with
                // the mob, and the mob was drawn over a thin one.)
                // (Also a mob whose parts are not known, drawn in some way of its own.)
                boolean rests = still && (mob || !besideMob(src, i));
                if ((rests && round != 2) || moved2 > 64.0) continue; // still, or teleported
                if (!lyric && rests != (round == 2)) continue;
                // All of it behind the camera, then and now: not in the picture. (With no rectangle on the screen, the shader
                // took every pixel to be next to it.)
                if (!lyric && allBehind(src, i, dx, dy, dz, srcViewProj, dstViewProj)) continue;
                if (round == 2 && !(mob && redrawnAtRest(src, other, i))) {
                    // Known to stand still: optical flow has nothing to add, and its small errors left holes in the mob.
                    if (ub != null) putResting(ub, src, i);
                    n++;
                    continue;
                }
                if (label && (Float.isNaN(src.entityRect[i * 4]) || other.entityCount == 0)) continue; // not drawn: left as it is
                if (ub != null) {
                    float ox = (float) (src.entityPos[i * 3] - src.pos.x);
                    float oy = (float) (src.entityPos[i * 3 + 1] - src.pos.y);
                    float oz = (float) (src.entityPos[i * 3 + 2] - src.pos.z);
                    float[] bx = src.entityBox;
                    float mx = (float) dx * f, my = (float) dy * f, mz = (float) dz * f;
                    float rot = turn * f, rc = (float) Math.cos(rot), rs = (float) Math.sin(rot);
                    float x0 = ox + bx[i * 6], y0 = oy + bx[i * 6 + 1], z0 = oz + bx[i * 6 + 2];
                    float x1 = ox + bx[i * 6 + 3], y1 = oy + bx[i * 6 + 4], z1 = oz + bx[i * 6 + 5];
                    // The model can reach past that box (a cow's head and horns did, and stayed behind in part). The larger
                    // box takes no wall along: only what the mob itself drew moves, where the depth before mobs is known.
                    if (partsOut != null && src.partCount[i] > 0 && src.hasTerrainDepth) {
                        float[] pb = src.partBounds;
                        x0 = Math.min(x0, pb[i * 6]);
                        y0 = Math.min(y0, pb[i * 6 + 1]);
                        z0 = Math.min(z0, pb[i * 6 + 2]);
                        x1 = Math.max(x1, pb[i * 6 + 3]);
                        y1 = Math.max(y1, pb[i * 6 + 4]);
                        z1 = Math.max(z1, pb[i * 6 + 5]);
                    }
                    // Screen motion of the box centre, and the moved box's rectangle in the output.
                    float cx = (x0 + x1) * 0.5f, cy = (y0 + y1) * 0.5f, cz = (z0 + z1) * 0.5f;
                    org.joml.Vector4f cs = srcViewProj.transform(entCs.set(cx, cy, cz, 1f));
                    org.joml.Vector4f cd = dstViewProj.transform(entCd.set(cx + mx, cy + my, cz + mz, 1f));
                    float su = 0f, sv = 0f;
                    float rx0 = 2f, ry0 = 2f, rx1 = -1f, ry1 = -1f; // empty unless the whole box is in front
                    if (cs.w > 1.0e-4f && cd.w > 1.0e-4f) {
                        su = (cd.x / cd.w - cs.x / cs.w) * 0.5f;
                        sv = (cd.y / cd.w - cs.y / cs.w) * 0.5f;
                        boolean front = true;
                        float ux0 = 2f, uy0 = 2f, ux1 = -1f, uy1 = -1f;
                        for (int k = 0; k < 8 && front; k++) {
                            // The corner turned about the entity's position, then moved.
                            float kx = ((k & 1) == 0 ? x0 : x1) - ox, kz = ((k & 4) == 0 ? z0 : z1) - oz;
                            org.joml.Vector4f c = dstViewProj.transform(entCorner.set(
                                    ox + kx * rc - kz * rs + mx, ((k & 2) == 0 ? y0 : y1) + my, oz + kx * rs + kz * rc + mz, 1f));
                            if (c.w <= 1.0e-4f) {
                                front = false;
                                break;
                            }
                            float u = c.x / c.w * 0.5f + 0.5f, v = c.y / c.w * 0.5f + 0.5f;
                            ux0 = Math.min(ux0, u);
                            uy0 = Math.min(uy0, v);
                            ux1 = Math.max(ux1, u);
                            uy1 = Math.max(uy1, v);
                        }
                        if (front) {
                            rx0 = ux0;
                            ry0 = uy0;
                            rx1 = ux1;
                            ry1 = uy1;
                        }
                    }
                    // A line's rectangle in the source (where its old text is).
                    float sx0 = 2f, sy0 = 2f, sx1 = -1f, sy1 = -1f;
                    if (lyric) {
                        boolean front = true;
                        for (int k = 0; k < 8; k++) {
                            org.joml.Vector4f c = srcViewProj.transform(entCorner.set(
                                    (k & 1) == 0 ? x0 : x1, (k & 2) == 0 ? y0 : y1, (k & 4) == 0 ? z0 : z1, 1f));
                            if (c.w <= 1.0e-4f) {
                                front = false;
                                break;
                            }
                            float u = c.x / c.w * 0.5f + 0.5f, v = c.y / c.w * 0.5f + 0.5f;
                            sx0 = Math.min(sx0, u);
                            sy0 = Math.min(sy0, v);
                            sx1 = Math.max(sx1, u);
                            sy1 = Math.max(sy1, v);
                        }
                        if (!front) {
                            sx0 = 2f;
                            sy0 = 2f;
                            sx1 = -1f;
                            sy1 = -1f;
                        }
                    }
                    // A waypoint label: its own rectangle from Xaero's draw (GUI units -> uv, y up) in the source, and
                    // the same around the anchor's new place.
                    if (label && cs.w > 1.0e-4f && cd.w > 1.0e-4f) {
                        float scu = cs.x / cs.w * 0.5f + 0.5f, scv = cs.y / cs.w * 0.5f + 0.5f;
                        float dcu = cd.x / cd.w * 0.5f + 0.5f, dcv = cd.y / cd.w * 0.5f + 0.5f;
                        // The rectangle is in the units of the pose Xaero draws with: GUI units where it draws the label
                        // in the GUI (older versions), screen pixels where it draws it in its own pass (Xaero 26.6.3).
                        // The one that puts it nearest the waypoint's place on screen is the right one.
                        float[] er = src.entityRect;
                        float rcx = (er[i * 4] + er[i * 4 + 2]) * 0.5f, rcy = (er[i * 4 + 1] + er[i * 4 + 3]) * 0.5f;
                        float guiS = Math.max(src.guiScale, 1);
                        float dGui = Math.abs(rcx * guiS / width - scu) + Math.abs(1f - rcy * guiS / height - scv);
                        float dPix = Math.abs(rcx / width - scu) + Math.abs(1f - rcy / height - scv);
                        float gs = dPix < dGui ? 1f : guiS;
                        sx0 = er[i * 4] * gs / width;
                        sx1 = er[i * 4 + 2] * gs / width;
                        sy0 = 1f - er[i * 4 + 3] * gs / height;
                        sy1 = 1f - er[i * 4 + 1] * gs / height;
                        // Xaero draws a label at its own size, however far the waypoint is: the size changes only as much as
                        // it did between the two real frames (and not when it is another text, such as with the distance).
                        float k = 1f;
                        float[] eo = other.entityRect;
                        float kw = (eo[j * 4 + 2] - eo[j * 4]) / (er[i * 4 + 2] - er[i * 4]);
                        float kh = (eo[j * 4 + 3] - eo[j * 4 + 1]) / (er[i * 4 + 3] - er[i * 4 + 1]);
                        if (kw > 0.8f && kw < 1.25f && Math.abs(kw - kh) < 0.03f) k = 1f + (kw - 1f) * f;
                        if (Math.abs(1f / k - 1f) < 0.04f) k = 1f; // the shader keeps the sampling scale at 1 here: the same rule
                        rx0 = dcu + (sx0 - scu) * k;
                        rx1 = dcu + (sx1 - scu) * k;
                        ry0 = dcv + (sy0 - scv) * k;
                        ry1 = dcv + (sy1 - scv) * k;
                    }
                    ub.putVec4(x0, y0, z0, su);
                    ub.putVec4(x1, y1, z1, sv);
                    // A lyric line: w 10 marks it (no turn is that large), a waypoint label 11; its last vec4
                    // is its rectangle in the source, where the old text is (reproject.fsh lyricAt).
                    ub.putVec4(mx, my, mz, lyric ? (label ? 11f : 10f) : rot);
                    ub.putVec4(rx0, ry0, rx1, ry1);
                    if (lyric) {
                        ub.putVec4(sx0, sy0, sx1, sy1);
                    } else {
                        // w: its parts in partsOut (first * 256 + count), 0 when it moves as a whole (0.25: and is no mob).
                        int parts = partsOut != null ? putParts(partsOut, partsUsed, src, i, other, j, f,
                                wholeMotion.translation(ox + mx, oy + my, oz + mz).rotateY(-rot).translate(-ox, -oy, -oz)) : 0;
                        ub.putVec4(ox, oy, oz, parts > 0 ? partsUsed * 256f + parts : src.entityLiving[i] ? 0f : 0.25f);
                        // Row 7 w: something without parts is next to it, or in front of it.
                        if (parts > 0 && besideItem(src, i)) {
                            for (int k = 0; k < parts; k++) partsOut[(partsUsed + k) * 32 + 31] = 1f;
                        }
                        partsUsed += parts;
                    }
                }
                n++;
            }
        }
        if (ub != null) {
            for (int i = n; i < FrameSlot.MAX_ENTITIES; i++) {
                ub.putVec4(0f, 0f, 0f, 0f).putVec4(-1f, -1f, -1f, 0f).putVec4(0f, 0f, 0f, 0f).putVec4(2f, 2f, -1f, -1f)
                        .putVec4(0f, 0f, 0f, 0f);
            }
        }
        return n;
    }

    /** Whether an entity is behind the camera with all of its model, both in its own real frame and in the generated one. */
    private boolean allBehind(FrameSlot src, int i, double dx, double dy, double dz, Matrix4f srcViewProj, Matrix4f dstViewProj) {
        float x = (float) (src.entityPos[i * 3] - src.pos.x), y = (float) (src.entityPos[i * 3 + 1] - src.pos.y), z = (float) (src.entityPos[i * 3 + 2] - src.pos.z);
        // As far as it reaches from its position, whichever way it is turned, and its whole step (and some more).
        float[] box = src.entityBox, parts = src.partBounds;
        float rx = Math.max(Math.abs(box[i * 6]), Math.abs(box[i * 6 + 3])), ry = Math.max(Math.abs(box[i * 6 + 1]), Math.abs(box[i * 6 + 4]));
        float rz = Math.max(Math.abs(box[i * 6 + 2]), Math.abs(box[i * 6 + 5]));
        if (src.partCount[i] > 0) {
            rx = Math.max(rx, Math.max(Math.abs(parts[i * 6] - x), Math.abs(parts[i * 6 + 3] - x)));
            ry = Math.max(ry, Math.max(Math.abs(parts[i * 6 + 1] - y), Math.abs(parts[i * 6 + 4] - y)));
            rz = Math.max(rz, Math.max(Math.abs(parts[i * 6 + 2] - z), Math.abs(parts[i * 6 + 5] - z)));
        }
        float reach = (float) (Math.sqrt(rx * rx + ry * ry + rz * rz) + Math.sqrt(dx * dx + dy * dy + dz * dz)) + 0.5f;
        return srcViewProj.transform(entCs.set(x, y, z, 1f)).w < -reach && dstViewProj.transform(entCd.set(x, y, z, 1f)).w < -reach;
    }

    /**
     * Whether a mob that stands still is redrawn like one that moves: near, and while the camera moves. What a shader pack
     * blurs around it (depth of field) stayed with the scenery otherwise, and came off the mob.
     */
    private static boolean redrawnAtRest(FrameSlot src, FrameSlot other, int i) {
        // (From between both cameras: the same answer for both frames.)
        double x = src.entityPos[i * 3] - (src.pos.x + other.pos.x) * 0.5;
        double y = src.entityPos[i * 3 + 1] - (src.pos.y + other.pos.y) * 0.5;
        double z = src.entityPos[i * 3 + 2] - (src.pos.z + other.pos.z) * 0.5;
        double mx = src.pos.x - other.pos.x, my = src.pos.y - other.pos.y, mz = src.pos.z - other.pos.z;
        return x * x + y * y + z * z < 16.0 * 16.0 && mx * mx + my * my + mz * mz > 1.0e-8;
    }

    /** A mob that stands still, for putEntities: only its box, with 4 in place of the turn. */
    private static void putResting(Std140Builder ub, FrameSlot src, int i) {
        float ox = (float) (src.entityPos[i * 3] - src.pos.x);
        float oy = (float) (src.entityPos[i * 3 + 1] - src.pos.y);
        float oz = (float) (src.entityPos[i * 3 + 2] - src.pos.z);
        float[] box = src.entityBox, parts = src.partBounds;
        float x0 = ox + box[i * 6], y0 = oy + box[i * 6 + 1], z0 = oz + box[i * 6 + 2];
        float x1 = ox + box[i * 6 + 3], y1 = oy + box[i * 6 + 4], z1 = oz + box[i * 6 + 5];
        if (src.partCount[i] > 0) { // (else there are no bounds of its parts)
            x0 = Math.min(x0, parts[i * 6]);
            y0 = Math.min(y0, parts[i * 6 + 1]);
            z0 = Math.min(z0, parts[i * 6 + 2]);
            x1 = Math.max(x1, parts[i * 6 + 3]);
            y1 = Math.max(y1, parts[i * 6 + 4]);
            z1 = Math.max(z1, parts[i * 6 + 5]);
        }
        ub.putVec4(x0, y0, z0, 0f).putVec4(x1, y1, z1, 0f);
        ub.putVec4(0f, 0f, 0f, 4f).putVec4(2f, 2f, -1f, -1f).putVec4(0f, 0f, 0f, 0f);
    }

    /** Whether entity i of src, one without model parts (a dropped item), is at one that has them, or in front of it. */
    private static boolean besideMob(FrameSlot src, int i) {
        if (src.partCount[i] > 0 || !src.hasTerrainDepth || !VFrameGen.config().entityRotation) return false;
        for (int k = 0; k < src.entityCount; k++) {
            if (src.partCount[k] > 0 && touches(src, i, k)) return true;
        }
        return false;
    }

    /** Whether something without model parts is at entity k of src, which has them, or in front of it. */
    private static boolean besideItem(FrameSlot src, int k) {
        if (!src.hasTerrainDepth) return false;
        for (int i = 0; i < src.entityCount; i++) {
            if (src.partCount[i] == 0 && src.entityIds[i] >= 0 && touches(src, i, k)) return true;
        }
        return false;
    }

    /**
     * Whether the box of entity i meets that of entity k (or that of its model, which can reach past it), or is in front
     * of it as the camera sees them. Both as the spheres around the boxes, so rather too often than not.
     */
    private static boolean touches(FrameSlot src, int i, int k) {
        double at2 = 0, mob2 = 0, dot = 0, apart2 = 0, atSize2 = 0, mobSize2 = 0;
        for (int axis = 0; axis < 3; axis++) {
            double camera = axis == 0 ? src.pos.x : axis == 1 ? src.pos.y : src.pos.z;
            // Relative to the camera, as the model's box is.
            double at = src.entityPos[i * 3 + axis] - camera, mob = src.entityPos[k * 3 + axis] - camera;
            double lo = Math.min(mob + src.entityBox[k * 6 + axis], src.partBounds[k * 6 + axis]);
            double hi = Math.max(mob + src.entityBox[k * 6 + 3 + axis], src.partBounds[k * 6 + 3 + axis]);
            double atLo = at + src.entityBox[i * 6 + axis], atHi = at + src.entityBox[i * 6 + 3 + axis];
            double a = (atLo + atHi) * 0.5, m = (lo + hi) * 0.5;
            at2 += a * a;
            mob2 += m * m;
            dot += a * m;
            apart2 += (a - m) * (a - m);
            atSize2 += (atHi - atLo) * (atHi - atLo) * 0.25;
            mobSize2 += (hi - lo) * (hi - lo) * 0.25;
        }
        double at = Math.sqrt(at2), mob = Math.sqrt(mob2), atSize = Math.sqrt(atSize2), mobSize = Math.sqrt(mobSize2);
        if (apart2 <= (atSize + mobSize) * (atSize + mobSize)) return true;
        if (at > mob) return false; // behind it
        if (at <= atSize || mob <= mobSize) return true; // the camera is in one of them
        return Math.acos(Math.clamp(dot / (at * mob), -1.0, 1.0)) <= Math.asin(atSize / at) + Math.asin(mobSize / mob);
    }

    /**
     * The model parts drawn this frame (EntityParts), given to the entities of c they were drawn for: an
     * entity's model is drawn at the same position captureEntities took for it (both lerped with the
     * frame's partial tick). Parts of models drawn for anything else (not in the list) are dropped.
     */
    private void takeParts(FrameSlot c) {
        int used = 0;
        for (int i = 0; i < c.entityCount; i++) {
            c.partStart[i] = used;
            c.partCount[i] = 0;
            double x = c.entityPos[i * 3], y = c.entityPos[i * 3 + 1], z = c.entityPos[i * 3 + 2];
            int start = used;
            int n = EntityParts.of(x, y, z, partsOf);
            if (used + n > FrameSlot.MAX_PARTS) n = 0; // not all of it fits: the entity moves as a whole
            for (int m = 0; m < n; m++) {
                int k = partsOf[m];
                System.arraycopy(EntityParts.pose, k * 16, c.partPose, used * 16, 16);
                System.arraycopy(EntityParts.box, k * 6, c.partBox, used * 6, 6);
                c.partKey[used] = EntityParts.key[k];
                used++;
            }
            c.partCount[i] = used - start;
            // The box around them all (a little padding), relative to the camera like their poses.
            float[] pb = c.partBounds;
            for (int k = 0; k < 6; k++) pb[i * 6 + k] = k < 3 ? Float.MAX_VALUE : -Float.MAX_VALUE;
            for (int k = start; k < used; k++) {
                partPose.set(c.partPose, k * 16);
                for (int v = 0; v < 8; v++) {
                    partPose.transformPosition(partCorner.set(c.partBox[k * 6 + ((v & 1) == 0 ? 0 : 3)],
                            c.partBox[k * 6 + ((v & 2) == 0 ? 1 : 4)], c.partBox[k * 6 + ((v & 4) == 0 ? 2 : 5)]));
                    pb[i * 6] = Math.min(pb[i * 6], partCorner.x - 0.05f);
                    pb[i * 6 + 1] = Math.min(pb[i * 6 + 1], partCorner.y - 0.05f);
                    pb[i * 6 + 2] = Math.min(pb[i * 6 + 2], partCorner.z - 0.05f);
                    pb[i * 6 + 3] = Math.max(pb[i * 6 + 3], partCorner.x + 0.05f);
                    pb[i * 6 + 4] = Math.max(pb[i * 6 + 4], partCorner.y + 0.05f);
                    pb[i * 6 + 5] = Math.max(pb[i * 6 + 5], partCorner.z + 0.05f);
                }
            }
        }
        EntityParts.reset();
    }

    /** Where putEntities writes the parts of the source it is given (8 vec4 per part), and how many it wrote. */
    private float[] partsOut;
    private final Matrix4f partPose = new Matrix4f();
    private final org.joml.Vector3f partCorner = new org.joml.Vector3f();
    /** Where each part of the first source is in partsA (-1: not there), while the second is written. */
    private final int[] partSlotA = new int[FrameSlot.MAX_PARTS];
    /** Per part of the entity putParts is at: the same part in the other real frame (-1: not drawn there). */
    private final int[] partMatch = new int[FrameSlot.MAX_PARTS];
    /** The parts of the entity takeParts is at (one less than fits: putEntities writes first * 256 + count). */
    private final int[] partsOf = new int[Math.min(255, FrameSlot.MAX_PARTS)];
    private int partsUsed;
    private final float[] partsA = new float[FrameSlot.MAX_PARTS * 32], partsB = new float[FrameSlot.MAX_PARTS * 32];
    private final Matrix4f pSrc = new Matrix4f(), pOther = new Matrix4f(), pInv = new Matrix4f(), pRel = new Matrix4f(), pOut = new Matrix4f();
    private final org.joml.Quaternionf pRot = new org.joml.Quaternionf(), pNone = new org.joml.Quaternionf();
    private final org.joml.Vector3f pPivot = new org.joml.Vector3f(), pMoved = new org.joml.Vector3f();
    private final org.joml.Vector4f pRow = new org.joml.Vector4f();

    /**
     * Entity i of src (j of other): each part of its model, as 8 vec4 at part index first of out. Rows 0-2
     * map a point (relative to src's camera) into the part's box, scaled to -1..1 (a little padding); rows
     * 3-5 move a point of the part to where it is at the output frame, a fraction f of the way to other;
     * then the moved part's rectangle on the output screen (uv) and its centre's screen motion, source to
     * output (uv): the warp starts a search there, or a limb that swung away from the body is never found.
     * The motion: the part's pivot moves in a straight line and the part turns about it (slerp), so a leg
     * swings about its hip instead of sliding. A part only one of the frames has (an eye, hidden while the mob blinks)
     * moves with the part it is on. When the other frame has none of them (the game does not draw a mob that is off the
     * screen, so after a quick turn only one frame has it), they all move by whole, the entity's own motion up to
     * the output frame. Returns the parts written.
     */
    private int putParts(float[] out, int first, FrameSlot src, int i, FrameSlot other, int j, float f, Matrix4f whole) {
        int n = src.partCount[i];
        if (n == 0 || first + n > FrameSlot.MAX_PARTS) return 0;
        boolean matched = matchParts(src, i, other, j);
        float cx = (float) (other.pos.x - src.pos.x), cy = (float) (other.pos.y - src.pos.y), cz = (float) (other.pos.z - src.pos.z);
        int written = 0;
        for (int k = 0; k < n; k++) {
            int ps = src.partStart[i] + k, po = partMatch[k];
            pSrc.set(src.partPose, ps * 16);
            if (!(Math.abs(pSrc.determinant3x3()) >= 1.0e-12f)) continue; // flat: nothing of it was drawn
            pSrc.invert(pInv);
            int pm = ps; // the part whose motion it takes
            if (po < 0 && matched) {
                float[] own = src.partBox;
                pSrc.transformPosition((own[ps * 6] + own[ps * 6 + 3]) * 0.5f, (own[ps * 6 + 1] + own[ps * 6 + 4]) * 0.5f,
                        (own[ps * 6 + 2] + own[ps * 6 + 5]) * 0.5f, partCorner);
                pm = carrier(src, i, partCorner);
                if (pm < 0) continue;
                po = partMatch[pm - src.partStart[i]];
                pSrc.set(src.partPose, pm * 16);
            }
            if (!matched) {
                pOut.set(whole);
            } else {
                // The other frame's pose, moved into src's camera-relative space.
                pOther.set(other.partPose, po * 16);
                pOther.m30(pOther.m30() + cx).m31(pOther.m31() + cy).m32(pOther.m32() + cz);
                // The whole step src -> other, a rigid motion (any mirroring in both poses cancels out). Without the sizes: a
                // part that is squashed on the way (an eyelid) does not turn.
                unscaled(pOther, pRel).mul(unscaled(pSrc, pOut).transpose3x3());
                pRel.getNormalizedRotation(pRot);
                pSrc.getTranslation(pPivot);
                pOther.getTranslation(pMoved);
                pSrc.set(src.partPose, ps * 16);
                pNone.identity().slerp(pRot, f, pRot);
                // Out = translate(pivot + f * (moved - pivot)) * rotate(rot^f) * translate(-pivot).
                pOut.translation(pPivot.x + f * (pMoved.x - pPivot.x), pPivot.y + f * (pMoved.y - pPivot.y), pPivot.z + f * (pMoved.z - pPivot.z))
                        .rotate(pRot).translate(-pPivot.x, -pPivot.y, -pPivot.z);
            }
            float[] b = src.partBox;
            // (More of it, and a leg takes along what touches it. In blocks, whatever size the mob is drawn at, a baby or a
            // slime: the shader takes it off again to know where the part's own sides are.)
            float pad = 0.02f;
            float hx = (b[ps * 6 + 3] - b[ps * 6]) * 0.5f + pad / Math.max(pSrc.getColumn(0, pRow).length(), 1.0e-6f);
            float hy = (b[ps * 6 + 4] - b[ps * 6 + 1]) * 0.5f + pad / Math.max(pSrc.getColumn(1, pRow).length(), 1.0e-6f);
            float hz = (b[ps * 6 + 5] - b[ps * 6 + 2]) * 0.5f + pad / Math.max(pSrc.getColumn(2, pRow).length(), 1.0e-6f);
            float mx = (b[ps * 6 + 3] + b[ps * 6]) * 0.5f, my = (b[ps * 6 + 4] + b[ps * 6 + 1]) * 0.5f, mz = (b[ps * 6 + 5] + b[ps * 6 + 2]) * 0.5f;
            pInv.translateLocal(-mx, -my, -mz).scaleLocal(1f / hx, 1f / hy, 1f / hz);
            int slot = first + written++, o = slot * 32;
            for (int r = 0; r < 3; r++) {
                pInv.getRow(r, pRow);
                out[o + r * 4] = pRow.x; out[o + r * 4 + 1] = pRow.y; out[o + r * 4 + 2] = pRow.z; out[o + r * 4 + 3] = pRow.w;
                pOut.getRow(r, pRow);
                out[o + 12 + r * 4] = pRow.x; out[o + 12 + r * 4 + 1] = pRow.y; out[o + 12 + r * 4 + 2] = pRow.z; out[o + 12 + r * 4 + 3] = pRow.w;
            }
            // Screen: the box's corners, posed in src, moved, on the output screen; the centre's motion.
            float ux0 = 2f, uy0 = 2f, ux1 = -1f, uy1 = -1f, su = 0f, sv = 0f;
            boolean front = true;
            for (int c = 0; c < 9 && front; c++) {
                float lx = c == 8 ? mx : (c & 1) == 0 ? b[ps * 6] : b[ps * 6 + 3];
                float ly = c == 8 ? my : (c & 2) == 0 ? b[ps * 6 + 1] : b[ps * 6 + 4];
                float lz = c == 8 ? mz : (c & 4) == 0 ? b[ps * 6 + 2] : b[ps * 6 + 5];
                pSrc.transformPosition(lx, ly, lz, pPivot);
                pOut.transformPosition(pPivot, pMoved);
                org.joml.Vector4f cd = entDstViewProj.transform(entCorner.set(pMoved.x, pMoved.y, pMoved.z, 1f));
                if (cd.w <= 1.0e-4f) { front = false; break; }
                float u = cd.x / cd.w * 0.5f + 0.5f, v = cd.y / cd.w * 0.5f + 0.5f;
                if (c < 8) {
                    ux0 = Math.min(ux0, u); uy0 = Math.min(uy0, v); ux1 = Math.max(ux1, u); uy1 = Math.max(uy1, v);
                } else {
                    org.joml.Vector4f cs = entSrcViewProj.transform(entCs.set(pPivot.x, pPivot.y, pPivot.z, 1f));
                    if (cs.w <= 1.0e-4f) { front = false; break; }
                    su = u - (cs.x / cs.w * 0.5f + 0.5f);
                    sv = v - (cs.y / cs.w * 0.5f + 0.5f);
                }
            }
            if (!front) { ux0 = uy0 = 2f; ux1 = uy1 = -1f; su = sv = 0f; }
            out[o + 24] = ux0; out[o + 25] = uy0; out[o + 26] = ux1; out[o + 27] = uy1;
            out[o + 28] = su; out[o + 29] = sv; out[o + 30] = 0f; out[o + 31] = 0f;
            // Row 7 z: the same part in the other real frame's list, counted from 1 (0: not there).
            if (out == partsA) {
                partSlotA[ps] = slot;
            } else if (partMatch[k] >= 0 && partSlotA[partMatch[k]] >= 0) {
                int twin = partSlotA[partMatch[k]];
                out[o + 30] = twin + 1;
                partsA[twin * 32 + 30] = slot + 1;
            }
        }
        return written;
    }

    /**
     * Finds the parts of entity i of src in other, where it is entity j, into partMatch: the same cube, and of those drawn
     * more than once the same time in order. False: none of them is there.
     */
    private boolean matchParts(FrameSlot src, int i, FrameSlot other, int j) {
        boolean any = false;
        for (int k = 0; k < src.partCount[i]; k++) {
            int key = src.partKey[src.partStart[i] + k], before = 0;
            for (int m = 0; m < k; m++) if (src.partKey[src.partStart[i] + m] == key) before++;
            partMatch[k] = -1;
            for (int m = other.partStart[j]; m < other.partStart[j] + other.partCount[j]; m++) {
                if (other.partKey[m] != key || before-- > 0) continue;
                // (Squashed flat in either frame, its pose says nothing about how it turned.)
                if (solid(src.partPose, src.partStart[i] + k) && solid(other.partPose, m)) {
                    partMatch[k] = m;
                    any = true;
                }
                break;
            }
        }
        return any;
    }

    /** Whether every part of entity i of src is where it is in other, as entity j (also when either was not drawn there). */
    private static boolean partsStill(FrameSlot src, int i, FrameSlot other, int j) {
        int n = src.partCount[i];
        if (n == 0 || other.partCount[j] == 0 || !VFrameGen.config().entityRotation) return true;
        if (other.partCount[j] != n) return false;
        float cx = (float) (other.pos.x - src.pos.x), cy = (float) (other.pos.y - src.pos.y), cz = (float) (other.pos.z - src.pos.z);
        for (int k = 0; k < n; k++) {
            int a = (src.partStart[i] + k) * 16, b = (other.partStart[j] + k) * 16;
            for (int m = 0; m < 15; m++) {
                float camera = m == 12 ? cx : m == 13 ? cy : m == 14 ? cz : 0f;
                if (Math.abs(other.partPose[b + m] + camera - src.partPose[a + m]) > 1.0e-3f) return false;
            }
        }
        return true;
    }

    /** Whether a pose has all three of its directions: a part scaled to nothing along one is not drawn. */
    private static boolean solid(float[] pose, int part) {
        for (int c = 0; c < 3; c++) {
            float x = pose[part * 16 + c * 4], y = pose[part * 16 + c * 4 + 1], z = pose[part * 16 + c * 4 + 2];
            if (!(x * x + y * y + z * z > 1.0e-8f)) return false;
        }
        return true;
    }

    /** m without its position and its sizes: only how it is turned (and mirrored). */
    private static Matrix4f unscaled(Matrix4f m, Matrix4f out) {
        float x = (float) Math.sqrt(m.m00() * m.m00() + m.m01() * m.m01() + m.m02() * m.m02());
        float y = (float) Math.sqrt(m.m10() * m.m10() + m.m11() * m.m11() + m.m12() * m.m12());
        float z = (float) Math.sqrt(m.m20() * m.m20() + m.m21() * m.m21() + m.m22() * m.m22());
        return out.set(m).setTranslation(0f, 0f, 0f).scale(1f / x, 1f / y, 1f / z);
    }

    /** The part of entity i of src, of those the other frame has as well (partMatch), that a point is on or nearest to. */
    private int carrier(FrameSlot src, int i, org.joml.Vector3f at) {
        int best = -1;
        float nearest = Float.MAX_VALUE;
        for (int k = 0; k < src.partCount[i]; k++) {
            if (partMatch[k] < 0) continue;
            int p = src.partStart[i] + k;
            float[] b = src.partBox;
            // In the part's own space, but in blocks: how far outside its box (below 0: how deep in it).
            carrierPose.set(src.partPose, p * 16);
            float sx = carrierPose.getScale(pMoved).x, sy = pMoved.y, sz = pMoved.z;
            if (!(Math.abs(carrierPose.determinant3x3()) >= 1.0e-12f)) continue;
            carrierPose.invert().transformPosition(at, pMoved);
            float dx = Math.max(b[p * 6] - pMoved.x, pMoved.x - b[p * 6 + 3]) * sx;
            float dy = Math.max(b[p * 6 + 1] - pMoved.y, pMoved.y - b[p * 6 + 4]) * sy;
            float dz = Math.max(b[p * 6 + 2] - pMoved.z, pMoved.z - b[p * 6 + 5]) * sz;
            float d = Math.max(dx, Math.max(dy, dz));
            if (d < nearest || best < 0) {
                nearest = d;
                best = p;
            }
        }
        return best;
    }

    private final Matrix4f carrierPose = new Matrix4f(), wholeMotion = new Matrix4f();

    // Scratch for putEntities (render thread only), so it allocates nothing per frame.
    private final Matrix4f entSrcViewProj = new Matrix4f(), entDstViewProj = new Matrix4f();
    private final org.joml.Vector4f entCs = new org.joml.Vector4f(), entCd = new org.joml.Vector4f(), entCorner = new org.joml.Vector4f();

    private static int indexOf(FrameSlot s, int id) {
        for (int i = 0; i < s.entityCount; i++) if (s.entityIds[i] == id) return i;
        return -1;
    }

    // Reused every frame: the nearest entities so far, kept sorted by distance.
    private final net.minecraft.world.entity.Entity[] nearEntities = new net.minecraft.world.entity.Entity[FrameSlot.MAX_ENTITIES];
    private final double[] nearDist = new double[FrameSlot.MAX_ENTITIES];
    private final float[] nearTick = new float[FrameSlot.MAX_ENTITIES];

    private static final double ENTITY_SIDE_PAD = 0.3;

    /** The four side pads of an entity (west, north, east, south) found while it stood at this hitbox. */
    private static final class PadCache {
        net.minecraft.world.phys.AABB box;
        long tick;
        final double[] pads = new double[4];
    }

    private final java.util.HashMap<Integer, PadCache> padCache = new java.util.HashMap<>();
    // (Weak: this must not keep a world in memory after you leave it.)
    private java.lang.ref.WeakReference<net.minecraft.world.level.Level> padCacheLevel = new java.lang.ref.WeakReference<>(null);
    /** A cached pad is looked up again after this many game ticks (a block placed next to a mob that stands still). */
    private static final long PAD_CACHE_TICKS = 10;

    /**
     * The side pads (see sidePad) of an entity. Looking them up asks the level for the blocks around the
     * entity, four times, for every nearby mob on every real frame: that was about half a millisecond a
     * frame with a few dozen mobs around. A mob that has not moved keeps the result for half a second.
     */
    private double[] sidePads(Minecraft mc, net.minecraft.world.entity.Entity e, net.minecraft.world.phys.AABB world) {
        if (padCacheLevel.get() != mc.level || padCache.size() > 1024) {
            padCache.clear();
            padCacheLevel = new java.lang.ref.WeakReference<>(mc.level);
        }
        long now = mc.level.getGameTime();
        PadCache c = padCache.computeIfAbsent(e.getId(), k -> new PadCache());
        if (c.box == null || !c.box.equals(world) || now - c.tick >= PAD_CACHE_TICKS || now < c.tick) {
            c.pads[0] = sidePad(mc, e, world, 0, -1);
            c.pads[1] = sidePad(mc, e, world, 2, -1);
            c.pads[2] = sidePad(mc, e, world, 0, 1);
            c.pads[3] = sidePad(mc, e, world, 2, 1);
            c.box = world;
            c.tick = now;
        }
        return c.pads;
    }

    /**
     * How far an entity's box may reach past its hitbox on one side (axis 0 = x, 2 = z; dir -1 or
     * 1): ENTITY_SIDE_PAD, or less when a block is nearer, stopping just short of its face.
     */
    private static double sidePad(Minecraft mc, net.minecraft.world.entity.Entity e,
            net.minecraft.world.phys.AABB hb, int axis, int dir) {
        double edge = axis == 0 ? (dir > 0 ? hb.maxX : hb.minX) : (dir > 0 ? hb.maxZ : hb.minZ);
        double lo = dir > 0 ? edge : edge - ENTITY_SIDE_PAD, hi = dir > 0 ? edge + ENTITY_SIDE_PAD : edge;
        net.minecraft.world.phys.AABB slab = axis == 0
                ? new net.minecraft.world.phys.AABB(lo, hb.minY + 0.02, hb.minZ, hi, hb.maxY, hb.maxZ)
                : new net.minecraft.world.phys.AABB(hb.minX, hb.minY + 0.02, lo, hb.maxX, hb.maxY, hi);
        double pad = ENTITY_SIDE_PAD;
        for (net.minecraft.world.phys.shapes.VoxelShape shape : mc.level.getBlockCollisions(e, slab)) {
            for (net.minecraft.world.phys.AABB b : shape.toAabbs()) {
                if (!b.intersects(slab)) continue;
                double face = axis == 0 ? (dir > 0 ? b.minX - edge : edge - b.maxX)
                        : (dir > 0 ? b.minZ - edge : edge - b.maxZ);
                pad = Math.min(pad, face - 0.02);
            }
        }
        return Math.max(pad, -0.05); // slightly inside the hitbox when it touches the block
    }

    /**
     * Third person: the name tag over the head is also drawn see-through (no depth), so the lock mask cannot
     * find its pixels by depth. Pin the exact rectangle of its plate instead (NameTags: the corners of the
     * draw itself, projected here), grown by 2 px. Empty (no rectangle) when it was not drawn or is not in front.
     */
    private void ownTagRect(FrameSlot c) {
        float[] r = c.ownTag;
        r[0] = r[1] = r[2] = r[3] = 0f;
        if (!c.ownTagPending) return;
        float[] k = new float[12];
        if (!NameTags.find(c.ownTagAt[0], c.ownTagAt[2], k)) return;
        float xMin = Float.MAX_VALUE, yMin = Float.MAX_VALUE, xMax = -Float.MAX_VALUE, yMax = -Float.MAX_VALUE;
        Vector4f q = new Vector4f();
        for (int i = 0; i < 4; i++) {
            q.set(k[i * 3], k[i * 3 + 1], k[i * 3 + 2], 1f);
            c.viewRot.transform(q);
            c.proj.transform(q);
            if (q.w <= 1.0e-4f) return;
            float nx = q.x / q.w * 0.5f + 0.5f, ny = q.y / q.w * 0.5f + 0.5f;
            xMin = Math.min(xMin, nx); xMax = Math.max(xMax, nx);
            yMin = Math.min(yMin, ny); yMax = Math.max(yMax, ny);
        }
        float mx = 2f / width, my = 2f / height;
        r[0] = Math.max(0f, xMin - mx); r[1] = Math.max(0f, yMin - my);
        r[2] = Math.min(1f, xMax + mx); r[3] = Math.min(1f, yMax + my);
    }

    /** Whether another (visible) entity's hitbox touches the wide box around the camera entity. */
    private static boolean otherEntityNear(Minecraft mc, net.minecraft.world.entity.Entity self, net.minecraft.world.phys.AABB hit,
                                           double px, double py, double pz, double pad, double top) {
        net.minecraft.world.phys.AABB box = hit.move(self.getX(), self.getY(), self.getZ())
                .inflate(pad, 0, pad).expandTowards(0, top, 0);
        for (net.minecraft.world.entity.Entity o : mc.level.entitiesForRendering()) {
            if (o == self || o.isInvisible() || o.isSpectator()) continue;
            if (o.getBoundingBox().intersects(box)) return true;
        }
        return false;
    }

    /**
     * First-person Model draws the player's body in first person. It moves with the camera (and the
     * mod shifts it with the view), not like a mob, and warping it as world or as an entity shook its
     * limbs: so its pixels are kept like the held item's (lockmask.fsh finds them in this box).
     */
    private void captureOwnBody(FrameSlot c, Minecraft mc, boolean firstPerson) {
        c.ownBody = false;
        c.ownTagPending = false;
        net.minecraft.world.entity.Entity e = mc.getCameraEntity();
        if ((firstPerson && !Compat.ownBodyDrawn()) || e == null || mc.level == null) return;
        if (!frameOwnBodyDrawn) return;
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(!mc.level.tickRateManager().isEntityFrozen(e));
        double px = net.minecraft.util.Mth.lerp(pt, e.xo, e.getX()) - c.pos.x;
        double py = net.minecraft.util.Mth.lerp(pt, e.yo, e.getY()) - c.pos.y;
        double pz = net.minecraft.util.Mth.lerp(pt, e.zo, e.getZ()) - c.pos.z;
        net.minecraft.world.phys.AABB hit = e.getBoundingBox().move(-e.getX(), -e.getY(), -e.getZ());
        // Wide: the mod moves the body back as the player looks down, and arms swing out.
        // Third person: the vanilla model hugs its hitbox; its name tag floats up to about a block
        // above the head. Only the pixels drawn there are locked (lockmask.fsh ownAt), not blocks.
        double pad = firstPerson ? OWN_BODY_PAD : 1.6;
        double top = firstPerson ? 0.3 : 1.2;
        if (!firstPerson && VFrameGen.config().thirdPersonSmartLockBox && otherEntityNear(mc, e, hit, px, py, pz, pad, top)) {
            pad = 0.5; // another mob or player is in the wide box: only the player's own, tight one
            top = 1.0;
        }
        // The water silhouette (lockmask.fsh bodyBehind) keeps the narrow body, however wide the search box is.
        c.ownShrink = (float) (0.45 + pad - (firstPerson ? pad : OWN_BODY_PAD));
        c.ownBox[0] = (float) (px + hit.minX - pad);
        // Not below the feet: a translucent floor (glass, ice) would be locked with the body.
        c.ownBox[1] = (float) (py + hit.minY + 0.02);
        c.ownBox[2] = (float) (pz + hit.minZ - pad);
        c.ownBox[3] = (float) (px + hit.maxX + pad);
        c.ownBox[4] = (float) (py + hit.maxY + top);
        c.ownBox[5] = (float) (pz + hit.maxZ + pad);
        c.ownWaterY = fluidSurface(mc.level, px + c.pos.x, py + c.pos.y, pz + c.pos.z) - (float) c.pos.y;
        c.ownBody = true;
        if (!firstPerson) {
            c.ownTagAt[0] = (float) px;
            c.ownTagAt[1] = 0f;
            c.ownTagAt[2] = (float) pz;
            c.ownTagPending = true;
        }
    }

    /** Height of the water (or lava) surface the body stands in, or far below the world if none. */
    private static float fluidSurface(net.minecraft.world.level.Level level, double x, double y, double z) {
        var pos = net.minecraft.core.BlockPos.containing(x, y, z);
        float surface = -1.0e6f;
        // Up from the feet to above the head.
        for (int i = 0; i < 3; i++, pos = pos.above()) {
            var fluid = level.getFluidState(pos);
            if (!fluid.isEmpty()) surface = pos.getY() + fluid.getHeight(level, pos);
        }
        return surface;
    }

    /**
     * The camera is so close to the surface of water that this cuts through the picture: part of it is seen from below, part
     * from above. What is behind the water can not be told there, and it came out as bright and black patches of sky.
     */
    private static boolean cutByWater(FrameSlot c) {
        if (c.level == null) return false;
        double surface = fluidSurface(c.level, c.pos.x, c.pos.y - 1.0, c.pos.z);
        return Math.abs(surface - c.pos.y) < 0.15;
    }

    private static final double OWN_BODY_PAD = 0.8;

    /** Own-body pixels are found by depth before and after entities: needs that depth. */
    private static boolean ownBodyLock(FrameSlot s) {
        return s.ownBody && s.hasTerrainDepth && s.hasFullDepth;
    }

    /** The entities near the camera this frame, nearest first (FrameSlot.MAX_ENTITIES at most). */
    private void captureEntities(FrameSlot c, boolean firstPerson) {
        c.entityCount = c.bitCount = 0;
        java.util.Arrays.fill(c.partCount, 0);
        Minecraft mc = Minecraft.getInstance();
        captureOwnBody(c, mc, firstPerson);
        // Only interpolation uses them (low latency has no next frame to take motion from).
        if (mc.level == null || !interpolated()) return;
        var ticks = mc.level.tickRateManager();
        var delta = mc.getDeltaTracker();
        net.minecraft.world.entity.Entity camera = mc.getCameraEntity();
        int n = 0;
        // Kangetsu Lyrics' lines take the last slots, so the nearest mobs are still the ones listed.
        int lyricLines = overlays(c);
        // Xaero's waypoint labels (HUD at the waypoint's place on screen) are handled the same way.
        int labels = VFrameGen.config().xaeroWaypointMotion && XaeroWaypoints.loaded()
                ? waypointLabels(c, Math.min(XaeroWaypoints.MAX_LABELS, FrameSlot.MAX_ENTITIES - lyricLines)) : 0;
        int cap = FrameSlot.MAX_ENTITIES - lyricLines - labels;
        for (net.minecraft.world.entity.Entity e : mc.level.entitiesForRendering()) {
            if (e == camera && firstPerson) continue;
            // The partial tick its renderer uses (frozen entities stay put during /tick freeze).
            float pt = delta.getGameTimeDeltaPartialTick(!ticks.isEntityFrozen(e));
            double x = net.minecraft.util.Mth.lerp(pt, e.xo, e.getX()) - c.pos.x;
            double y = net.minecraft.util.Mth.lerp(pt, e.yo, e.getY()) - c.pos.y;
            double z = net.minecraft.util.Mth.lerp(pt, e.zo, e.getZ()) - c.pos.z;
            double d2 = x * x + y * y + z * z;
            if (d2 > 96.0 * 96.0) continue;
            if (n == cap && d2 >= nearDist[n - 1]) continue;
            int k = n < cap ? n++ : n - 1;
            while (k > 0 && nearDist[k - 1] > d2) {
                nearDist[k] = nearDist[k - 1];
                nearEntities[k] = nearEntities[k - 1];
                nearTick[k] = nearTick[k - 1];
                k--;
            }
            nearDist[k] = d2;
            nearEntities[k] = e;
            nearTick[k] = pt;
        }
        for (int k = 0; k < n; k++) {
            net.minecraft.world.entity.Entity e = nearEntities[k];
            nearEntities[k] = null;
            float pt = nearTick[k];
            double px = net.minecraft.util.Mth.lerp(pt, e.xo, e.getX());
            double py = net.minecraft.util.Mth.lerp(pt, e.yo, e.getY());
            double pz = net.minecraft.util.Mth.lerp(pt, e.zo, e.getZ());
            // The box around the entity's position, padded: models (and model mods such as
            // Fresh Animations) reach past the hitbox. Not below its feet, and on each side only up
            // to the nearest block there: the floor it walks on and walls next to it would move with
            // it (flicker).
            net.minecraft.world.phys.AABB world = e.getBoundingBox();
            net.minecraft.world.phys.AABB hit = world.move(-e.getX(), -e.getY(), -e.getZ());
            double[] pads = sidePads(mc, e, world);
            net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(
                    hit.minX - pads[0], hit.minY + 0.02, hit.minZ - pads[1],
                    // (A dropped item floats up and down over a hitbox half as tall as it is.)
                    hit.maxX + pads[2], hit.maxY + (e instanceof net.minecraft.world.entity.item.ItemEntity ? 0.6 : 0.35), hit.maxZ + pads[3]);
            int i = c.entityCount++;
            c.entityIds[i] = e.getId();
            c.entityPos[i * 3] = px;
            c.entityPos[i * 3 + 1] = py;
            c.entityPos[i * 3 + 2] = pz;
            c.entityBox[i * 6] = (float) box.minX;
            c.entityBox[i * 6 + 1] = (float) box.minY;
            c.entityBox[i * 6 + 2] = (float) box.minZ;
            c.entityBox[i * 6 + 3] = (float) box.maxX;
            c.entityBox[i * 6 + 4] = (float) box.maxY;
            c.entityBox[i * 6 + 5] = (float) box.maxZ;
            // Per tick to per second, at the tick rate (frozen: no motion).
            float tps = ticks.isEntityFrozen(e) ? 0f : ticks.tickrate();
            c.entityVel[i * 3] = (float) ((e.getX() - e.xo) * tps);
            c.entityVel[i * 3 + 1] = (float) ((e.getY() - e.yo) * tps);
            c.entityVel[i * 3 + 2] = (float) ((e.getZ() - e.zo) * tps);
            c.entityLiving[i] = e instanceof net.minecraft.world.entity.LivingEntity;
            // The body's rotation as drawn (living entities turn their body; others their whole model).
            c.entityYaw[i] = e instanceof net.minecraft.world.entity.LivingEntity le
                    ? net.minecraft.util.Mth.rotLerp(pt, le.yBodyRotO, le.yBodyRot)
                    : net.minecraft.util.Mth.rotLerp(pt, e.yRotO, e.getYRot());
        }
        takeParts(c);
        if (c.bitKey.length < ParticleQuads.count) {
            c.bitKey = new int[Math.min(ParticleQuads.count * 2, ParticleQuads.MAX)];
            c.bitData = new float[c.bitKey.length * 8];
        }
        c.bitCount = ParticleQuads.count;
        System.arraycopy(ParticleQuads.key, 0, c.bitKey, 0, c.bitCount);
        System.arraycopy(ParticleQuads.data, 0, c.bitData, 0, c.bitCount * 8);
        for (int k = 0; k < lyricLines; k++) {
            int i = c.entityCount++;
            c.entityIds[i] = lyricIds[k];
            double px = lyricPos[k * 3], py = lyricPos[k * 3 + 1], pz = lyricPos[k * 3 + 2];
            c.entityPos[i * 3] = px; // world position, like a mob's
            c.entityPos[i * 3 + 1] = py;
            c.entityPos[i * 3 + 2] = pz;
            float hw = lyricHalf[k * 2], hh = lyricHalf[k * 2 + 1];
            c.entityBox[i * 6] = -hw;
            c.entityBox[i * 6 + 1] = -hh;
            c.entityBox[i * 6 + 2] = -hw;
            c.entityBox[i * 6 + 3] = hw;
            c.entityBox[i * 6 + 4] = hh;
            c.entityBox[i * 6 + 5] = hw;
            c.entityVel[i * 3] = 0f; // only used by motion blur
            c.entityVel[i * 3 + 1] = 0f;
            c.entityVel[i * 3 + 2] = 0f;
            c.entityYaw[i] = 0f;
        }
        for (int k = 0; k < labels; k++) {
            int i = c.entityCount++;
            c.entityIds[i] = labelIds[k];
            c.entityPos[i * 3] = labelPos[k * 3];
            c.entityPos[i * 3 + 1] = labelPos[k * 3 + 1];
            c.entityPos[i * 3 + 2] = labelPos[k * 3 + 2];
            // Only the anchor matters: the label's rectangle comes from Xaero's own draw (captureFinal).
            float hw = 0.02f, hh = 0.02f;
            c.entityBox[i * 6] = -hw;
            c.entityBox[i * 6 + 1] = -hh;
            c.entityBox[i * 6 + 2] = -hw;
            c.entityBox[i * 6 + 3] = hw;
            c.entityBox[i * 6 + 4] = hh;
            c.entityBox[i * 6 + 5] = hw;
            c.entityKey[i] = labelKey[k];
            c.entityVel[i * 3] = 0f;
            c.entityVel[i * 3 + 1] = 0f;
            c.entityVel[i * 3 + 2] = 0f;
            c.entityYaw[i] = 0f;
        }
    }

    /**
     * Xaero's in-world waypoint labels in front of the camera, nearest first: id (below the lyric
     * lines' range), world position and box. A label has a fixed size on screen, so its box is the
     * label's size at the waypoint's distance (half a label as wide and tall, in GUI units).
     */
    private int waypointLabels(FrameSlot c, int max) {
        if (max <= 0) return 0;
        java.util.List<XaeroWaypoints.Spot> all = XaeroWaypoints.positions();
        if (all.isEmpty()) return 0;
        float focalPx = c.projPlain.m11() * height * 0.5f;
        if (!(focalPx > 1f)) return 0;
        float gs = Math.max(c.guiScale, 1);
        net.minecraft.client.gui.Font font = Minecraft.getInstance().font;
        org.joml.Vector3f v = new org.joml.Vector3f();
        double[] best = new double[max];
        int n = 0;
        for (XaeroWaypoints.Spot w : all) {
            double wx = w.x() + 0.5, wy = w.y() + 1.0, wz = w.z() + 0.5;
            v.set((float) (wx - c.pos.x), (float) (wy - c.pos.y), (float) (wz - c.pos.z));
            c.viewRot.transformDirection(v);
            float depth = -v.z;
            if (depth < 1f || depth > 3000f) continue;
            // Roughly on screen (a label has its own size: some margin).
            float u = v.x / depth * focalPx / (width * 0.5f), vv = v.y / depth * focalPx / (height * 0.5f);
            if (Math.abs(u) > 1.4f || Math.abs(vv) > 1.4f) continue;
            double dist = v.lengthSquared();
            int at = n;
            while (at > 0 && best[at - 1] > dist) at--;
            if (at >= max) continue;
            int last = Math.min(n, max - 1);
            for (int k = last; k > at; k--) {
                best[k] = best[k - 1];
                for (int q = 0; q < 3; q++) labelPos[k * 3 + q] = labelPos[(k - 1) * 3 + q];
                labelHalf[k * 2] = labelHalf[(k - 1) * 2];
                labelHalf[k * 2 + 1] = labelHalf[(k - 1) * 2 + 1];
                labelKey[k] = labelKey[k - 1];
            }
            best[at] = dist;
            // Who this is: the waypoint's own block position (before the box is moved to the label's middle).
            labelKey[at] = ((long) w.x() & 0x3ffffffL) << 38 | ((long) w.z() & 0x3ffffffL) << 12 | ((long) w.y() & 0xfffL);
            labelPos[at * 3] = wx;
            labelPos[at * 3 + 1] = wy;
            labelPos[at * 3 + 2] = wz;
            // Xaero draws a label at a size that follows the distance like a world object does (measured at
            // GUI scale 3: an icon about 116 GUI units across at 1 block, the name at 4.6 per font unit
            // of width, the whole label about 131 tall), so its box has the same size in the world at
            // any distance, with some margin (the shader works with camera-facing rectangles of this size).
            float widthUnits = Math.max(116f, 4.6f * font.width(w.name()));
            labelHalf[at * 2] = widthUnits * 0.5f * gs / focalPx + 0.1f;
            labelHalf[at * 2 + 1] = 131f * 0.5f * gs / focalPx + 0.1f;
            // The icon is drawn above the waypoint's own place on screen: the box's middle is the label's
            // middle (about 35 GUI units up at 1 block), or the top of the icon is left outside it.
            labelPos[at * 3 + 1] += 35f * gs / focalPx;
            if (n < max) n++;
        }
        for (int k = 0; k < n; k++) {
            // The same waypoint keeps its id across frames; different waypoints never share one (a
            // table, not a hash: the ids are matched between the two real frames).
            long key = labelKey[k];
            Integer id = labelIdTable.get(key);
            if (id == null) {
                // The table is only a memory of who has which id: the ids themselves count down for good
                // (never reused, so a retained frame's id can't match another waypoint), below the
                // lyric lines' range.
                if (labelIdTable.size() >= 4096) labelIdTable.clear();
                id = nextLabelId--;
                if (nextLabelId > -0x40000001) nextLabelId = -0x40000001; // (wrapped around)
                labelIdTable.put(key, id);
            }
            labelIds[k] = id;
        }
        return n;
    }

    // Scratch for Xaero's waypoint labels (render thread only).
    private final java.util.HashMap<Long, Integer> labelIdTable = new java.util.HashMap<>();
    private int nextLabelId = -0x40000001;
    private final int[] labelIds = new int[XaeroWaypoints.MAX_LABELS];
    private final long[] labelKey = new long[XaeroWaypoints.MAX_LABELS];
    private final double[] labelPos = new double[XaeroWaypoints.MAX_LABELS * 3];
    private final float[] labelHalf = new float[XaeroWaypoints.MAX_LABELS * 2];

    // Scratch for the overlays that mods hand in through the shared overlay API (render thread only).
    private final int[] lyricIds = new int[VFrameGenOverlays.MAX];
    private final double[] lyricPos = new double[VFrameGenOverlays.MAX * 3];
    private final float[] lyricHalf = new float[VFrameGenOverlays.MAX * 2];
    private final java.util.HashMap<Long, Integer> overlayIdTable = new java.util.HashMap<>();
    private int nextOverlayId = -1;
    private int overlayCount;

    /**
     * Overlays of the shared API (and Kangetsu's lyric lines, which use it): ids below zero, above
     * the waypoint labels' range. The same key keeps its id across frames.
     */
    private int overlays(FrameSlot c) {
        overlayCount = 0;
        VFrameGenOverlays.loadEntrypoints();
        VFrameGenOverlays.collectAll((key, x, y, z, hw, hh) -> {
            if (overlayCount >= VFrameGenOverlays.MAX || !(hw > 0f) || !(hh > 0f)
                    || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return false;
            Integer id = overlayIdTable.get(key);
            if (id == null) {
                if (overlayIdTable.size() >= 4096) overlayIdTable.clear();
                id = nextOverlayId--;
                if (nextOverlayId < -0x3fffffff) nextOverlayId = -1; // (wrapped around)
                overlayIdTable.put(key, id);
            }
            // Same limits Kangetsu's boxes already keep.
            hw = Math.min(hw, 6f);
            hh = Math.min(hh, 3f);
            int k = overlayCount++;
            lyricIds[k] = id;
            lyricPos[k * 3] = x;
            lyricPos[k * 3 + 1] = y;
            lyricPos[k * 3 + 2] = z;
            lyricHalf[k * 2] = hw;
            lyricHalf[k * 2 + 1] = hh;
            return true;
        }, VFrameGen.config().overlayApiMotion);
        return overlayCount;
    }

    private GpuQueryPool startGpuTimer(GpuDevice device, CommandEncoder encoder) {
        readGpuTimers();
        if (gpuTimersUnsupported || gpuTimers.size() >= 8) return null;
        try {
            GpuQueryPool pool = device.createTimestampQueryPool(2);
            try {
                encoder.writeTimestamp(pool, 0);
            } catch (RuntimeException e) {
                pool.close();
                throw e;
            }
            gpuTimers.add(pool);
            return pool;
        } catch (RuntimeException e) {
            gpuTimersUnsupported = true;
            VFrameGen.LOGGER.info("GPU timestamps unavailable: {}", e.toString());
            return null;
        }
    }

    private void readGpuTimers() {
        while (!gpuTimers.isEmpty()) {
            GpuQueryPool pool = gpuTimers.peek();
            OptionalLong t0 = pool.getValue(0);
            OptionalLong t1 = pool.getValue(1);
            if (t0.isEmpty() || t1.isEmpty()) return;
            gpuTimers.poll();
            pool.close();
            long pass = Math.max(0, t1.getAsLong() - t0.getAsLong());
            gpuPassNs += pass;
            gpuPassCount++;
            if (gpuPassStale > 0) gpuPassStale--; // measured before invalidate(): the old workload
            else {
                costSampleNs = System.nanoTime();
                long sample = Math.min(pass, COST_SAMPLE_MAX_NS); // raw pass stays in the stats
                gpuPassAvgNs = gpuPassAvgNs <= 0 ? sample : gpuPassAvgNs + (sample - gpuPassAvgNs) * 0.05;
            }
        }
    }










    /** Mark the held item's pixels in slot c, once, for every generated frame that uses it. */
    private void buildMask(FrameSlot c) {
        GpuDevice device = RenderSystem.getDevice();
        boolean shaderPack = Compat.shaderPackActive();
        boolean zeroToOne = device.getDeviceInfo().isZZeroToOne();
        boolean handBuffer = c.hasHand && !shaderPack;
        boolean nearLock = !handBuffer && c.firstPerson;
        boolean reversedZ = ndcDepthAt(c.proj, 1.0f) > ndcDepthAt(c.proj, 100.0f);
        CommandEncoder encoder = device.createCommandEncoder();
        float reach = shaderPack && nearLock ? Math.max(4f, height * PACK_REACH) : 0f;
        int tile = Math.max(MASK_TILE, 2 * (int) Math.ceil(reach));
        // (Without a shader pack they are found by the picture from before the hand.)
        c.glows = nearLock && shaderPack || handBuffer && frameWorldDepthCaptured && c.noHandView != null ? HeldGlow.count : 0;
        boolean tiles = handBuffer || nearLock || ownBodyLock(c);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            Std140Builder mask = Std140Builder.onStack(stack, MASK_UBO_SIZE)
                    .putVec4(handBuffer ? 1f : 0f, nearLock ? 1f : 0f, lockedDepth(c, zeroToOne), ownBodyLock(c) ? 1f : 0f)
                    .putVec4(reversedZ ? 1f : 0f, c.hasHand && Compat.aetheriumShadersActive() ? 1f : 0f, 1f / width, 1f / height)
                    .putMat4f(new Matrix4f(c.proj).mul(c.viewRot).invert())
                    .putVec4(c.ownBox[0], c.ownBox[1], c.ownBox[2], zeroToOne ? 1f : 0f)
                    .putVec4(c.ownBox[3], c.ownBox[4], c.ownBox[5], c.ownWaterY)
                    .putVec4(c.ownTag[0], c.ownTag[1], c.ownTag[2], c.ownTag[3])
                    .putVec4(c.ownShrink, reach, tiles ? tile : 0f, c.glows);
            float[] quads = HeldGlow.QUADS;
            float minX = 1f, minY = 1f, maxX = 0f, maxY = 0f;
            for (int i = 0; i < c.glows * 8; i += 2) {
                minX = Math.min(minX, quads[i]);
                minY = Math.min(minY, quads[i + 1]);
                maxX = Math.max(maxX, quads[i]);
                maxY = Math.max(maxY, quads[i + 1]);
            }
            mask.putVec4(minX, minY, maxX, maxY);
            for (int i = 0; i < HeldGlow.MAX * 8; i += 4) mask.putVec4(quads[i], quads[i + 1], quads[i + 2], quads[i + 3]);
            encoder.writeToBuffer(maskUbo.slice(), mask.get());
        }
        if (maskPipeline == null) {
            maskPipeline = maskPipeline(false);
            maskTilePipeline = maskPipeline(true);
        }
        int tilesX = Math.ceilDiv(width, tile), tilesY = Math.ceilDiv(height, tile);
        if (maskTiles == null || maskTiles.getWidth(0) != tilesX || maskTiles.getHeight(0) != tilesY) {
            closeMaskTiles();
            maskTiles = device.createTexture("VFrameGen hand tiles", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM, tilesX, tilesY, 1, 1);
            maskTilesView = device.createTextureView(maskTiles);
        }
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        if (tiles) maskPass(encoder, c, true, nearest);
        maskPass(encoder, c, false, nearest);
    }

    /** Side of a tile of the hand mask, in pixels: at least this, and twice the shader pack's reach. */
    private static final int MASK_TILE = 32;
    private RenderPipeline maskTilePipeline;
    private GpuTexture maskTiles;
    private GpuTextureView maskTilesView;

    private void closeMaskTiles() {
        if (maskTilesView != null) maskTilesView.close();
        if (maskTiles != null) maskTiles.close();
        maskTilesView = null;
        maskTiles = null;
    }

    private static RenderPipeline maskPipeline(boolean tiles) {
        BindGroupLayout.Builder layout = BindGroupLayout.builder();
        for (String tex : new String[]{"Depth", "HandDepth", "Terrain", "FullDepth"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
        if (!tiles) for (String tex : new String[]{"Tiles", "World", "NoHand"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
        RenderPipeline.Builder builder = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, tiles ? "pipeline/lockmask_tiles" : "pipeline/lockmask"))
                .withVertexShader("core/screentriangle")
                .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/lockmask"))
                .withBindGroupLayout(layout.withUniform("MaskParams", UniformType.UNIFORM_BUFFER).build())
                .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
        if (tiles) builder.withShaderDefine("TILES");
        return builder.build();
    }

    /** tiles: where the held item or the own body is near at all, first, in maskTiles; then the mask itself. */
    private void maskPass(CommandEncoder encoder, FrameSlot c, boolean tiles, GpuSampler nearest) {
        GpuTextureView to = tiles ? maskTilesView : c.maskView;
        try (RenderPass pass = encoder.createRenderPass(() -> tiles ? "VFrameGen hand tiles" : "VFrameGen hand mask", Passes.color(to), to, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(tiles ? maskTilePipeline : maskPipeline, pass.activeSubpass()));
            if (!tiles) {
                pass.setUniform("Tiles", maskTilesView, nearest);
                pass.setUniform("World", c.worldView, nearest);
                pass.setUniform("NoHand", c.noHandView != null ? c.noHandView : c.worldView, nearest);
            }
            pass.setUniform("Depth", c.depthView, nearest);
            pass.setUniform("HandDepth", c.handDepthView, nearest);
            pass.setUniform("Terrain", c.terrainDepthView, nearest);
            // With Aetherium the body is drawn before the depth from before translucents is taken.
            pass.setUniform("FullDepth", frameOpaqueDepthCaptured && !Compat.aetheriumShadersActive() && c.fullDepthView != null ? c.fullDepthView : c.depthView, nearest);
            pass.setUniform("MaskParams", maskUbo);
            pass.draw(3, 1, 0, 0);
        }
    }

    private RenderPipeline dimPipeline;
    private boolean dimFailed;

    /**
     * Adds to slot c's mask how much dark see-through parts of the GUI darken the world (guidim.fsh), so that in
     * generated frames the world moves under them. Without it they stay still with what is behind them, as before.
     */
    private void markDimmed(FrameSlot c) {
        if (dimFailed) return;
        try {
            if (dimPipeline == null) {
                BindGroupLayout.Builder layout = BindGroupLayout.builder();
                for (String tex : new String[]{"World", "Final", "PrevWorld", "PrevFinal"}) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
                dimPipeline = RenderPipeline.builder()
                        .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/guidim"))
                        .withVertexShader("core/screentriangle")
                        .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/guidim"))
                        .withBindGroupLayout(layout.build())
                        .withColorTargetState(new ColorTargetState(Optional.of(BlendFunction.ADDITIVE), ColorTargetState.WRITE_BLUE))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .build();
            }
            // The real frame before this one, if it is still there.
            FrameSlot before = held != null && held != c ? held : shown != null && shown != c ? shown : c;
            if (!before.valid || !before.hasFinal) before = c;
            GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "VFrameGen GUI darkening",
                    Passes.color(c.maskView), c.maskView, Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(dimPipeline, pass.activeSubpass()));
                pass.setUniform("World", c.worldView, nearest);
                pass.setUniform("Final", c.finalView, nearest);
                pass.setUniform("PrevWorld", before.worldView, nearest);
                pass.setUniform("PrevFinal", before.finalView, nearest);
                pass.draw(3, 1, 0, 0);
            }
        } catch (RuntimeException | LinkageError e) {
            dimFailed = true;
            VFrameGen.LOGGER.warn("Could not find see-through parts of the GUI; what is behind them stays still in generated frames", e);
        }
    }

    private RenderPipeline fixedMaskPipeline;
    private GpuBuffer fixedMaskUbo;

    private RenderPipeline mapLayerPipeline;
    private GpuBuffer mapLayerUbo;
    private boolean mapLayerFailed;

    /**
     * Copies Xaero's minimap picture, with nothing of the rest of the HUD over it, and marks where something is
     * drawn over it (minimaplayer.fsh), so generated frames can turn the map alone. Without it (an older Xaero, a
     * failure) the whole box is turned as before.
     */
    private void captureMapLayer(FrameSlot c) {
        if (mapLayerFailed) return;
        try {
            GpuTexture pip = XaeroMinimapLayer.texture();
            GpuTextureView pipView = XaeroMinimapLayer.view();
            if (pip == null || pipView == null) return;
            float[] m = c.minimap;
            int gs = c.guiScale;
            int w = pip.getWidth(0), h = pip.getHeight(0);
            // The picture is the rectangle's size at the GUI scale, drawn 1:1; anything else is not what this reads.
            if (gs <= 0 || w != Math.round((m[2] - m[0]) * gs) || h != Math.round((m[3] - m[1]) * gs)) return;
            if (!c.ensureMapLayer(w, h)) return;
            GpuDevice device = RenderSystem.getDevice();
            CommandEncoder encoder = device.createCommandEncoder();
            if (mapLayerUbo == null) {
                mapLayerUbo = device.createBuffer(() -> "VFrameGen minimap picture uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 32);
            }
            float left = m[0] * gs, bottom = height - m[3] * gs;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                encoder.writeToBuffer(mapLayerUbo.slice(), Std140Builder.onStack(stack, 32)
                        .putVec4(left, bottom, width, height).putVec4(w, h, 0.04f, 0f).get());
            }
            if (mapLayerPipeline == null) {
                mapLayerPipeline = RenderPipeline.builder()
                        .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/minimaplayer"))
                        .withVertexShader("core/screentriangle")
                        .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/minimaplayer"))
                        .withBindGroupLayout(BindGroupLayout.builder()
                                .withUniform("Pip", UniformType.COMBINED_IMAGE_SAMPLER)
                                .withUniform("Final", UniformType.COMBINED_IMAGE_SAMPLER)
                                .withUniform("World", UniformType.COMBINED_IMAGE_SAMPLER)
                                .withUniform("LayerParams", UniformType.UNIFORM_BUFFER)
                                .build())
                        .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                        .build();
            }
            GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen minimap picture", Passes.color(c.mapLayerView), c.mapLayerView, Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(mapLayerPipeline, pass.activeSubpass()));
                pass.setUniform("Pip", pipView, nearest);
                pass.setUniform("Final", c.finalView, nearest);
                pass.setUniform("World", c.worldView, nearest);
                pass.setUniform("LayerParams", mapLayerUbo);
                pass.draw(3, 1, 0, 0);
            }
            c.mapRect[0] = left;
            c.mapRect[1] = bottom;
            c.mapRect[2] = w;
            c.mapRect[3] = h;
            c.hasMapLayer = true;
        } catch (RuntimeException | LinkageError e) {
            mapLayerFailed = true;
            VFrameGen.LOGGER.warn("Could not read Xaero's minimap picture; the minimap is turned with what is drawn over it", e);
        }
    }

    /**
     * Mark slot c's GUI pixels (r) and GUI-or-held-item pixels (g), once per real frame, so the
     * motion blur on every shown frame reads one texel per tap instead of comparing two full
     * images and the hand mask each time.
     */
    private void buildFixedMask(FrameSlot c) {
        GpuDevice device = RenderSystem.getDevice();
        boolean handBuffer = c.hasHand && !Compat.shaderPackActive();
        boolean nearLock = (!handBuffer && c.firstPerson) || ownBodyLock(c);
        CommandEncoder encoder = device.createCommandEncoder();
        if (fixedMaskUbo == null) {
            fixedMaskUbo = device.createBuffer(() -> "VFrameGen GUI mask uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 16);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            encoder.writeToBuffer(fixedMaskUbo.slice(), Std140Builder.onStack(stack, 16)
                    .putVec4(VFrameGen.config().guiDiffThreshold, handBuffer ? 1f : 0f, nearLock ? 1f : 0f, 0f).get());
        }
        if (fixedMaskPipeline == null) {
            fixedMaskPipeline = RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/guimask"))
                    .withVertexShader("core/screentriangle")
                    .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/guimask"))
                    .withBindGroupLayout(BindGroupLayout.builder()
                            .withUniform("World", UniformType.COMBINED_IMAGE_SAMPLER)
                            .withUniform("Final", UniformType.COMBINED_IMAGE_SAMPLER)
                            .withUniform("Mask", UniformType.COMBINED_IMAGE_SAMPLER)
                            .withUniform("GuiMaskParams", UniformType.UNIFORM_BUFFER)
                            .build())
                    .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                    .build();
        }
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass = encoder.createRenderPass(() -> "VFrameGen GUI mask", Passes.color(c.fixedMaskView), c.fixedMaskView, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(fixedMaskPipeline, pass.activeSubpass()));
            pass.setUniform("World", c.worldView, nearest);
            pass.setUniform("Final", c.finalView, nearest);
            pass.setUniform("Mask", c.maskView, nearest);
            pass.setUniform("GuiMaskParams", fixedMaskUbo);
            pass.draw(3, 1, 0, 0);
        }
        c.fixedMaskValid = true;
    }

    /** A source's matrices; positions are relative to that source's camera. */
    private static void putSource(Std140Builder ub, FrameSlot s, Matrix4f dstViewProjRot, Vector3d dstPos) {
        Matrix4f viewProjRot = new Matrix4f(s.proj).mul(s.viewRot);
        Matrix4f invViewProj = new Matrix4f(viewProjRot).invert();
        Matrix4f dstViewProj = new Matrix4f(dstViewProjRot).translate(
                (float) (s.pos.x - dstPos.x), (float) (s.pos.y - dstPos.y), (float) (s.pos.z - dstPos.z));
        ub.putMat4f(invViewProj).putMat4f(dstViewProj).putMat4f(viewProjRot);
    }

    private void putFlags(Std140Builder ub, FrameSlot s, boolean shaderPack, boolean useDepth, boolean zeroToOne) {
        // A shader pack draws the held item itself, so vanilla's hand buffers mean nothing with one on.
        boolean handBuffer = s.hasHand && !shaderPack;
        // Needs the depth buffer, not depth reprojection: also on in rotation-only mode.
        boolean nearLock = (!handBuffer && s.firstPerson) || ownBodyLock(s);
        ub.putVec4(handBuffer ? 1f : 0f, nearLock ? 1f : 0f, lockedDepth(s, zeroToOne), useDepth ? 1f : 0f);
    }

    private static void bindSource(RenderPass pass, String id, FrameSlot s, GpuTextureView mask, boolean layer, GpuSampler linear, GpuSampler nearest) {
        pass.setUniform("World" + id, s.worldView, linear);
        pass.setUniform("Depth" + id, layer ? s.layerDepthView : s.depthView, nearest);
        pass.setUniform("Mask" + id, mask, nearest);
        pass.setUniform("NoHand" + id, layer ? s.layerView : s.noHandView, linear);
        pass.setUniform("Final" + id, s.finalView, nearest);
        pass.setUniform("Terrain" + id, s.terrainDepthView, nearest);
    }

    /**
     * The depth from which on something is the held item. Iris squeezes the item's depth to 1/8 around the middle
     * (HandRenderer.DEPTH): 0.4375 to 0.5625, which the world only gets to within about 11 cm of the camera. A distance
     * alone (LOCKED_DISTANCE) also caught a wall the player looks along: at the side of the screen that is nearer than
     * 0.2 blocks, and it stood still there, cut off along a line, until the next real frame.
     */
    private float lockedDepth(FrameSlot s, boolean zeroToOne) {
        if (!Compat.irisShadersActive()) return depthAt(s.proj, LOCKED_DISTANCE, zeroToOne);
        return ndcDepthAt(s.proj, 1.0f) > ndcDepthAt(s.proj, 100.0f) ? 0.4374f : 0.5626f;
    }

    /** Depth-buffer value at distance d in front of the camera, for projection proj. */
    private float depthAt(Matrix4f proj, float d, boolean zeroToOne) {
        float ndc = ndcDepthAt(proj, d);
        return zeroToOne ? ndc : ndc * 0.5f + 0.5f;
    }

    private float ndcDepthAt(Matrix4f proj, float distance) {
        proj.transform(v4.set(0f, 0f, -distance, 1f));
        return v4.z / v4.w;
    }

    private static void lerp(Matrix4f a, Matrix4f b, float t, Matrix4f out) {
        out.set(
                a.m00() + (b.m00() - a.m00()) * t, a.m01() + (b.m01() - a.m01()) * t, a.m02() + (b.m02() - a.m02()) * t, a.m03() + (b.m03() - a.m03()) * t,
                a.m10() + (b.m10() - a.m10()) * t, a.m11() + (b.m11() - a.m11()) * t, a.m12() + (b.m12() - a.m12()) * t, a.m13() + (b.m13() - a.m13()) * t,
                a.m20() + (b.m20() - a.m20()) * t, a.m21() + (b.m21() - a.m21()) * t, a.m22() + (b.m22() - a.m22()) * t, a.m23() + (b.m23() - a.m23()) * t,
                a.m30() + (b.m30() - a.m30()) * t, a.m31() + (b.m31() - a.m31()) * t, a.m32() + (b.m32() - a.m32()) * t, a.m33() + (b.m33() - a.m33()) * t);
    }

    /**
     * Whether this draw reads the minimap pictures of its sources (XaeroMinimapLayer): both have one, and the
     * draw has the texture slots for them (on OpenGL with those GlStateManagerMixin adds).
     * The LOWRES pass does not draw the GUI.
     */
    private static boolean mapLayersFit(int variant, FrameSlot a, FrameSlot b, boolean flowTex) {
        if (variant == 1 || !a.hasMapLayer || (b != null && !b.hasMapLayer)) return false;
        int slots = (b != null ? TextureSlots.GENERATED_FRAME : TextureSlots.GENERATED_FRAME / 2) + (flowTex ? 2 : 0)
                + (variant == 2 ? 1 : 0) + (b != null ? 2 : 1);
        return TextureSlots.room() >= slots;
    }

    /** Position relative to s's camera -> clip space of other (optical flow: where depth puts a pixel there). */
    private static Matrix4f otherViewProj(FrameSlot s, FrameSlot other) {
        return new Matrix4f(other.proj).mul(other.viewRot).translate(
                (float) (s.pos.x - other.pos.x), (float) (s.pos.y - other.pos.y), (float) (s.pos.z - other.pos.z));
    }

    private OpticalFlow.Pair flow;

    /** Shader optical flow where there is no optical flow hardware. */
    private static boolean useShaderFlow() {
        return !OpticalFlow.available();
    }

    /** The optical flow measured between real frames a and b, from whichever path measures it, or null. */
    private static OpticalFlow.Pair flowFor(FrameSlot a, FrameSlot b) {
        return useShaderFlow() ? ShaderFlow.forPair(a.noHand, b.noHand) : OpticalFlow.forPair(a.noHand, b.noHand);
    }
    private RenderPipeline pipeline(GpuFormat format, boolean interpolate, int variant, int step, boolean flowTex, boolean mapLayer, boolean smooth, boolean memory, boolean layers, boolean near, boolean flat, boolean light) {
        // Finding any mod's world-anchored HUD is a lot of shader code: only in the pipelines that use it.
        boolean autoHud = interpolate && step != MARK_STEP && step != BIT_MARK_STEP && step != LABEL_STEP && step != LIGHT_STEP && !heldStep(step) && VFrameGen.config().autoHudMotion;
        // The same for lines of lyrics and waypoint labels: only with a mod that has them.
        boolean lines = interpolate && step != MARK_STEP && step != BIT_MARK_STEP && step != LABEL_STEP && step != LIGHT_STEP && !heldStep(step)
                && (KangetsuCompat.loaded() || XaeroWaypoints.loaded() || VFrameGenOverlays.hasThirdParty());
        boolean mobs = mobsDrawn && step != LAYER_STEP && step != FILL_STEP && step != LABEL_STEP && step != LIGHT_STEP && !heldStep(step) && variant != 2;
        boolean drawn = interpolate && mobsDrawn && (step == LAYER_STEP || step == FILL_STEP);
        boolean below = belowReady && (step == LAYER_STEP || step == FILL_STEP);
        boolean knownBits = interpolate && bitsDrawn > 0 && (step == LAYER_STEP || step == FILL_STEP || (mobs && (step == 1 || step == 2)));
        String key = format.name() + (interpolate ? "_interpolate" : "") + (autoHud ? "_autohud" : "") + (lines ? "_lines" : "") + (flowTex ? "_flow" : "") + (mapLayer ? "_map" : "") + (smooth ? "_smooth" : "") + (memory ? "_memory" : "") + (near ? "_near" : "") + (flat ? "_flat" : "") + (light ? "_light" : "") + (knownBits ? "_bits" : "") + (drawn ? "_drawn" : "") + (below ? "_below" : "") + (step == LIGHT_STEP ? "_lighttiles" : step == HELD_STEP ? "_heldedge" : step == HELD_TAKE_STEP ? "_heldtake" : step == BIT_STEP ? "_particles" : step == BIT_RING_STEP ? "_particlerings" : step == BIT_MARK_STEP ? "_particlemarks" : step == MOB_STEP ? "_mob" : step == EDGE_STEP ? "_mobedge" : step == MARK_STEP ? "_mobmarks" : step == LABEL_STEP ? "_labelmarks" : mobs ? "_mobs" : "") + (step == LAYER_STEP ? "_layer" : step == FILL_STEP ? "_layerfill" : layers ? "_layers" : "") + (step == 1 ? "_first" : step == 2 ? "_second" : "") + (variant == 1 ? "_lowres" : variant == 2 ? "_composite" : "");
        return pipelines.computeIfAbsent(key, k -> {
            BindGroupLayout.Builder layout = BindGroupLayout.builder();
            for (String id : interpolate ? new String[]{"A", "B"} : new String[]{"A"}) {
                for (String tex : new String[]{"World", "Depth", "Mask", "NoHand", "Final", "Terrain"}) {
                    layout.withUniform(tex + id, UniformType.COMBINED_IMAGE_SAMPLER);
                }
            }
            if (interpolate && flowTex) {
                layout.withUniform("FlowA", UniformType.COMBINED_IMAGE_SAMPLER);
                layout.withUniform("FlowB", UniformType.COMBINED_IMAGE_SAMPLER);
            }
            if (variant == 2) layout.withUniform("Upscaled", UniformType.COMBINED_IMAGE_SAMPLER);
            if (mapLayer) {
                layout.withUniform("PicA", UniformType.COMBINED_IMAGE_SAMPLER);
                if (interpolate) layout.withUniform("PicB", UniformType.COMBINED_IMAGE_SAMPLER);
            }
            if (memory) layout.withUniform("Memory", UniformType.COMBINED_IMAGE_SAMPLER);
            if (near) layout.withUniform("Near", UniformType.COMBINED_IMAGE_SAMPLER);
            if (heldStep(step)) {
                layout.withUniform("HeldTiles", UniformType.COMBINED_IMAGE_SAMPLER);
                layout.withUniform("HeldDepth", UniformType.COMBINED_IMAGE_SAMPLER);
            }
            if (light) layout.withUniform("Light", UniformType.COMBINED_IMAGE_SAMPLER);
            if (flat && step != FILL_STEP) layout.withUniform("Map", UniformType.COMBINED_IMAGE_SAMPLER);
            if (drawn) layout.withUniform("Drawn", UniformType.COMBINED_IMAGE_SAMPLER);
            if (below) layout.withUniform("Below", UniformType.COMBINED_IMAGE_SAMPLER);
            layout.withUniform("FrameGen", UniformType.UNIFORM_BUFFER);
            for (String u : PARTS_UNIFORMS) layout.withUniform(u, UniformType.UNIFORM_BUFFER);
            if (bitStep(step)) layout.withUniform("Bits", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_FLOAT);
            RenderPipeline.Builder builder = RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/reproject_" + k.toLowerCase(Locale.ROOT)))
                    .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/reproject"))
                    .withBindGroupLayout(layout.build())
                    .withColorTargetState(heldStep(step) ? new ColorTargetState(Optional.of(step == HELD_STEP ? BlendFunction.ADDITIVE : TAKE_SHARE), ColorTargetState.WRITE_COLOR)
                            : step == LAYER_STEP || step == FILL_STEP || step == EDGE_STEP || step == BIT_RING_STEP
                            ? new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA), ColorTargetState.WRITE_COLOR)
                            // (The marks go where the mask has the held item; the rest of it stays.)
                            : new ColorTargetState(Optional.empty(), step == MARK_STEP || step == BIT_MARK_STEP ? ColorTargetState.WRITE_RED
                                    : step == LABEL_STEP ? ColorTargetState.WRITE_ALPHA : ColorTargetState.WRITE_ALL))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
            if (step == MOB_STEP || step == EDGE_STEP) {
                builder.withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/mobparts")).withCull(false).withShaderDefine("MOB");
                if (step == EDGE_STEP) builder.withShaderDefine("MOBEDGE");
            }
            else if (bitStep(step)) {
                builder.withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/particles")).withCull(false)
                        .withShaderDefine(step == BIT_MARK_STEP ? "BITMARKS" : "BITS");
                if (step == BIT_RING_STEP) builder.withShaderDefine("BITRING");
            }
            else if (heldStep(step)) {
                builder.withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/heldtiles")).withCull(false).withShaderDefine("HELDEDGE");
                if (step == HELD_TAKE_STEP) builder.withShaderDefine("HELDTAKE");
            }
            else if (step == MARK_STEP) builder.withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/mobparts")).withCull(false).withShaderDefine("MOBMARKS");
            else if (step == LABEL_STEP) builder.withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/worldtriangle")).withShaderDefine("LABELMARKS");
            else if (mobs && step != 0) builder.withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/worldtriangle"));
            else builder.withVertexShader("core/screentriangle");
            if (mobs) builder.withShaderDefine("MOBS");
            if (drawn) builder.withShaderDefine("DRAWN");
            if (below) builder.withShaderDefine("BELOW");
            if (knownBits) builder.withShaderDefine("KNOWNBITS");
            if (step == LAYER_STEP || step == FILL_STEP) builder.withShaderDefine("LAYER");
            else if (layers) builder.withShaderDefine("LAYERS");
            if (step == FILL_STEP) builder.withShaderDefine("FILL");
            if (interpolate) builder.withShaderDefine("INTERPOLATE");
            if (autoHud) builder.withShaderDefine("AUTOHUD");
            if (lines) builder.withShaderDefine("LINES");
            if (interpolate && flowTex) builder.withShaderDefine("FLOWTEX");
            if (mapLayer) builder.withShaderDefine("MAPLAYER");
            if (smooth) builder.withShaderDefine("SMOOTHEDGES");
            if (memory) builder.withShaderDefine("MEMORY");
            if (near) builder.withShaderDefine("NEARTILES");
            if (light) builder.withShaderDefine("LIGHT");
            if (step == LIGHT_STEP) builder.withShaderDefine("LIGHTTILES");
            // (The LAYER draw is the flat pieces alone then, and the one after it does all the rest.)
            if (flat) builder.withShaderDefine(step == FILL_STEP ? "WHOLE" : "SIMPLE");
            if (step == 1) builder.withShaderDefine("FIRST");
            // (The biggest of them: an OpenGL driver gets it ready in a lot less time this way, all of it a stutter at the first start.)
            if (step == 2 && "OpenGL".equalsIgnoreCase(backendName())) builder.withShaderDefine("ONECALL");
            // The triangle is drawn at the near end (0): in front of the marked pixels (1), not of the others (0).
            // (LAYER: marked by markLayer.)
            // With mobs drawn already it is at 0.25 instead, behind them and in front of the pixels not done yet (0).
            if (step == BIT_MARK_STEP) builder.withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false));
            else if (mobs && step != 0) builder.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, step != 2 && step != BIT_RING_STEP));
            else if (step != 0 && step != LABEL_STEP && step != LIGHT_STEP && !heldStep(step)) builder.withDepthStencilState(new DepthStencilState(step == 1 ? CompareOp.ALWAYS_PASS : CompareOp.LESS_THAN, step == 1 || step == LAYER_STEP));
            if (variant == 1) builder.withShaderDefine("LOWRES");
            if (variant == 2) builder.withShaderDefine("COMPOSITE");
            // Float (HDR) target: keep colours above 1 instead of clamping them to the SDR range.
            if (format.name().contains("FLOAT")) builder.withShaderDefine("HDR");
            return builder.build();
        });
    }

    // =============================================================================================
    // Capture during the real frame (into slot C)
    // =============================================================================================

    /** The exact world projection of this real frame (view bobbing and nausea included). */
    public void captureProjection(Matrix4f proj) {
        frameProj.set(proj);
        frameProjCaptured = true;
    }

    /**
     * Whether the depth before entities is needed (captureTerrainDepth): for interpolation, which
     * moves entities, and for the own-body lock. With Iris, entities are drawn in a pass of their own so the depth can be kept in
     * between (IrisPipelineMixin draws them while its opaque targets are still in use). With
     * Vitrail, entities stay in the level's own pass — moving them makes them disappear — and the
     * depth is instead copied in place, just before that pass (LevelRendererMixin).
     */
    public boolean wantsTerrainDepth() {
        // The own body (First-person Model) is found with it too, also in low latency mode.
        // And there while the camera moves, to tell mobs from scenery past the edge of the picture (pastBorder in reproject.fsh).
        return active() && (interpolated() || cameraMoved || Compat.ownBodyDrawn()
                || !Minecraft.getInstance().options.getCameraType().isFirstPerson());
    }

    /**
     * Whether the level renderer should keep the depth from before translucents (see
     * captureOpaqueDepth). Not with Iris: it keeps that depth itself (irisDepthNoTranslucents).
     * With Vitrail it is wanted, but taken in place rather than by deferring the translucents into
     * a pass of VFrameGen's (see LevelRendererMixin and Compat.vitrailShadersActive).
     */
    public boolean wantsOpaqueDepth() {
        return active() && !Compat.irisShadersActive();
    }

    /**
     * Right before water and other translucents are drawn: the depth of the opaque world. Generated
     * frames move each pixel by its depth, and both transparency modes leave the water surface's
     * depth in the depth buffer, so blocks seen through water moved as if they were at the surface
     * (several times too far when the surface is close) and snapped back at each real frame. With
     * this depth they move right; the water surface on top of them is mostly a flat texture.
     */
    public void captureOpaqueDepth(GameRenderer gr) {
        FrameSlot c = prepare(gr);
        if (c == null) return;
        frameOpaqueDepthCaptured = copy(gr.mainRenderTarget().getDepthTexture(), c.depth);
        if (Compat.aetheriumShadersActive()) {
            // Aetherium puts view bobbing and the hurt tilt into the camera's view instead of the
            // projection, and takes them out again before the held item: read it while it is in.
            frameDrawnView.set(gr.gameRenderState().levelRenderState.cameraRenderState.viewRotationMatrix);
            frameDrawnViewCaptured = true;
        }
    }

    /**
     * After the opaque terrain, before entities and other solid features are drawn. Pixels whose
     * depth differs from this in the final depth were drawn by an entity (or a block entity): only
     * those move with an entity, not the blocks around it inside its padded box.
     */
    public void captureTerrainDepth(GameRenderer gr) {
        FrameSlot c = prepare(gr);
        if (c == null) return;
        frameTerrainDepthCaptured = copy(gr.mainRenderTarget().getDepthTexture(), c.terrainDepth);
    }

    /**
     * Whether the camera's own player is among this frame's entities: vanilla leaves it out in
     * first person, and First-person Model adds it unless it is switched off or stands aside. Asked
     * right after extraction: the list is empty by the time the level has been drawn.
     */
    private static boolean cameraEntityListed(GameRenderer gr) {
        net.minecraft.world.entity.Entity e = Minecraft.getInstance().getCameraEntity();
        if (e == null) return false;
        for (var state : gr.gameRenderState().levelRenderState.entityRenderStates) {
            if (state instanceof net.minecraft.client.renderer.entity.state.AvatarRenderState a && a.id == e.getId()) return true;
        }
        return false;
    }

    /** Right before the held item is drawn: the depth buffer still has the whole world in it. */
    public void captureWorldDepth(GameRenderer gr) {
        FrameSlot c = prepare(gr);
        RenderTarget main = gr.mainRenderTarget();
        // Aetherium finishes the pack's image after the held item: both are taken in captureWorld.
        if (c == null || Compat.aetheriumShadersActive()) {
            if (beforeBlocksCaptured) fillAlpha(main, true);
            beforeBlocksCaptured = false;
            return;
        }
        boolean depth = frameOpaqueDepthCaptured || copy(main.getDepthTexture(), c.depth);
        // The own body (First-person Model) is not in the depth from before translucents.
        c.hasFullDepth = !frameOpaqueDepthCaptured ? depth : frameOwnBodyDrawn && c.ensureFullDepth() && copy(main.getDepthTexture(), c.fullDepth);
        frameWorldDepthCaptured = depth && copy(main.getColorTexture(), c.noHand);
        if (beforeBlocksCaptured) {
            beforeBlocksCaptured = frameWorldDepthCaptured && copy(main.getDepthTexture(), c.layerDepth);
            fillAlpha(main, true);
        }
    }

    /**
     * The glowing outline (vanilla draws it over the world after the held item's image was kept):
     * also into that image, so frames generated from it have it.
     */
    public void blitOutlineIntoNoHand(RenderTarget outline, RenderTarget main) {
        FrameSlot c = building;
        if (outlineBlitFailed || c == null || !frameWorldDepthCaptured || c.noHandView == null || main.getDepthTextureView() == null) return;
        try {
            if (c.noHand.getWidth(0) == main.getColorTexture().getWidth(0) && c.noHand.getHeight(0) == main.getColorTexture().getHeight(0)) {
                outline.blitAndBlendToTexture(c.noHandView);
            }
        } catch (RuntimeException e) {
            // Once: it would fail the same way on every frame with an outline.
            if (!outlineBlitFailed) VFrameGen.LOGGER.warn("Could not draw the glowing outline into the frame copy", e);
            outlineBlitFailed = true;
        }
    }

    private boolean outlineBlitFailed;

    /** Right after the held item is drawn, into a depth buffer that was cleared for it. */
    public void captureHandDepth(GameRenderer gr, boolean usedHudTarget) {
        boolean aetherium = Compat.aetheriumShadersActive();
        if (aetherium ? prepare(gr) == null : !frameWorldDepthCaptured || building == null) return;
        RenderTarget hud = ((GameRendererAccessor) gr).vframegen$hud3DTarget();
        RenderTarget target = usedHudTarget && hud != null ? hud : gr.mainRenderTarget();
        GpuTexture handDepth = target.getDepthTexture();
        if (handDepth == null || handDepth.getFormat() != depthFormat
                || handDepth.getWidth(0) != renderWidth || handDepth.getHeight(0) != renderHeight) {
            return;
        }
        copy(handDepth, building.handDepth);
        frameHandCaptured = true;
    }

    /** After the world, the held item and post effects are drawn, before the GUI. */
    public void captureWorld(GameRenderer gr) {
        if (beforeBlocksCaptured && !frameWorldDepthCaptured) {
            // render3dHud did not run: the picture still has the blocks' coverage in its alpha.
            beforeBlocksCaptured = false;
            fillAlpha(gr.mainRenderTarget(), true);
        }
        FrameSlot c = prepare(gr);
        if (c == null) return;
        RenderTarget main = gr.mainRenderTarget();
        if (Compat.aetheriumShadersActive()) {
            // The finished image. The depth from before translucents is already there, and the
            // held item's mask reads its own copy (captureHandDepth).
            if (!(frameOpaqueDepthCaptured || copy(RenderScale.worldDepth(main), c.depth))
                    || !copy(RenderScale.worldColor(main), c.noHand)) {
                c.valid = false;
                return;
            }
            // That depth has the own body (First-person Model) in it: Aetherium draws the
            // translucent entity phases with the solid entities (Compat.aetheriumLevelSolid), and
            // those before it is taken (AetheriumEngineMixin). Without it the depth here is the
            // finished one, with the held item in it as well. Older Aetherium draws the body before
            // the terrain depth is taken, so the lock could not find it: it stays off there.
            c.hasFullDepth = frameOpaqueDepthCaptured && frameOwnBodyDrawn && Compat.aetheriumEntitiesWithSolids();
        } else if (!frameWorldDepthCaptured) {
            // render3dHud did not run (or another mod replaced it): no separate hand pass. With
            // render scale the world's own (smaller) textures are the swapped-out ones.
            if (!(frameOpaqueDepthCaptured || copy(RenderScale.worldDepth(main), c.depth))
                    || !copy(RenderScale.worldColor(main), c.noHand)) {
                c.valid = false;
                return;
            }
        }
        if (!copy(main.getColorTexture(), c.world)) {
            c.valid = false;
            return;
        }
        frameWorldCaptured = true;

        CameraRenderState cam = gr.gameRenderState().levelRenderState.cameraRenderState;
        FrameSlot before = held != null && held != c ? held : shown != null && shown != c ? shown : null;
        cameraMoved = before == null || before.pos.distanceSquared(cam.pos.x, cam.pos.y, cam.pos.z) > 1.0e-6
                || !before.viewRot.equals(cam.viewRotationMatrix, 1.0e-3f);
        c.pos.set(cam.pos.x, cam.pos.y, cam.pos.z);
        c.viewRot.set(cam.viewRotationMatrix);
        c.camYaw = gr.mainCamera().yRot();
        c.firstPerson = cam.isFirstPerson;
        c.inside = cam.fogType;
        c.viewBlocked = viewBlocked(gr.gameRenderState().levelRenderState.playerRenderState);
        // The map is turned as a picture of the GUI, so any text drawn over it (the F3 screen, or the
        // fps line and VFrameGen's own line under it) would be turned with it. Leave the minimap alone
        // while debug text covers it.
        c.hasMinimap = Compat.xaeroMinimapState(c.minimap) && !debugTextOverMinimap(c.minimap);
        c.guiScale = Minecraft.getInstance().getWindow().getGuiScale();
        XaeroWaypoints.beginFrame();
        c.projPlain.set(cam.projectionMatrix); // the labels' sizes (captureEntities) need it
        captureEntities(c, cam.isFirstPerson);
        if (frameProjCaptured) c.projBob.set(frameProj);
        else currentProjection(gr, gr.gameRenderState(), cam, c.projBob);
        c.projPlain.set(cam.projectionMatrix);
        if (frameProjCaptured) {
            c.proj.set(frameProj);
        } else {
            currentProjection(gr, gr.gameRenderState(), cam, c.proj);
        }
        if (frameDrawnViewCaptured) {
            // The same effects, folded into the projection as without Aetherium.
            Matrix4f effects = new Matrix4f(frameDrawnView).mul(new Matrix4f(cam.viewRotationMatrix).invert());
            c.projBob.mul(effects);
            c.proj.mul(effects);
        }
        c.extractNs = frameExtractNs != 0 ? frameExtractNs : System.nanoTime();
        c.hasHand = frameHandCaptured;
        c.hasTerrainDepth = frameTerrainDepthCaptured;
        c.level = Minecraft.getInstance().level;
        c.hasFinal = false;
        c.serial = ++captures;
        c.valid = true;
        ownTagRect(c);
        buildMask(c);
        if (beforeBlocksCaptured && frameWorldDepthCaptured) {
            if (apart(true)) splitLayers(c);
        } else if (packBeforeCaptured && packAfterCaptured && frameWorldDepthCaptured && apart(!cutByWater(c))) splitPack(c);
        // (After splitLayers: a pane's own motion is not the motion of the world behind it.)
        // Interpolated mode only: the flow is between two real frames, and only that mode has both.
        if (interpolated() && TextureSlots.fitsFlow() && (VFrameGen.config().opticalFlow || VFrameGen.config().debugOpticalFlow)) {
            if (useShaderFlow()) ShaderFlow.measure(c.noHand);
            else OpticalFlow.measure(c.noHand);
        }
        // With a shader pack the depth buffer has the water surface in it (see captureOpaqueDepth);
        // Iris keeps the depth from before translucents. Taken after buildMask, which needs the
        // held item's depth (not in that copy); the mask keeps the item locked.
        if (Compat.irisShadersActive()) {
            GpuTexture opaque = Compat.irisDepthNoTranslucents();
            if (opaque != null) drawDepth(opaque, c);
        }
    }

    // --- translucent blocks as a layer of their own (splitlayers.fsh) -------------------------------

    /** reprojectPass: lay the translucent blocks over the generated frame. */
    private static final int LAYER_STEP = 3;
    /** ...and right after it, for the pixels where the held item hides them in every real frame. */
    private static final int FILL_STEP = 8;
    /** Off with -Dvframegen.layers=false, to compare. */
    private static final boolean LAYERS = !"false".equals(System.getProperty("vframegen.layers"));
    private boolean layersFailed;
    /** This frame's picture and depth from right before translucent blocks were drawn are kept. */
    private boolean beforeBlocksCaptured;
    // Only used while a real frame is captured, so one of each is enough for all slots.
    private GpuTexture beforeColor, beforeDepth, afterColor;
    private GpuTextureView beforeColorView, beforeDepthView, afterColorView;
    private final java.util.Map<String, RenderPipeline> layerPipelines = new java.util.HashMap<>();

    private static boolean layersOf(FrameSlot a, FrameSlot b) {
        return a.layered && (b == null || b.layered);
    }

    /**
     * Whether translucent blocks are kept apart. Not here with a shader pack (see capturePackScene) or the temporal
     * upscaler (its finished picture and the one before it do not match pixel for pixel).
     */
    public boolean wantsLayers() {
        return LAYERS && !layersFailed && wantsOpaqueDepth() && !Compat.shaderPackActive() && !Compat.aetheriumShadersActive()
                && !Compat.vitrailShadersActive() && !TemporalUpscaler.wanted();
    }

    /**
     * Right before translucent blocks are drawn: keeps the world as it is, and clears the picture's alpha, so
     * that blending the blocks leaves in it how much they cover.
     */
    public void captureBeforeBlocks(GameRenderer gr) {
        FrameSlot c = prepare(gr);
        if (c == null || !frameOpaqueDepthCaptured || !wantsLayers()) return;
        // Alpha needs more than the 2 bits of a 10-bit format.
        if (colorFormat != GpuFormat.RGBA8_UNORM && colorFormat != GpuFormat.RGBA16_FLOAT) return;
        RenderTarget main = gr.mainRenderTarget();
        try {
            c.ensureLayer();
            ensureBefore(c);
            if (!copy(main.getColorTexture(), beforeColor) || !copy(main.getDepthTexture(), beforeDepth)) return;
            fillAlpha(main, false);
            beforeBlocksCaptured = true;
        } catch (RuntimeException e) {
            layersFailed(c, e);
        }
    }

    // With a shader pack: its scene before and after translucent blocks.
    private GpuTexture packBefore, packAfter, packCurve, packLastCurve, packSamples, packStats;
    private GpuTextureView packBeforeView, packAfterView, packCurveView, packLastCurveView, packSamplesView, packStatsView;
    /** What CURVE wrote for the last real frame is there: it only goes a part of the way from it. */
    private boolean packCurveKnown;
    private net.minecraft.world.level.material.FogType packCurveInside;
    private java.lang.ref.WeakReference<ClientLevel> packCurveLevel = new java.lang.ref.WeakReference<>(null);
    private boolean packBeforeCaptured, packAfterCaptured;

    /** From IrisPipelineMixin: the shader pack's scene, right before or right after translucent blocks are drawn into it. */
    public void capturePackScene(GameRenderer gr, boolean after) {
        if (!LAYERS || layersFailed || !active() || !Compat.irisShadersActive() || TemporalUpscaler.wanted()) return;
        if (after && !packBeforeCaptured) return;
        FrameSlot c = prepare(gr);
        if (c == null || (colorFormat != GpuFormat.RGBA8_UNORM && colorFormat != GpuFormat.RGBA16_FLOAT)) return;
        GpuTextureView view = Compat.irisTranslucentScene();
        if (view == null) return;
        GpuTexture scene = view.texture();
        int w = c.noHand.getWidth(0), h = c.noHand.getHeight(0);
        if ((scene.usage() & GpuTexture.USAGE_COPY_SRC) == 0 || scene.getWidth(0) != w || scene.getHeight(0) != h) return;
        try {
            if (packCurveView == null || packBefore.getWidth(0) != w || packBefore.getHeight(0) != h || packBefore.getFormat() != scene.getFormat()) {
                closePackScene();
                GpuDevice device = RenderSystem.getDevice();
                int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
                packBefore = device.createTexture("VFrameGen shader pack scene before translucent blocks", usage, scene.getFormat(), w, h, 1, 1);
                packBeforeView = device.createTextureView(packBefore);
                packAfter = device.createTexture("VFrameGen shader pack scene after translucent blocks", usage, scene.getFormat(), w, h, 1, 1);
                packAfterView = device.createTextureView(packAfter);
                usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
                packSamples = device.createTexture("VFrameGen shader pack scene samples", usage, GpuFormat.RGBA16_FLOAT, 72, 29, 1, 1);
                packSamplesView = device.createTextureView(packSamples);
                packStats = device.createTexture("VFrameGen shader pack exposure", usage, GpuFormat.RGBA16_FLOAT, Math.ceilDiv(w, 2), Math.ceilDiv(h, 2), 1, 1);
                packStatsView = device.createTextureView(packStats);
                packLastCurve = device.createTexture("VFrameGen shader pack scene curve before", usage, GpuFormat.RGBA16_FLOAT, 37, 1, 1, 1);
                packLastCurveView = device.createTextureView(packLastCurve);
                // Last: the check above goes by it.
                packCurve = device.createTexture("VFrameGen shader pack scene curve", usage, GpuFormat.RGBA16_FLOAT, 37, 1, 1, 1);
                packCurveView = device.createTextureView(packCurve);
            }
            boolean ok = copy(scene, after ? packAfter : packBefore);
            if (after) packAfterCaptured = ok;
            else packBeforeCaptured = ok;
        } catch (RuntimeException e) {
            packBeforeCaptured = packAfterCaptured = false;
            layersFailed(c, e);
        }
    }

    private void closePackScene() {
        for (GpuTextureView v : new GpuTextureView[]{packBeforeView, packAfterView, packCurveView, packLastCurveView, packSamplesView, packStatsView}) if (v != null) v.close();
        for (GpuTexture t : new GpuTexture[]{packBefore, packAfter, packCurve, packLastCurve, packSamples, packStats}) if (t != null) t.close();
        packBeforeView = packAfterView = packCurveView = packLastCurveView = packSamplesView = packStatsView = null;
        packBefore = packAfter = packCurve = packLastCurve = packSamples = packStats = null;
        packCurveKnown = false;
    }

    /** splitLayers with a shader pack (splitpack.fsh). Before slot c's depth is replaced by the opaque world's. */
    private void splitPack(FrameSlot c) {
        GpuTexture opaque = Compat.irisDepthNoTranslucents();
        if (opaque == null || !irisDepthView(opaque, c)) return;
        try {
            c.ensureLayer();
            // At a render scale: the picture before the upscale, as in splitLayers. (A copy: noHand is written below.)
            boolean scene = c.world.getWidth(0) == c.noHand.getWidth(0) && c.world.getHeight(0) == c.noHand.getHeight(0);
            if (!scene) {
                ensureBefore(c);
                if (!copy(c.noHand, afterColor)) return;
            }
            GpuTextureView picture = scene ? c.worldView : afterColorView;
            boolean reversedZ = ndcDepthAt(c.proj, 1.0f) > ndcDepthAt(c.proj, 100.0f);
            packPass(c, null, picture, reversedZ, "SURFACE");
            packPass(c, packSamplesView, picture, reversedZ, "SAMPLES");
            GpuTexture curve = packLastCurve;
            GpuTextureView curveView = packLastCurveView;
            packLastCurve = packCurve;
            packLastCurveView = packCurveView;
            packCurve = curve;
            packCurveView = curveView;
            packPass(c, packCurveView, picture, false, packCurveKnown && packCurveInside == c.inside && packCurveLevel.get() == c.level ? "CURVE" : "FIRST");
            packCurveKnown = true;
            packCurveInside = c.inside;
            if (packCurveLevel.get() != c.level) packCurveLevel = new java.lang.ref.WeakReference<>(c.level);
            packPass(c, packStatsView, picture, reversedZ, "STATS");
            packPass(c, c.noHandView, picture, reversedZ, "BEHIND");
            packPass(c, c.layerView, picture, false, "LAYER");
            tileLayer(c, reversedZ);
            c.layered = true;
        } catch (RuntimeException e) {
            layersFailed(c, e);
        }
    }

    /** One step of splitpack.fsh, into to (null: the layer's depth). */
    private void packPass(FrameSlot c, GpuTextureView to, GpuTextureView picture, boolean reversedZ, String step) {
        String[] textures = switch (step) {
            case "SURFACE" -> new String[]{"OpaqueDepth", "Surface", "Mask"};
            case "SAMPLES" -> new String[]{"OpaqueDepth", "Surface", "Mask", "After", "Picture"};
            case "CURVE" -> new String[]{"Samples", "Last"};
            case "FIRST" -> new String[]{"Samples"};
            case "STATS" -> new String[]{"OpaqueDepth", "Surface", "Before", "After", "Picture", "Curve"};
            case "BEHIND" -> new String[]{"OpaqueDepth", "Surface", "Before", "After", "Picture", "Curve", "Stats"};
            default -> new String[]{"Picture", "Behind"};
        };
        java.util.List<String> defines = new java.util.ArrayList<>(java.util.List.of(step));
        if (reversedZ) defines.add("REVERSED");
        if (to == null && interpolated()) defines.add("INTERPOLATE"); // (only SURFACE asks)
        RenderPipeline split = layerPipeline("splitpack", ColorTargetState.WRITE_ALL, textures, defines.toArray(String[]::new));
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        java.util.function.Supplier<String> name = () -> "VFrameGen translucent blocks (shader pack)";
        try (RenderPass pass = to == null
                ? encoder.createRenderPass(name, net.minecraft.client.renderer.RenderPassLayouts.DEPTH_ONLY, c.layerDepthView)
                : encoder.createRenderPass(name, Passes.color(to), to, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(split, pass.activeSubpass()));
            for (String texture : textures) {
                pass.setUniform(texture, switch (texture) {
                    case "OpaqueDepth" -> irisDepthSourceView;
                    case "Surface" -> to == null ? c.depthView : c.layerDepthView;
                    case "Mask" -> c.maskView;
                    case "Before" -> packBeforeView;
                    case "After" -> packAfterView;
                    case "Samples" -> packSamplesView;
                    case "Curve" -> packCurveView;
                    case "Last" -> packLastCurveView;
                    case "Stats" -> packStatsView;
                    case "Behind" -> c.noHandView;
                    default -> picture;
                }, nearest);
            }
            pass.draw(3, 1, 0, 0);
        }
    }

    /** Where slot c's layer has anything, for markLayer (blocktiles.fsh). */
    private void tileLayer(FrameSlot c, boolean reversedZ) {
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        for (int i = 0; i < 3; i++) {
            GpuTextureView to = c.layerTilesView[i];
            RenderPipeline tiles = i > 0 ? layerPipeline("blocktiles", ColorTargetState.WRITE_ALL, new String[]{"Tiles"})
                    : layerPipeline("blocktiles", ColorTargetState.WRITE_ALL, new String[]{"Layer", "Depth"},
                    reversedZ ? new String[]{"FIRST", "REVERSED"} : new String[]{"FIRST"});
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "VFrameGen translucent block tiles", Passes.color(to), to, Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(tiles, pass.activeSubpass()));
                if (i > 0) {
                    pass.setUniform("Tiles", c.layerTilesView[i - 1], nearest);
                } else {
                    pass.setUniform("Layer", c.layerView, nearest);
                    pass.setUniform("Depth", c.layerDepthView, nearest);
                }
                pass.draw(3, 1, 0, 0);
            }
        }
    }

    /** Marks the squares of the screen with translucent blocks in reach in the pass's depth: the LAYER draw skips the rest (layertiles.vsh). */
    private void markLayer(RenderPass pass, FrameSlot a, FrameSlot b, GpuSampler nearest) {
        boolean two = b != null;
        RenderPipeline mark = layerPipelines.computeIfAbsent("mark" + (two ? "_interpolate_" : "_") + colorFormat.name().toLowerCase(Locale.ROOT), k -> {
            BindGroupLayout.Builder layout = BindGroupLayout.builder();
            for (String tex : two ? new String[]{"Layer", "TilesA", "CoarseA", "TilesB", "CoarseB"} : new String[]{"Layer", "TilesA", "CoarseA"}) {
                layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
            }
            RenderPipeline.Builder builder = RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/layer" + k))
                    .withVertexShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/layertiles"))
                    .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/blocktiles"))
                    .withShaderDefine("MARK")
                    .withBindGroupLayout(layout.withUniform("FrameGen", UniformType.UNIFORM_BUFFER).build())
                    .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_NONE))
                    .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, true))
                    .withCull(false)
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
            if (two) builder.withShaderDefine("INTERPOLATE");
            return builder.build();
        });
        pass.setPipeline(RenderSystem.getCompiledPipeline(mark, pass.activeSubpass()));
        pass.setUniform("Layer", a.layerView, nearest);
        pass.setUniform("TilesA", a.layerTilesView[1], nearest);
        pass.setUniform("CoarseA", a.layerTilesView[2], nearest);
        if (two) {
            pass.setUniform("TilesB", b.layerTilesView[1], nearest);
            pass.setUniform("CoarseB", b.layerTilesView[2], nearest);
        }
        pass.setUniform("FrameGen", ubo);
        pass.draw(6 * a.layerTiles[1].getWidth(0) * a.layerTiles[1].getHeight(0), 1, 0, 0);
    }

    private void layersFailed(FrameSlot c, RuntimeException e) {
        layersFailed = true;
        beforeBlocksCaptured = false;
        c.layered = false;
        VFrameGen.LOGGER.warn("Could not keep translucent blocks apart; generated frames move them with the world behind them", e);
    }

    private void ensureBefore(FrameSlot c) {
        int w = c.noHand.getWidth(0), h = c.noHand.getHeight(0);
        if (afterColorView != null && beforeColor.getWidth(0) == w && beforeColor.getHeight(0) == h
                && beforeColor.getFormat() == c.noHand.getFormat() && beforeDepth.getFormat() == c.depth.getFormat()) return;
        closeBefore();
        GpuDevice device = RenderSystem.getDevice();
        int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
        beforeColor = device.createTexture("VFrameGen world before translucent blocks", usage, c.noHand.getFormat(), w, h, 1, 1);
        beforeColorView = device.createTextureView(beforeColor);
        beforeDepth = device.createTexture("VFrameGen depth before translucent blocks", usage, c.depth.getFormat(), w, h, 1, 1);
        beforeDepthView = device.createTextureView(beforeDepth);
        afterColor = device.createTexture("VFrameGen world after translucent blocks", usage, c.noHand.getFormat(), w, h, 1, 1);
        afterColorView = device.createTextureView(afterColor);
    }

    private void closeBefore() {
        for (GpuTextureView v : new GpuTextureView[]{beforeColorView, beforeDepthView, afterColorView}) if (v != null) v.close();
        for (GpuTexture t : new GpuTexture[]{beforeColor, beforeDepth, afterColor}) if (t != null) t.close();
        beforeColorView = beforeDepthView = afterColorView = null;
        beforeColor = beforeDepth = afterColor = null;
    }

    private RenderPipeline layerPipeline(String shader, int writeMask, String[] textures, String... defines) {
        return layerPipelines.computeIfAbsent(shader + String.join("", defines).toLowerCase(Locale.ROOT), k -> {
            RenderPipeline.Builder builder = RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "pipeline/" + k))
                    .withVertexShader("core/screentriangle")
                    .withFragmentShader(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "core/" + shader))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
            if (java.util.Arrays.asList(defines).contains("SURFACE")) builder.withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, true));
            else builder.withColorTargetState(new ColorTargetState(Optional.empty(), writeMask));
            if (textures.length > 0) {
                BindGroupLayout.Builder layout = BindGroupLayout.builder();
                for (String tex : textures) layout.withUniform(tex, UniformType.COMBINED_IMAGE_SAMPLER);
                builder.withBindGroupLayout(layout.build());
            }
            for (String define : defines) builder.withShaderDefine(define);
            return builder.build();
        });
    }

    private void fillAlpha(RenderTarget main, boolean opaque) {
        GpuTextureView to = main.getColorTextureView();
        RenderPipeline fill = opaque ? layerPipeline("alphafill", ColorTargetState.WRITE_ALPHA, new String[0], "OPAQUE")
                : layerPipeline("alphafill", ColorTargetState.WRITE_ALPHA, new String[0]);
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "VFrameGen alpha", Passes.color(to), to, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(fill, pass.activeSubpass()));
            pass.draw(3, 1, 0, 0);
        }
    }

    /** Takes slot c's picture apart: the translucent blocks into its layer, the world behind them into noHand. */
    private void splitLayers(FrameSlot c) {
        try {
            if (!copy(c.noHand, afterColor)) return;
            boolean reversedZ = ndcDepthAt(c.proj, 1.0f) > ndcDepthAt(c.proj, 100.0f);
            // At a render scale generated frames are built from the picture before the upscale, not the finished one.
            boolean scene = c.world.getWidth(0) == c.noHand.getWidth(0) && c.world.getHeight(0) == c.noHand.getHeight(0);
            splitPass(c, c.layerView, scene, reversedZ, "LAYER");
            splitPass(c, c.noHandView, scene, reversedZ, "BEHIND");
            tileLayer(c, reversedZ);
            c.layered = true;
        } catch (RuntimeException e) {
            layersFailed(c, e);
        }
    }

    private void splitPass(FrameSlot c, GpuTextureView to, boolean scene, boolean reversedZ, String define) {
        String[] textures = scene ? new String[]{"Before", "BeforeDepth", "After", "AfterDepth", "World", "Mask"}
                : new String[]{"Before", "BeforeDepth", "After", "AfterDepth"};
        java.util.List<String> defines = new java.util.ArrayList<>(java.util.List.of(define));
        if (scene) defines.add("SCENE");
        if (reversedZ) defines.add("REVERSED");
        RenderPipeline split = layerPipeline("splitlayers", ColorTargetState.WRITE_ALL, textures, defines.toArray(new String[0]));
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "VFrameGen translucent blocks", Passes.color(to), to, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(split, pass.activeSubpass()));
            pass.setUniform("Before", beforeColorView, nearest);
            pass.setUniform("BeforeDepth", beforeDepthView, nearest);
            pass.setUniform("After", afterColorView, nearest);
            pass.setUniform("AfterDepth", c.layerDepthView, nearest);
            if (scene) {
                pass.setUniform("World", c.worldView, nearest);
                pass.setUniform("Mask", c.maskView, nearest);
            }
            pass.draw(3, 1, 0, 0);
        }
    }

    private GpuTexture irisDepthSource;
    private GpuTextureView irisDepthSourceView;

    /** irisDepthSourceView for Iris' depth texture src. False: it can't be read, or is not slot c's size. */
    private boolean irisDepthView(GpuTexture src, FrameSlot c) {
        if (src.getWidth(0) != c.depth.getWidth(0) || src.getHeight(0) != c.depth.getHeight(0)) return false;
        if ((src.usage() & GpuTexture.USAGE_TEXTURE_BINDING) == 0) return false;
        if (src != irisDepthSource) {
            if (irisDepthSourceView != null) irisDepthSourceView.close();
            irisDepthSource = src;
            irisDepthSourceView = RenderSystem.getDevice().createTextureView(src);
        }
        return true;
    }

    /** Iris' textures can't be copied from, only sampled: draw the depth in with vanilla's depth blit. */
    private void drawDepth(GpuTexture src, FrameSlot c) {
        if (!irisDepthView(src, c)) return;
        // (That leaves out the sky: the depth of a pane in front of it stayed there, and the sky behind glass moved like
        // the glass, over the edge of whatever stands next to it.)
        RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(c.depth, 0.0);
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "VFrameGen depth before translucents", net.minecraft.client.renderer.RenderPassLayouts.DEPTH_ONLY, c.depthView)) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(net.minecraft.client.renderer.pipeline.RenderPipelines.INTEGRATE_DEPTH, pass.activeSubpass()));
            pass.setUniform("InSampler", irisDepthSourceView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            pass.draw(3, 1, 0, 0);
        }
    }

    /** The finished real frame, GUI included, right before it is blitted to the window. */
    private FrameSlot captureFinal(Minecraft mc) {
        FrameSlot c = building;
        building = null;
        if (c == null || !frameWorldCaptured || !active()) {
            if (c != null) c.valid = false;
            MinimapProbe.reset();
            return null;
        }
        RenderTarget main = mc.gameRenderer.mainRenderTarget();
        if (main.width != width || main.height != height) {
            c.valid = false;
            MinimapProbe.reset();
            return null;
        }
        if (!copy(main.getColorTexture(), c.finalImage)) {
            c.valid = false;
            MinimapProbe.reset();
            return null;
        }
        c.hasFinal = true;
        markDimmed(c);
        // Each waypoint label's exact rectangle, as Xaero drew it this frame.
        for (int i = 0; i < c.entityCount; i++) {
            if (c.entityIds[i] >= -0x40000000) continue;
            float[] r = XaeroWaypoints.rectOf(c.entityKey[i]);
            for (int q = 0; q < 4; q++) c.entityRect[i * 4 + q] = r != null ? r[q] : Float.NaN;
        }
        // Is the minimap picture up to date? (HUD-caching mods keep an older one in some frames.)
        if (c.hasMinimap && VFrameGen.config().xaeroMinimapRotation) {
            MinimapProbe.sample(c.finalImage, c.minimap, c.guiScale, height);
        } else {
            MinimapProbe.reset();
        }
        c.hasMapLayer = false;
        if (c.hasMinimap && VFrameGen.config().xaeroMinimapRotation && c.minimap[8] < 0.5f && c.minimap[9] < 0.5f) captureMapLayer(c);
        c.fixedMaskValid = false;
        try {
            // Only what reads it needs it: motion blur, the vignette and the F3 crosshair.
            if (VFrameGen.config().motionBlur || vignetteNext || vignetteOn || crosshairOn) buildFixedMask(c);
        } catch (RuntimeException e) {
            fail(e);
        }
        if (capture && !interpolated()) {
            DebugCapture.save(main.getColorTexture(), "9-real-next");
        }
        return c;
    }

    /** The slot this frame is captured into: one that is neither on screen nor held. */
    private FrameSlot prepare(GameRenderer gr) {
        if (!active()) return null;
        if (building != null) return building;
        RenderTarget main = gr.mainRenderTarget();
        GpuTexture color = main.getColorTexture();
        GpuTexture depth = main.getDepthTexture();
        if (color == null || depth == null) return null;
        try {
            var window = gr.gameRenderState().windowRenderState;
            ensureResources(window.width, window.height, RenderScale.scaled(window.width), RenderScale.scaled(window.height),
                    color.getFormat(), depth.getFormat());
        } catch (RuntimeException e) {
            broken = true;
            VFrameGen.LOGGER.error("Could not create frame generation resources; frame generation is off for this session", e);
            return null;
        }
        for (FrameSlot s : slots) {
            if (s != shown && s != held) {
                s.valid = false;
                s.hasFinal = false;
                s.hasFullDepth = false;
                s.layered = false;
                building = s;
                return s;
            }
        }
        return null;
    }

    private boolean windowMatches(GameRenderer gr) {
        var window = gr.gameRenderState().windowRenderState;
        return window.width == width && window.height == height;
    }

    /** Copy a whole texture; false (and nothing copied) if the sizes differ. */
    private boolean copy(GpuTexture src, GpuTexture dst) {
        int w = dst.getWidth(0);
        int h = dst.getHeight(0);
        if (src.getWidth(0) != w || src.getHeight(0) != h) return false;
        RenderSystem.getDevice().createCommandEncoder()
                .copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, w, h);
        return true;
    }

    private int pendingWidth, pendingHeight;
    private GpuFormat pendingFormat;

    /**
     * The pending buffers depend only on the window size and colour format. They used to be remade
     * with everything else, so also when the render resolution changed (dynamic render scale, every
     * few seconds), while generated frames were still queued for them: those were then shown from
     * a buffer never drawn into (black) or from memory already reused by another texture (garbage).
     */
    private void createPendingTextures(GpuDevice device, int w, int h, GpuFormat color) {
        if (w == pendingWidth && h == pendingHeight && color == pendingFormat
                && (pendingTex[0] != null || !PresentQueue.available())) return;
        // Nothing queued may be shown from the old buffers.
        PresentThread.dropPending();
        PresentQueue.setSlotImages(null, 0, 0);
        pendingWidth = w;
        pendingHeight = h;
        pendingFormat = color;
        for (int i = 0; i < pendingTex.length; i++) {
            if (pendingTex[i] != null) pendingTex[i].close();
            pendingTex[i] = null;
        }
        if (!PresentQueue.available()) return;
        long[] images = new long[pendingTex.length];
        for (int i = 0; i < pendingTex.length; i++) {
            pendingTex[i] = device.createTexture("VFrameGen pending generated frame " + i,
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC, color, w, h, 1, 1);
            if (!(pendingTex[i] instanceof com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture vk)) return;
            images[i] = vk.vkImage();
        }
        PresentQueue.setSlotImages(images, w, h);
    }

    /**
     * Present queue: draw generated frame k of the pair into a pending buffer and hand it to the
     * present thread, which takes a swapchain image for it only when it is due. False when no
     * buffer is free (all still waiting to be shown): the rest of the pair is skipped.
     */
    private boolean stageGenerated(Minecraft mc, int k, String where) {
        return stageGenerated(mc, k, frames, () -> renderInterpolated(k / (double) frames), where);
    }

    /** As above, for generated frame k of `of`, drawn by draw (interpolated or low-latency). */
    private boolean stageGenerated(Minecraft mc, int k, int of, java.util.function.Supplier<CommandEncoder> draw, String where) {
        // HDR mod: the pending buffers hold its converted frame, whose format follows its settings.
        GpuFormat want = HdrModCompat.pendingFormat(colorFormat);
        if (want != pendingFormat) createPendingTextures(RenderSystem.getDevice(), pendingWidth, pendingHeight, want);
        int slot = PresentQueue.takeSlot();
        if (slot < 0) return false;
        nextFrame = k;
        long t0 = System.nanoTime();
        boolean handedOff = false;
        try {
            CommandEncoder encoder = draw.get();
            if (VFrameGen.config().debugFrameLog) {
                DebugCapture.sequenceFrame(outTex, "gen", String.format(Locale.ROOT, "f=%.3f (%s, pending %d) pos %.4f %.4f %.4f",
                        lastGenF, where, slot, lastGenPos.x, lastGenPos.y, lastGenPos.z));
            }
            GpuTextureView shownView = genSrc != null ? motionBlur(encoder, outView, genSrc, genPos, dstViewRot, dstProj) : outView;
            // With the HDR mod, the same conversion it gives real frames before they are shown.
            shownView = HdrModCompat.convert(shownView);
            // A failed conversion (the queue is off from the next pair on) or a format that does not
            // match the buffer: never show this frame unconverted, skip the rest of the pair instead.
            if (shownView == null || shownView.texture().getFormat() != pendingTex[slot].getFormat()) return false;
            encoder.copyTextureToTexture(shownView.texture(), pendingTex[slot], 0, 0, 0, 0, 0, width, height);
            long value = PresentQueue.nextTimelineValue();
            ((com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder) ((com.mojang.renderpearl.frontend.FrontendCommandEncoder) encoder).backend())
                    .signalSemaphore(PresentQueue.timeline(), value, 0x10000L);
            submittingGenerated = true;
            try {
                encoder.submit();
            } finally {
                submittingGenerated = false;
            }
            PresentThread.deferPending(slot, value, k, of);
            handedOff = true;
        } finally {
            // Drawing or submitting threw before the job was queued: nobody else owns the buffer.
            if (!handedOff) PresentQueue.release(slot);
        }
        long t1 = System.nanoTime();
        costSubmitNs += t1 - t0;
        genCostNs += t1 - t0;
        noteGenWall(t1 - t0);
        notePresent();
        screenEvent(System.nanoTime() + (gpuPassCount == 0 ? 1_000_000L : gpuPassNs / gpuPassCount), false);
        statsGenerated++;
        secGenerated++;
        MinecraftAccessor counter = (MinecraftAccessor) mc;
        counter.vframegen$setFrames(counter.vframegen$getFrames() + 1);
        if (capture) DebugCapture.save(outTex, k + "-generated");
        return true;
    }

    private void ensureResources(int w, int h, int rw, int rh, GpuFormat color, GpuFormat depth) {
        if (w == width && h == height && rw == renderWidth && rh == renderHeight
                && color == colorFormat && depth == depthFormat && outTex != null) return;
        // In low-latency mode only two slots are ever used; still allocate lazily per slot? Keep it
        // simple: all three, so switching modes needs no reallocation.
        for (FrameSlot s : slots) s.create(w, h, rw, rh, color, depth);
        closeFlatMaps();
        closeLeft();
        if (outView != null) outView.close();
        if (outTex != null) outTex.close();
        GpuDevice device = RenderSystem.getDevice();
        outTex = device.createTexture("VFrameGen output",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST,
                color, w, h, 1, 1);
        outView = device.createTextureView(outTex);
        if (blurView != null) blurView.close();
        if (blurTex != null) blurTex.close();
        blurTex = device.createTexture("VFrameGen motion blur",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC,
                color, w, h, 1, 1);
        blurView = device.createTextureView(blurTex);
        HdrModCompat.reset();
        createPendingTextures(device, w, h, HdrModCompat.pendingFormat(color));
        if (blurUbo == null) {
            blurUbo = device.createBuffer(() -> "VFrameGen motion blur uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, BLUR_UBO_SIZE);
        }
        if (ubo == null) {
            ubo = device.createBuffer(() -> "VFrameGen uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, UBO_SIZE);
        }
        if (partsUbo[0] == null) {
            for (int k = 0; k < 4; k++) {
                partsUbo[k] = device.createBuffer(() -> "VFrameGen entity parts", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, PARTS_UBO_SIZE);
            }
        }
        if (maskUbo == null) {
            maskUbo = device.createBuffer(() -> "VFrameGen mask uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, MASK_UBO_SIZE);
        }
        width = w;
        height = h;
        renderWidth = rw;
        renderHeight = rh;
        colorFormat = color;
        depthFormat = depth;
        shown = null;
        held = null;
        VFrameGen.LOGGER.info("Frame generation buffers: {}x{} {} / {} on {}", w, h, color, depth, backendName());
    }

    // =============================================================================================
    // Timing and stats
    // =============================================================================================

    private void skip(String reason) {
        statsSkips.merge(reason, 1, Integer::sum);
    }



    private void notePresent() {
        long now = System.nanoTime();
        if (lastAnyPresentNs != 0) {
            double gap = (now - lastAnyPresentNs) / 1e6;
            if (gap < 250) {
                gapSumMs += gap;
                gapMaxMs = Math.max(gapMaxMs, gap);
                gapCount++;
            }
        }
        lastAnyPresentNs = now;
    }















    /** After vanilla's present (only when it presented something). */
    /**
     * Present thread mode, right after vanilla's present was handed over: render the frames between
     * the frame just presented and the held one, put each in a swapchain image and hand it over too.
     * The present thread shows them at their time.
     */
    public void generateAfterPresent(Minecraft mc) {
        if (!presentThreadActive() || !active() || !interpolated() || !genPlanned) return;
        genPlanned = false;
        try {
            if (!canInterpolate(mc, false)) return;
            GpuSurface surface = mc.windowSurface();
            if (surface.isAcquired()) return;
            if (!capture && DebugCapture.begin()) {
                capture = true;
                captureLog.setLength(0);
                captureLog.append(String.format(Locale.ROOT, "mode=interpolated (present thread) multiplier=%d A->B ms=%.2f shaders=%s%n",
                        frames, (held.extractNs - shown.extractNs) / 1e6, Compat.shaderPackActive()));
                DebugCapture.save(shown.finalImage, "0-real-A");
                saveCapturedFlow();
            }
            genStartNs = System.nanoTime();
            if (PresentQueue.ready()) {
                for (int k = 1; k < frames; k++) {
                    // Keep the queue about one real frame's worth deep. Swapchain images used to cap
                    // it; without that the render thread ran two or three real frames ahead of the
                    // screen (input lag, and the game slowed down and caught up in waves). Skipped
                    // before drawing, so it costs no GPU time.
                    if (PresentThread.queued() > frames + 1) {
                        statsSkips.merge("queue-full", frames - k, Integer::sum);
                        break;
                    }
                    if (!stageGenerated(mc, k, "present queue")) {
                        statsSkips.merge("no-buffer", frames - k, Integer::sum);
                        break;
                    }
                    StallProbe.mark("gen frame");
                }
            } else for (int k = 1; k < frames; k++) {
                // No free image: skip the rest of this pair's generated frames rather than
                // wait, so frame generation never slows the real frames down.
                if (!PresentThread.imageFree()) {
                    statsSkips.merge("no-image", frames - k, Integer::sum);
                    break;
                }
                PresentThread.setAcquiringGenerated(true);
                try {
                    surface.acquireNextTexture();
                } catch (SurfaceException e) {
                    recreateSurface(mc);
                    return;
                } finally {
                    PresentThread.setAcquiringGenerated(false);
                }
                StallProbe.mark("gen acquire");
                nextFrame = k;
                PresentThread.setNext(PresentThread.Kind.GENERATED, k, frames);
                noAcquireAfterPresent = true;
                boolean ok;
                try {
                    ok = interpolateAndPresent(mc, surface, k / (double) frames, "present thread");
                } finally {
                    noAcquireAfterPresent = false;
                }
                if (!ok) return;
                StallProbe.mark("gen frame");
            }
            if (capture) {
                debugView = true;
                renderInterpolated((frames - 1) / (double) frames);
                debugView = false;
                DebugCapture.save(outTex, "8-debug-view");
                saveValidation();
            }
        } catch (RuntimeException e) {
            fail(e);
            // A swapchain image may still be acquired: have vanilla recreate the surface.
            recreateSurface(mc);
        }
    }

    public void afterRealPresent() {
        StallProbe.mark("vanilla present");
        notePresent();
        long now = System.nanoTime();
        if (lastRealPresentNs != 0) {
            emaLoopNs = ema(emaLoopNs, now - lastRealPresentNs);
        }
        lastRealPresentNs = now;

        statsReal++;
        secReal++;
        if (secStartNs == 0) secStartNs = now;
        if (now - secStartNs >= 1_000_000_000L) {
            lastSecReal = secReal;
            lastSecGenerated = secGenerated;
            logPacing();
            adaptCap();
            secReal = 0;
            secGenerated = 0;
            secStartNs = now;
        }
        if (statsStartNs == 0) statsStartNs = now;
        if (now - statsStartNs >= 5_000_000_000L) {
            double secs = (now - statsStartNs) / 1e9;
            if (VFrameGen.config().debugStatsLog) VFrameGen.LOGGER.info("Real {} fps, generated {} fps, shown {} fps ({}, {}), frame gap avg {} ms max {} ms, submit+present {} ms/real frame (submit {} present {} acquire {}), GPU pass {} ms/generated frame, real frame on screen {} ms after present, real interval {} ms{}{}",
                    Math.round(statsReal / secs), Math.round(statsGenerated / secs),
                    Math.round((statsReal + statsGenerated) / secs), backendName(),
                    interpolated() ? "interpolated" : "low latency",
                    String.format(Locale.ROOT, "%.1f", gapCount == 0 ? 0 : gapSumMs / gapCount),
                    String.format(Locale.ROOT, "%.1f", gapMaxMs),
                    String.format(Locale.ROOT, "%.1f", statsReal == 0 ? 0 : genCostNs / 1e6 / statsReal),
                    String.format(Locale.ROOT, "%.1f", statsReal == 0 ? 0 : costSubmitNs / 1e6 / statsReal),
                    String.format(Locale.ROOT, "%.1f", statsReal == 0 ? 0 : costPresentNs / 1e6 / statsReal),
                    String.format(Locale.ROOT, "%.1f", statsReal == 0 ? 0 : costAcquireNs / 1e6 / statsReal),
                    gpuPassCount == 0 ? "?" : String.format(Locale.ROOT, "%.2f", gpuPassNs / 1e6 / gpuPassCount),
                    String.format(Locale.ROOT, "%.1f", realDoneLagNs / 1e6),
                    String.format(Locale.ROOT, "%.1f", realIntervalNs / 1e6),
                    (presentThreadActive() ? ", " + PresentThread.stats() : "")
                            + (VFrameGen.config().adaptive ? String.format(Locale.ROOT, ", adaptive ceiling %.1fx", dropCeiling) : "")
                            + (statsSkips.isEmpty() ? "" : ", skipped " + statsSkips),
                    broken ? " [disabled after error]" : "");
            statsSkips.clear();
            gapSumMs = 0;
            gapMaxMs = 0;
            gapCount = 0;
            genCostNs = 0;
            costSubmitNs = costPresentNs = costAcquireNs = 0;
            gpuPassNs = 0;
            gpuPassCount = 0;
            statsStartNs = now;
            statsReal = 0;
            statsGenerated = 0;
        }
    }

    private static double ema(double avg, double sample) {
        return avg <= 0 ? sample : avg + (sample - avg) * 0.1;
    }
}
