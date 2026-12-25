package io.github.jmlambo.vframegen;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** Settings, stored in config/vframegen.properties. */
public final class FrameGenConfig {
    public enum Mode { INTERPOLATED, LOW_LATENCY }
    public enum DepthMode { AUTO, DEPTH, ROTATION_ONLY }
    public enum Pacing { OFF, BALANCED }
    public enum Upscaler { BICUBIC, EDGE_ADAPTIVE, TEMPORAL }
    /** How generated frames are upscaled while the real frames use the Temporal upscaler. */
    public enum GeneratedUpscaler { FULL_RESOLUTION, BICUBIC, EDGE_ADAPTIVE }
    public enum AntiAliasingMode { OFF, FXAA, SMAA }
    /** Look of the settings screen. */
    public enum ConfigStyle { VANILLA, MODERN }

    public static final int MAX_MULTIPLIER = 6;
    /** Adaptive mode may go further than a fixed multiplier, for very low real frame rates. */
    public static final int ADAPTIVE_MAX_MULTIPLIER = 8;
    /** Vanilla's frame limiter only applies limits below 260 (260 means unlimited). */
    public static final int MAX_TARGET_FPS = 250;

    /** The most frames shown per real frame with these settings (sizes the swapchain). */
    public int maxFramesPerReal() {
        return adaptive ? ADAPTIVE_MAX_MULTIPLIER : Math.clamp(multiplier, 2, MAX_MULTIPLIER);
    }

    public boolean enabled = true;
    public int multiplier = 2;
    public boolean adaptive = false;
    public int targetFps = 120;
    public Mode mode = Mode.INTERPOLATED;
    public boolean disableWhileScreenOpen = true;
    public DepthMode depthMode = DepthMode.AUTO;
    public Pacing pacing = Pacing.BALANCED;
    public double maxCameraJumpBlocks = 4.0;
    public double maxCameraTurnDegrees = 45.0;
    public int maxRealFrameAgeMs = 100;
    public float guiDiffThreshold = 0.004f;
    public float sharpness = 0.0f;
    public AntiAliasingMode antiAliasing = AntiAliasingMode.OFF;
    public int antiAliasingQuality = 3;
    public boolean motionBlur = false;
    public float motionBlurStrength = 0.5f;
    public double renderScale = 1.0;
    public boolean dynamicRenderScale = false;
    /** A fresh install: FirstRunSetup still has to pick a preset. Off for configs from before it existed. */
    public boolean firstRunPending = true;
    public boolean autoCap = true;
    public boolean presentThread = true;
    public boolean allowVsync = false;
    public int displayHz = 0;
    public double upscaleSharpness = 0.5;
    public Upscaler upscaler = Upscaler.BICUBIC;
    public ConfigStyle configStyle = ConfigStyle.VANILLA;
    public GeneratedUpscaler generatedUpscaler = GeneratedUpscaler.EDGE_ADAPTIVE;
    public boolean debugTint = false;
    public boolean debugCaptures = false;
    public boolean debugFrameLog = false;
    public boolean debugOpticalFlow = false;
    public boolean opticalFlow = true;
    public boolean entityRotation = true;
    // Off until CompatAuto turns them on (autoCompat) or the player does; configs from before that existed
    // keep what they had (see load()).
    public boolean xaeroMinimapRotation = false;
    public boolean kangetsuLyricMotion = false;
    public boolean xaeroWaypointMotion = false;
    public boolean overlayApiMotion = false;
    public boolean autoCompat = true;
    /** Mods CompatAuto has already dealt with (comma separated), so it runs once per mod and never overrides the player later. */
    public String announcedCompat = "";
    // EXPERIMENT: detect world-anchored HUD of any mod from the GUI layers (no per-mod hook). Off.
    public boolean autoHudMotion = true;
    public boolean thirdPersonSmartLockBox = true;
    public boolean debugStatsLog = false;
    public boolean debugPacingLog = false;
    public boolean debugStallLog = false;

