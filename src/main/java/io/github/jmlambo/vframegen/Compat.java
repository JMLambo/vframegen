package io.github.jmlambo.vframegen;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Soft checks for other mods, without compiling against them. */
public final class Compat {
    private static final boolean IRIS = FabricLoader.getInstance().isModLoaded("iris");
    private static MethodHandle irisInstance;
    private static MethodHandle irisShaderPackInUse;
    private static boolean irisLookupFailed;
    private static MethodHandle irisShadowPass;
    private static boolean irisShadowLookupFailed;

    private Compat() {
    }

    /** Whether Iris is drawing its shadow map now: the world once more, mobs included, as the sun sees it. */
    public static boolean irisShadowPass() {
        if (!IRIS || irisShadowLookupFailed) return false;
        try {
            if (irisShadowPass == null) {
                Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Object instance = lookup.findStatic(api, "getInstance", MethodType.methodType(api)).invoke();
                irisShadowPass = lookup.findVirtual(api, "isRenderingShadowPass", MethodType.methodType(boolean.class))
                        .bindTo(instance);
            }
            return (boolean) irisShadowPass.invokeExact();
        } catch (Throwable t) {
            irisShadowLookupFailed = true;
            VFrameGen.LOGGER.warn("Could not ask Iris whether it is drawing shadows; mobs may break up with a shader pack", t);
            return false;
        }
    }

    /** True when an Iris shader pack is rendering the world. */
    public static boolean irisShadersActive() {
        if (!IRIS || irisLookupFailed) return false;
        try {
            if (irisInstance == null) {
                Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                irisInstance = lookup.findStatic(api, "getInstance", MethodType.methodType(api));
                irisShaderPackInUse = lookup.findVirtual(api, "isShaderPackInUse", MethodType.methodType(boolean.class));
            }
            return (boolean) irisShaderPackInUse.invoke(irisInstance.invoke());
        } catch (Throwable t) {
            irisLookupFailed = true;
            VFrameGen.LOGGER.warn("Iris is installed but its API could not be queried; assuming no shader pack", t);
            return false;
        }
    }

    /**
     * True when a shader pack is drawing the world, whichever loader draws it (Iris on OpenGL,
     * Vitrail or Aetherium on Vulkan). Code that must step aside for a pack's own targets and passes asks this;
     * code that reads Iris' own textures keeps asking {@link #irisShadersActive()}.
     */
    public static boolean shaderPackActive() {
        return irisShadersActive() || vitrailShadersActive() || aetheriumShadersActive();
    }

    private static final boolean VITRAIL = FabricLoader.getInstance().isModLoaded("vitrail");
    private static MethodHandle vitrailDrawingPack;
    private static boolean vitrailLookupFailed;

    /**
     * True when Vitrail is drawing the world with a shader pack.
     *
     * <p>Vitrail replaces the level's one render pass with its own {@code LevelPass}, which steps
     * aside for the pack's passes and expects the game's own pass to stay where it is. VFrameGen's
     * deferred classic transparency opens a pass of its own around the game's translucent phase
     * (to keep the opaque depth); Vitrail then opens its pack pass inside that one and the game
     * stops with "Close the existing render pass before creating a new one". So with a pack,
     * classic transparency is left where it is, as with Iris.
     */
    public static boolean vitrailShadersActive() {
        if (!VITRAIL) return false;
        if (vitrailLookupFailed) return true; // cannot tell: assume it owns the pass, never crash
        try {
            if (vitrailDrawingPack == null) {
                Class<?> packChain = Class.forName("dev.vitrail.render.PackChain");
                vitrailDrawingPack = MethodHandles.publicLookup()
                        .findStatic(packChain, "drawingPack", MethodType.methodType(boolean.class));
            }
            return (boolean) vitrailDrawingPack.invoke();
        } catch (Throwable t) {
            vitrailLookupFailed = true;
            VFrameGen.LOGGER.warn("Vitrail is installed but its state could not be queried; "
                    + "assuming a shader pack is drawing", t);
            return true;
        }
    }

    private static final boolean FIRST_PERSON_MODEL = FabricLoader.getInstance().isModLoaded("firstperson");

    /** First-person Model draws the player's own body in first person (vanilla draws only the hand). */
    static boolean ownBodyDrawn() {
        return FIRST_PERSON_MODEL;
    }

    private static final boolean AETHERIUM = FabricLoader.getInstance().isModLoaded("aetherium");
    private static MethodHandle aetheriumEngine;
    private static MethodHandle aetheriumWorldActive;
    private static boolean aetheriumLookupFailed;
    private static boolean aetheriumDrewFrame;
    private static MethodHandle aetheriumPackActive;

    /** A new frame: Aetherium has drawn nothing of it yet. */
    static void aetheriumFrameStart() {
        aetheriumDrewFrame = false;
        aetheriumEntitiesWithSolids = false;
    }

    /**
     * Aetherium is drawing this frame's world with a pack. It reports itself inactive again before
     * the held item and the finished image are captured, so this is remembered for the frame.
     */
    public static void aetheriumDrawing() {
        aetheriumDrewFrame = true;
    }

    /**
     * True when Aetherium has a shader pack on. Only for the start of the world's rendering, where
     * Aetherium asks the same itself (the first call may load the pack).
     */
    static boolean aetheriumPackOn() {
        if (!AETHERIUM) return false;
        if (aetheriumShadersActive()) return true;
        if (aetheriumLookupFailed) return true;
        try {
            if (aetheriumPackActive == null) {
                aetheriumPackActive = MethodHandles.publicLookup().findVirtual(
                        aetheriumEngine.type().returnType(), "packActive", MethodType.methodType(boolean.class));
            }
            return (boolean) aetheriumPackActive.invoke(aetheriumEngine.invoke());
        } catch (Throwable t) {
            aetheriumLookupFailed = true;
            VFrameGen.LOGGER.warn("Aetherium is installed but its pack could not be queried; "
                    + "assuming a shader pack is on", t);
            return true;
        }
    }

    /**
     * True when Aetherium is drawing the world with a shader pack.
     *
     * <p>Aetherium shades the opaque world as soon as the level's pass is closed and holds the
     * translucents back until after that itself. Entities VFrameGen holds back for a pass of its
     * own are therefore drawn before that shading (AetheriumEngineMixin: drawn after it, they
     * looked see-through), and the translucents are left to Aetherium.
     */
    public static boolean aetheriumShadersActive() {
        if (!AETHERIUM) return false;
        if (aetheriumDrewFrame) return true;
        if (aetheriumLookupFailed) return true; // cannot tell: assume it is drawing, move nothing
        try {
            if (aetheriumWorldActive == null) {
                Class<?> engine = Class.forName("dev.spacebod.aetherium.shaders.engine.ShaderPackEngine");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                aetheriumEngine = lookup.findStatic(engine, "get", MethodType.methodType(engine));
                aetheriumWorldActive = lookup.findVirtual(engine, "worldActive", MethodType.methodType(boolean.class));
            }
            return (boolean) aetheriumWorldActive.invoke(aetheriumEngine.invoke());
        } catch (Throwable t) {
            aetheriumLookupFailed = true;
            VFrameGen.LOGGER.warn("Aetherium is installed but its state could not be queried; "
                    + "assuming a shader pack is drawing", t);
            return true;
        }
    }

    private static MethodHandle aetheriumLevelSolid;
    private static boolean aetheriumLevelSolidMissing;
    private static boolean aetheriumEntitiesWithSolids;

    /** This frame, Aetherium was told about VFrameGen's deferred solid features (aetheriumLevelSolid). */
    static boolean aetheriumEntitiesWithSolids() {
        return aetheriumEntitiesWithSolids;
    }