    private static final String HEADER = """
            VFrameGen settings. Toggle in game with the key bound under Controls -> VFrameGen (F9 by default).

            enabled                 generate frames between real frames.
            multiplier              2 to 6: frames shown per real frame (2 = one generated frame per
                                    real one). Costs GPU time per extra frame, no extra VRAM.
            adaptive                instead of a fixed multiplier, pick frames per real frame (1 to 8)
                                    to reach targetFps. Real frames are capped at targetFps.
            targetFps               30 to 250: frames per second shown in adaptive mode.
            disableWhileScreenOpen  only generate while no menu or inventory is open.
            mode                    INTERPOLATED or LOW_LATENCY. INTERPOLATED holds each real frame back by
                                    one frame and builds the in-between frames from both neighbours: no
                                    smearing at the screen edges, even pacing, about one real frame more
                                    input lag. LOW_LATENCY builds them from the last real frame only.
            depthMode               AUTO, DEPTH or ROTATION_ONLY. DEPTH reprojects with the depth buffer
                                    (correct parallax when moving). ROTATION_ONLY ignores depth: exact for
                                    turning, approximate for moving. AUTO is DEPTH; ROTATION_ONLY is a
                                    fallback for shader packs whose depth buffer does not match.
            pacing                  OFF or BALANCED. BALANCED holds the generated frame back to the middle
                                    of the real-frame interval when the GPU is the bottleneck anyway.
            maxCameraJumpBlocks     show no generated frame across a camera jump larger than this (teleports).
            maxCameraTurnDegrees    show no generated frame when the camera turned more than this in one frame.
            maxRealFrameAgeMs       below this real frame rate (in ms per frame) generation pauses.
            guiDiffThreshold        how different a pixel must be after the GUI pass to count as GUI.
            sharpness               unsharp mask applied to generated frames, 0 = off.
            antiAliasing            OFF, FXAA or SMAA on the world, before the GUI (most shader packs have their own).
                                    FXAA is the cheapest; SMAA keeps edges and textures sharper.
            antiAliasingQuality     1 (low) to 4 (ultra): higher finds fainter and longer edges, at more GPU time.
            motionBlur              camera motion blur on every frame shown, along that frame's own motion
                                    (turn the shader pack's motion blur off: it ghosts with frame generation).
            motionBlurStrength      0.1 to 1.0: blur length as a fraction of the time between shown frames.
            displayHz               refresh rate the auto cap divides (0 = ask the system; some virtual
                                    displays report 60 Hz when they run faster).
            allowVsync              keep VSync on with frame generation (set when you confirm turning it
                                    on; otherwise VSync is turned off, since it makes frames stutter).
            presentThread           Vulkan: show frames from a thread of their own, each at its exact time
                                    (needs a restart to change). No frame cap needed.
            autoCap                 with Max Framerate unlimited, cap real frames at the display's refresh
                                    rate / multiplier while frames are generated, so there is always
                                    idle time to show generated frames evenly in.
            renderScale             0.5 to 1.0: the world (and shader pack) renders at this fraction of the
                                    window size and is upscaled; the GUI stays at full resolution.
                                    0.75 shades about 56% of the pixels.
            firstRunPending         true on a fresh install: the first few seconds in a world are measured and a
                                    preset and target frame rate are picked. Set it to true to run that again.
            dynamicRenderScale      lower the render scale (50% to 100%, renderScale unused) when real frames are
                                    too slow for targetFps (half of it while frame generation is on, or targetFps /
                                    multiplier with a fixed multiplier), and raise it again with room to spare.
            configStyle             VANILLA (default) or MODERN: the look of the settings screen.
            upscaler                BICUBIC, EDGE_ADAPTIVE or TEMPORAL. BICUBIC: Catmull-Rom with contrast-adaptive
                                    sharpening. EDGE_ADAPTIVE: FSR 1 style (EASU + RCAS), sharper
                                    edges without jaggies, a little more GPU time. TEMPORAL: builds
                                    full-resolution detail from several jittered frames (also
                                    anti-aliases, even at 100% render scale; FXAA/SMAA are skipped);
                                    edge-adaptive while a shader pack is on.
            generatedUpscaler       FULL_RESOLUTION, BICUBIC or EDGE_ADAPTIVE, only with the TEMPORAL upscaler
                                    (which generated frames can't use): below 100% render scale,
                                    generated frames are drawn at the render scale and upscaled
                                    with this, or drawn at full resolution (the most GPU time).
                                    With BICUBIC or EDGE_ADAPTIVE they use the same upscaler as
                                    the real frames.
            upscaleSharpness        0 to 1: contrast-adaptive sharpening after the upscale.
            debugTint               tint generated frames magenta, to see which frames are generated.
            debugCaptures           F8 (or the controller button) saves the next frames as images.
            debugFrameLog           keep a log of the last ~10 s of presented frames; F8 saves it too.
            opticalFlow             (beta) interpolated mode: measure how the picture moved between real
                                    frames, so generated frames also follow what depth alone cannot (limbs,
                                    particles, water, animated textures). NVIDIA RTX on Vulkan uses its optical
                                    flow hardware; other GPUs measure it with shaders (experimental).
            entityRotation          (on by default) interpolated mode: generated frames redraw nearby
                                    moving mobs part by part (head, legs, body), each where it is in between
                                    the real frames. Works with model mods and shader packs.
            entityRotationSwitchedOn (kept by VFrameGen) entityRotation has been turned on once for a config from
                                    when it was off by default. After that it stays the way you set it.
            autoCompat              the first time a mod VFrameGen has smooth-motion support for is found (Kangetsu
                                    Lyrics, Xaero's Minimap, a mod using the overlay API), turn its smooth-motion
                                    setting on and say so in a toast. Once per mod; never again after you change it.
                                    Off: nothing is turned on for you.
            announcedCompat         (kept by VFrameGen) the mods autoCompat has already dealt with
            xaeroMinimapRotation    with Xaero's Minimap: generated frames turn its rotating minimap with the
                                    camera, so it turns as smoothly as the world (otherwise it keeps the real
                                    frame's picture). Only the map's picture is turned, icons on it included.
            kangetsuLyricMotion     with Kangetsu Lyrics: generated frames move the lyrics drawn in the world along
                                    their own path between real frames (otherwise they step at the real frame rate).
            overlayApiMotion        with other HUD mods that ask VFrameGen (through its overlay API) to keep their
                                    in-world labels moving: generated frames move them with the camera (otherwise
                                    they step at the real frame rate). Does not affect Kangetsu or Xaero above.
            autoHudMotion           frame generation finds in-world HUD of any mod on its own, by watching what
                                    follows the camera, and moves it smoothly (otherwise it steps at the real
                                    frame rate). On by default.
            xaeroWaypointMotion     with Xaero's Minimap: generated frames move the waypoint labels drawn in the world
                                    (icon, name, distance) with the camera (otherwise they step at the real frame rate).
            thirdPersonSmartLockBox third person: the area around your player where its pixels are kept still is wide
                                    (arms, sword); when another mob or player is inside it, it shrinks for that
                                    frame so that one is not kept still too (off: always wide).
            debugOpticalFlow        interpolated mode: measure optical flow even when it is not used; F8 saves
                                    it as an image
                                    (F8 captures need debugCaptures on).
            debugStatsLog           every 5 s, log frame rates, timings and why frames were skipped.
            debugPacingLog          every second, log how evenly frames reached the screen.
            debugStallLog           log a breakdown of every game loop that took over 35 ms.
            """;

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("vframegen.properties");
    }

    public static FrameGenConfig load() {
        FrameGenConfig c = new FrameGenConfig();
        Path p = path();
        boolean readFailed = false;
        if (!Files.exists(p) && !Files.notExists(p)) {
            // Can't tell whether it exists (e.g. no access): not a fresh install, and not ours to replace.
            VFrameGen.LOGGER.warn("Could not check {}, using defaults; a copy is kept before settings are saved over it", p);
            c.firstRunPending = false;
            c.backupBeforeSave = true;
            return c;
        }
        if (Files.exists(p)) {
            // An existing config, even one that can't be read, is never replaced by first-run setup.
            c.firstRunPending = false;
            Properties props = new Properties();
            boolean legacy = false;
            try (Reader r = Files.newBufferedReader(p)) {
                props.load(r);
                // A config from before autoCompat existed: keep the compat switches as they were (on by
                // default back then) and don't announce anything for mods that were already supported.
                legacy = props.getProperty("announcedCompat") == null;
                c.enabled = bool(props, "enabled", c.enabled);
                c.multiplier = Math.clamp((int) dbl(props, "multiplier", c.multiplier), 2, MAX_MULTIPLIER);
                c.adaptive = bool(props, "adaptive", c.adaptive);
                c.targetFps = Math.clamp((int) dbl(props, "targetFps", c.targetFps), 30, MAX_TARGET_FPS);
                c.disableWhileScreenOpen = bool(props, "disableWhileScreenOpen", c.disableWhileScreenOpen);
                c.mode = enumOf(props, "mode", c.mode, Mode.class);
                c.depthMode = enumOf(props, "depthMode", c.depthMode, DepthMode.class);
                c.pacing = enumOf(props, "pacing", c.pacing, Pacing.class);
                c.maxCameraJumpBlocks = dbl(props, "maxCameraJumpBlocks", c.maxCameraJumpBlocks);
                c.maxCameraTurnDegrees = dbl(props, "maxCameraTurnDegrees", c.maxCameraTurnDegrees);
                c.maxRealFrameAgeMs = (int) dbl(props, "maxRealFrameAgeMs", c.maxRealFrameAgeMs);
                c.guiDiffThreshold = (float) dbl(props, "guiDiffThreshold", c.guiDiffThreshold);
                c.sharpness = (float) dbl(props, "sharpness", c.sharpness);
                // Older versions stored true/false (true was FXAA).
                String aa = props.getProperty("antiAliasing", "").trim();
                c.antiAliasing = aa.equalsIgnoreCase("true") ? AntiAliasingMode.FXAA : aa.equalsIgnoreCase("false")
                        ? AntiAliasingMode.OFF : enumOf(props, "antiAliasing", c.antiAliasing, AntiAliasingMode.class);
                c.antiAliasingQuality = (int) Math.clamp(dbl(props, "antiAliasingQuality", c.antiAliasingQuality), 1, 4);
                c.motionBlur = bool(props, "motionBlur", c.motionBlur);
                c.motionBlurStrength = (float) Math.clamp(dbl(props, "motionBlurStrength", c.motionBlurStrength), 0.1, 1.0);
                c.debugTint = bool(props, "debugTint", c.debugTint);
                c.debugCaptures = bool(props, "debugCaptures", c.debugCaptures);
                c.debugFrameLog = bool(props, "debugFrameLog", c.debugFrameLog);
                c.debugOpticalFlow = bool(props, "debugOpticalFlow", c.debugOpticalFlow);
                c.opticalFlow = bool(props, "opticalFlow", c.opticalFlow);
                // It was off by default at first, so every older config says false, chosen or not: on once.
                if (bool(props, "entityRotationSwitchedOn", false)) {
                    c.entityRotation = bool(props, "entityRotation", c.entityRotation);
                }
                c.xaeroMinimapRotation = bool(props, "xaeroMinimapRotation", legacy);
                c.kangetsuLyricMotion = bool(props, "kangetsuLyricMotion", legacy);
                c.xaeroWaypointMotion = bool(props, "xaeroWaypointMotion", legacy);
                c.overlayApiMotion = bool(props, "overlayApiMotion", legacy);
                c.autoCompat = bool(props, "autoCompat", c.autoCompat);
                c.announcedCompat = props.getProperty("announcedCompat", "").trim();
                if (legacy) c.announcedCompat = CompatAuto.ALL;
                c.autoHudMotion = bool(props, "autoHudMotion", c.autoHudMotion);
                c.thirdPersonSmartLockBox = bool(props, "thirdPersonSmartLockBox", c.thirdPersonSmartLockBox);
                c.debugStatsLog = bool(props, "debugStatsLog", c.debugStatsLog);
                c.debugPacingLog = bool(props, "debugPacingLog", c.debugPacingLog);
                c.debugStallLog = bool(props, "debugStallLog", c.debugStallLog);
                c.autoCap = bool(props, "autoCap", c.autoCap);
                c.presentThread = bool(props, "presentThread", c.presentThread);
                c.allowVsync = bool(props, "allowVsync", c.allowVsync);
                c.displayHz = Math.max(0, Math.min(500, (int) dbl(props, "displayHz", c.displayHz)));
                c.renderScale = Math.clamp(dbl(props, "renderScale", c.renderScale), 0.5, 1.0);
                c.dynamicRenderScale = bool(props, "dynamicRenderScale", c.dynamicRenderScale);
                c.firstRunPending = bool(props, "firstRunPending", false);
                c.upscaler = enumOf(props, "upscaler", c.upscaler, Upscaler.class);
                c.configStyle = enumOf(props, "configStyle", c.configStyle, ConfigStyle.class);
                c.generatedUpscaler = enumOf(props, "generatedUpscaler", c.generatedUpscaler, GeneratedUpscaler.class);
                c.upscaleSharpness = Math.clamp(dbl(props, "upscaleSharpness", c.upscaleSharpness), 0.0, 1.0);
            } catch (IOException | RuntimeException e) {
                VFrameGen.LOGGER.warn("Could not read {}, using defaults; a copy is kept before settings are saved over it", p, e);
                readFailed = true;
                c.backupBeforeSave = true;
            }
        }
        if (!readFailed) c.save();
        return c;
    }

    /**
     * The file on disk could not be read (or checked) at load: keep a copy of it before the first
     * save replaces it, so nothing is lost. If the copy can't be made, that save is skipped.
     */
    private transient boolean backupBeforeSave;

    public void save() {
        if (backupBeforeSave) {
            Path p = path();
            try {
                if (!Files.notExists(p)) {
                    String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                    Path backup = p.resolveSibling(p.getFileName() + ".broken-" + stamp);
                    Files.copy(p, backup, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                    VFrameGen.LOGGER.warn("{} could not be read; kept a copy as {} before saving", p, backup.getFileName());
                }
                backupBeforeSave = false;
            } catch (IOException | RuntimeException e) {
                VFrameGen.LOGGER.warn("Could not back up the unreadable {}; not saving over it", p, e);
                return;
            }
        }
        java.util.TreeMap<String, String> values = new java.util.TreeMap<>();
        values.put("enabled", Boolean.toString(enabled));
        values.put("multiplier", Integer.toString(multiplier));
        values.put("adaptive", Boolean.toString(adaptive));
        values.put("targetFps", Integer.toString(targetFps));
        values.put("disableWhileScreenOpen", Boolean.toString(disableWhileScreenOpen));
        values.put("mode", mode.name());
        values.put("depthMode", depthMode.name());
        values.put("pacing", pacing.name());
        values.put("maxCameraJumpBlocks", Double.toString(maxCameraJumpBlocks));
        values.put("maxCameraTurnDegrees", Double.toString(maxCameraTurnDegrees));
        values.put("maxRealFrameAgeMs", Integer.toString(maxRealFrameAgeMs));
        values.put("guiDiffThreshold", Float.toString(guiDiffThreshold));
        values.put("sharpness", Float.toString(sharpness));
        values.put("antiAliasing", antiAliasing.name());
        values.put("antiAliasingQuality", Integer.toString(antiAliasingQuality));
        values.put("motionBlur", Boolean.toString(motionBlur));
        values.put("motionBlurStrength", Float.toString(motionBlurStrength));
        values.put("debugTint", Boolean.toString(debugTint));
        values.put("debugCaptures", Boolean.toString(debugCaptures));
        values.put("debugFrameLog", Boolean.toString(debugFrameLog));
        values.put("debugOpticalFlow", Boolean.toString(debugOpticalFlow));
        values.put("opticalFlow", Boolean.toString(opticalFlow));
        values.put("entityRotation", Boolean.toString(entityRotation));
        values.put("entityRotationSwitchedOn", "true");
        values.put("xaeroMinimapRotation", Boolean.toString(xaeroMinimapRotation));
        values.put("kangetsuLyricMotion", Boolean.toString(kangetsuLyricMotion));
        values.put("xaeroWaypointMotion", Boolean.toString(xaeroWaypointMotion));
        values.put("overlayApiMotion", Boolean.toString(overlayApiMotion));
        values.put("autoCompat", Boolean.toString(autoCompat));
        values.put("announcedCompat", announcedCompat);
        values.put("autoHudMotion", Boolean.toString(autoHudMotion));
        values.put("thirdPersonSmartLockBox", Boolean.toString(thirdPersonSmartLockBox));
        values.put("debugStatsLog", Boolean.toString(debugStatsLog));
        values.put("debugPacingLog", Boolean.toString(debugPacingLog));
        values.put("debugStallLog", Boolean.toString(debugStallLog));
        values.put("autoCap", Boolean.toString(autoCap));
        values.put("presentThread", Boolean.toString(presentThread));
        values.put("allowVsync", Boolean.toString(allowVsync));
        values.put("displayHz", Integer.toString(displayHz));
        values.put("renderScale", Double.toString(renderScale));
        values.put("dynamicRenderScale", Boolean.toString(dynamicRenderScale));
        values.put("firstRunPending", Boolean.toString(firstRunPending));
        values.put("upscaleSharpness", Double.toString(upscaleSharpness));
        values.put("upscaler", upscaler.name());
        values.put("configStyle", configStyle.name());
        values.put("generatedUpscaler", generatedUpscaler.name());
        StringBuilder out = new StringBuilder();
        for (String line : HEADER.split("\n", -1)) {
            out.append(line.isEmpty() ? "#" : "# " + line).append('\n');
        }
        values.forEach((k, v) -> out.append(k).append('=').append(v).append('\n'));
        try {
            Files.createDirectories(path().getParent());
            Path tmp = path().resolveSibling(path().getFileName() + ".tmp");
            Files.writeString(tmp, out);
            try {
                Files.move(tmp, path(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, path(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            VFrameGen.LOGGER.warn("Could not write {}", path(), e);
        }
    }

    private static boolean bool(Properties p, String k, boolean def) {
        String v = p.getProperty(k);
        return v == null ? def : Boolean.parseBoolean(v.trim());
    }

    private static double dbl(Properties p, String k, double def) {
        String v = p.getProperty(k);
        if (v == null) return def;
        try {
            double d = Double.parseDouble(v.trim());
            return Double.isFinite(d) ? d : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static <E extends Enum<E>> E enumOf(Properties p, String k, E def, Class<E> type) {
        String v = p.getProperty(k);
        if (v == null) return def;
        try {
            return Enum.valueOf(type, v.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return def;
        }
    }
}