    /**
     * Tells Aetherium which frame's solid features the level is drawing (EntityPhases.levelSolid,
     * Aetherium 0.1.4 on), or null when done. With a pack on, Aetherium draws the translucent
     * entity phases (player skins, so also First-person Model's body) right after the level's
     * solid features, but only for the frame it was told about, and only while it is told: its
     * own wrapper of executeSolid says so around the call VFrameGen defers, and has said null again
     * by the time the deferred features are drawn. Without this they were left to the translucent
     * pass, after the pack had shaded the world (and after the opaque depth was taken).
     */
    public static void aetheriumLevelSolid(Object frame) {
        if (!AETHERIUM || aetheriumLevelSolidMissing) return;
        try {
            if (aetheriumLevelSolid == null) {
                Class<?> phases = Class.forName("dev.spacebod.aetherium.shaders.engine.EntityPhases");
                Class<?> prepared = Class.forName("net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame");
                aetheriumLevelSolid = MethodHandles.publicLookup().findStatic(phases, "levelSolid",
                        MethodType.methodType(void.class, prepared));
            }
            aetheriumLevelSolid.invoke(frame);
            if (frame != null) aetheriumEntitiesWithSolids = true;
        } catch (Throwable t) {
            // Aetherium 0.1.3 and older draw them from their own wrapper, before the deferred features.
            aetheriumLevelSolidMissing = true;
            VFrameGen.LOGGER.info("Aetherium has no EntityPhases.levelSolid (older than 0.1.4); "
                    + "translucent entities stay where Aetherium draws them");
        }
    }

    private static java.lang.reflect.Method irisPipelineManager;
    private static java.lang.reflect.Method irisPipelineNullable;
    private static java.lang.reflect.Field irisRenderTargets;
    private static java.lang.reflect.Method irisNoTranslucents;
    private static boolean irisDepthLookupFailed;

    /**
     * The shader pack's depth from before translucents (what packs read as depthtex1), or null.
     * Iris internals, so looked up by reflection and given up on quietly if they change.
     */
    public static com.mojang.renderpearl.api.textures.GpuTexture irisDepthNoTranslucents() {
        if (!IRIS || irisDepthLookupFailed) return null;
        try {
            if (irisRenderTargets == null) {
                irisPipelineManager = Class.forName("net.irisshaders.iris.Iris").getMethod("getPipelineManager");
                irisPipelineNullable = Class.forName("net.irisshaders.iris.pipeline.PipelineManager").getMethod("getPipelineNullable");
                Class<?> irisPipeline = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
                irisRenderTargets = irisPipeline.getDeclaredField("renderTargets");
                irisRenderTargets.setAccessible(true);
                irisNoTranslucents = Class.forName("net.irisshaders.iris.targets.RenderTargets")
                        .getMethod("getDepthTextureNoTranslucents");
            }
            Object pipeline = irisPipelineNullable.invoke(irisPipelineManager.invoke(null));
            if (!irisRenderTargets.getDeclaringClass().isInstance(pipeline)) return null;
            Object targets = irisRenderTargets.get(pipeline);
            return targets == null ? null : (com.mojang.renderpearl.api.textures.GpuTexture) irisNoTranslucents.invoke(targets);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            irisDepthLookupFailed = true;
            VFrameGen.LOGGER.warn("Could not read Iris' depth before translucents; blocks behind water may shake with shaders", e);
            return null;
        }
    }

    private static java.lang.reflect.Field irisWorldTargets, irisPlans;
    private static java.lang.reflect.Method irisPlanTargets, irisPlanNames, irisPlanProgram, irisAttachment, irisTargetIndex,
            irisTargetAlt, irisTargetGet, irisTargetView;
    private static Object irisTranslucentPhase;
    private static boolean irisSceneLookupFailed;

    /**
     * The picture the shader pack draws translucent terrain into (the first output of its water program), or null.
     * Iris internals, as above.
     */
    static com.mojang.renderpearl.api.textures.GpuTextureView irisTranslucentScene() {
        if (!IRIS || irisSceneLookupFailed || irisDepthNoTranslucents() == null) return null;
        try {
            Object pipeline = irisPipelineNullable.invoke(irisPipelineManager.invoke(null));
            if (irisWorldTargets == null) {
                String targets = "net.irisshaders.iris.targets.";
                Class<?> phase = Class.forName(targets + "WorldRenderTargets$Phase"), plan = Class.forName(targets + "ColorAttachmentPlan"),
                        target = Class.forName(targets + "ColorAttachmentPlan$Target");
                for (Object p : phase.getEnumConstants()) if (((Enum<?>) p).name().equals("TRANSLUCENT")) irisTranslucentPhase = p;
                irisPlans = Class.forName(targets + "WorldRenderTargets").getDeclaredField("plans");
                irisPlans.setAccessible(true);
                irisPlanTargets = plan.getMethod("targets");
                irisPlanNames = plan.getMethod("programNames");
                irisPlanProgram = plan.getMethod("program", String.class);
                irisAttachment = Class.forName(targets + "ColorAttachmentPlan$Program").getMethod("attachment", int.class);
                irisTargetIndex = target.getMethod("index");
                irisTargetAlt = target.getMethod("alt");
                irisTargetGet = Class.forName(targets + "RenderTargets").getMethod("get", int.class);
                irisTargetView = Class.forName(targets + "RenderTarget").getMethod("getTextureView", boolean.class, boolean.class);
                java.lang.reflect.Field world = irisRenderTargets.getDeclaringClass().getDeclaredField("worldTargets");
                world.setAccessible(true);
                irisWorldTargets = world;
            }
            Object plans = ((java.util.Map<?, ?>) irisPlans.get(irisWorldTargets.get(pipeline))).get(irisTranslucentPhase);
            if (plans == null) return null;
            // Sodium's terrain where it draws the terrain, else the game's.
            for (String wanted : new String[]{"sodium_terrain_translucent", "terrain_translucent"}) {
                for (Object plan : (java.util.List<?>) plans) {
                    for (Object name : (java.util.Set<?>) irisPlanNames.invoke(plan)) {
                        String n = ((String) name).toLowerCase(java.util.Locale.ROOT);
                        if (!n.contains(wanted) || n.contains("shadow")) continue;
                        int at = (int) irisAttachment.invoke(irisPlanProgram.invoke(plan, name), 0);
                        java.util.List<?> targets = (java.util.List<?>) irisPlanTargets.invoke(plan);
                        if (at < 0 || at >= targets.size()) continue;
                        Object target = irisTargetGet.invoke(irisRenderTargets.get(pipeline), (int) irisTargetIndex.invoke(targets.get(at)));
                        return target == null ? null : (com.mojang.renderpearl.api.textures.GpuTextureView)
                                irisTargetView.invoke(target, (boolean) irisTargetAlt.invoke(targets.get(at)), false);
                    }
                }
            }
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            irisSceneLookupFailed = true;
            VFrameGen.LOGGER.warn("Could not read the shader pack's scene; glass and ice may tear with shaders", e);
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Xaero's Minimap
    // ---------------------------------------------------------------------------------------------

    private static final boolean XAERO_MINIMAP = FabricLoader.getInstance().isModLoaded("xaerominimap");
    private static boolean xaeroLookupFailed;
    private static Object xaeroModule;
    private static java.lang.reflect.Method xaeroCurrentSession, xaeroProcessor, xaeroZoom, xaeroEnlarged, xaeroRenderState,
            xaeroSize, xaeroProcessorSize, xaeroMinimapScale, xaeroNorthLocked, xaeroConfigs, xaeroClientConfig, xaeroEffective;
    private static Object xaeroShapeOption;

    static boolean xaeroMinimapLoaded() {
        return XAERO_MINIMAP;
    }

    /**
     * The minimap as Xaero's Minimap last laid it out: out = x0, y0, x1, y1 (GUI units), PIP scale,
     * minimap scale, size, zoom, enlarged (1/0), north locked (1/0). False when it is not shown or
     * can't be read.
     */
    static boolean xaeroMinimapState(float[] out) {
        if (!XAERO_MINIMAP || xaeroLookupFailed) return false;
        try {
            if (xaeroModule == null) {
                Class<?> modules = Class.forName("xaero.hud.minimap.BuiltInHudModules");
                xaeroModule = modules.getField("MINIMAP").get(null);
                xaeroCurrentSession = xaeroModule.getClass().getMethod("getCurrentSession");
                Class<?> session = Class.forName("xaero.hud.minimap.module.MinimapSession");
                xaeroProcessor = session.getMethod("getProcessor");
                Class<?> processor = Class.forName("xaero.common.minimap.MinimapProcessor");
                xaeroZoom = processor.getMethod("getMinimapZoom");
                xaeroProcessorSize = processor.getMethod("getMinimapSize");
                xaeroEnlarged = processor.getMethod("isEnlargedMap");
                xaeroRenderState = processor.getMethod("getRenderState");
                Class<?> state = Class.forName("xaero.hud.minimap.render.MinimapPipRenderState");
                xaeroSize = state.getMethod("getSize");
                xaeroMinimapScale = state.getMethod("getMinimapScale");
                xaeroNorthLocked = Class.forName("xaero.hud.minimap.config.util.MinimapConfigClientUtils")
                        .getMethod("getEffectiveNorthLocked", int.class, int.class);
                Class<?> hudMod = Class.forName("xaero.common.HudMod");
                xaeroConfigs = hudMod.getMethod("getHudConfigs");
                xaeroClientConfig = xaeroConfigs.getReturnType().getMethod("getClientConfigManager");
                xaeroShapeOption = Class.forName("xaero.hud.minimap.common.config.option.MinimapProfiledConfigOptions")
                        .getField("SHAPE").get(null);
                xaeroEffective = xaeroClientConfig.getReturnType().getMethod("getEffective",
                        Class.forName("xaero.lib.common.config.option.ConfigOption"));
            }
            Object session = xaeroCurrentSession.invoke(xaeroModule);
            if (session == null) return false;
            Object processor = xaeroProcessor.invoke(session);
            if (processor == null) return false;
            Object state = xaeroRenderState.invoke(processor);
            if (!(state instanceof net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState pip)) return false;
            out[0] = pip.x0();
            out[1] = pip.y0();
            out[2] = pip.x1();
            out[3] = pip.y1();
            out[4] = pip.scale();
            out[5] = (Float) xaeroMinimapScale.invoke(state);
            out[6] = (Integer) xaeroSize.invoke(state);
            out[7] = (float) (double) (Double) xaeroZoom.invoke(processor);
            out[8] = (Boolean) xaeroEnlarged.invoke(processor) ? 1f : 0f;
            // As Xaero decides it when drawing (MinimapRenderer.renderMinimap): from the size and shape.
            Object mod = Class.forName("xaero.common.HudMod").getField("INSTANCE").get(null);
            Object shape = xaeroEffective.invoke(xaeroClientConfig.invoke(xaeroConfigs.invoke(mod)), xaeroShapeOption);
            // Exactly the call Xaero makes (MinimapRenderer.renderMinimap): the processor's own size over 2 (the
            // pip state's size is not the same number, and a large square map is north locked from 180 up).
            out[9] = (Boolean) xaeroNorthLocked.invoke(null, (Integer) xaeroProcessorSize.invoke(processor) / 2, (Integer) shape) ? 1f : 0f;
            // 1: a round map (Xaero's shape 1); its corners hold no picture.
            out[10] = (Integer) shape == 1 ? 1f : 0f;
            return true;
        } catch (Throwable t) {
            xaeroLookupFailed = true;
            VFrameGen.LOGGER.warn("Xaero's Minimap is installed but its minimap could not be read; its minimap won't move in generated frames", t);
            return false;
        }
    }
}
