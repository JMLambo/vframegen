package io.github.jmlambo.vframegen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * VFrameGen's own settings screen (no other mod needed). Tabs on top, a scrolling list of settings,
 * Done / Cancel / Reset / Style at the bottom. Nothing is written until Done. Two looks: MODERN and VANILLA.
 */
final class ConfigScreen extends Screen {
    private static final int ROW_H = 24;
    private static final int OFFSCREEN_Y = -10000;
    private static final int ACCENT = 0xFF5B9DFF;

    /** One pending value. */
    private static final class Opt<T> {
        T v;
        final T def;
        Opt(T v, T def) {
            this.v = v;
            this.def = def;
        }
    }

    private record Entry(String key, Supplier<AbstractWidget> make, BooleanSupplier enabled) {
    }

    private final Screen parent;
    private final FrameGenConfig cfg = VFrameGen.config();
    private final FrameGenConfig def = new FrameGenConfig();
    private final List<String> tabNames = new ArrayList<>();
    private final List<List<Entry>> tabs = new ArrayList<>();
    private final List<Runnable> commits = new ArrayList<>();
    private final List<Runnable> resets = new ArrayList<>();
    private final List<Entry> pageEntries = new ArrayList<>();
    private final List<AbstractWidget> pageWidgets = new ArrayList<>();
    private final Presets.Preset presetAtOpen;
    private final Opt<Presets.Preset> preset;
    private FrameGenConfig.ConfigStyle style = cfg.configStyle;
    private int tab;
    private int scrollRows;
    private int listTop, listBottom, listLeft, listWidth;

    ConfigScreen(Screen parent) {
        super(Component.translatable("vframegen.config.title"));
        this.parent = parent;
        presetAtOpen = Presets.match(cfg);
        preset = new Opt<>(presetAtOpen, presetAtOpen);
        build();
    }

    static Screen create(Screen parent) {
        return new ConfigScreen(parent);
    }

    private boolean modern() {
        return style == FrameGenConfig.ConfigStyle.MODERN;
    }

    // ---- settings -------------------------------------------------------------------------

    private void build() {
        Opt<Boolean> enabled = bool(cfg.enabled, def.enabled, v -> cfg.enabled = v);
        Opt<Boolean> adaptive = bool(cfg.adaptive, def.adaptive, v -> cfg.adaptive = v);
        Opt<Boolean> dynamic = bool(cfg.dynamicRenderScale, def.dynamicRenderScale, v -> cfg.dynamicRenderScale = v);
        Opt<FrameGenConfig.Upscaler> upscaler = opt(cfg.upscaler, def.upscaler, v -> cfg.upscaler = v);
        Opt<Boolean> motionBlur = bool(cfg.motionBlur, def.motionBlur, v -> cfg.motionBlur = v);
        // Reset shows the preset the default settings match.
        resets.add(() -> preset.v = Presets.match(def));

        // General
        newTab("general");
        add("preset", cycle("preset", preset, Presets.Preset.values(), v -> Component.translatable("vframegen.config.preset." + low(v))), () -> true);
        add("enabled", toggle("enabled", enabled), () -> true);
        add("multiplier", slider("multiplier", opt(cfg.multiplier * 1.0, def.multiplier * 1.0, v -> cfg.multiplier = (int) Math.round(v)),
                2, FrameGenConfig.MAX_MULTIPLIER, 1, v -> Component.literal(Math.round(v) + "x")), () -> !adaptive.v);
        add("adaptive", toggle("adaptive", adaptive), () -> true);
        add("targetFps", slider("targetFps", opt(cfg.targetFps * 1.0, def.targetFps * 1.0, v -> cfg.targetFps = (int) Math.round(v)),
                30, FrameGenConfig.MAX_TARGET_FPS, 1, v -> Component.literal(Math.round(v) + " fps")), () -> adaptive.v || dynamic.v);
        add("mode", cycle("mode", opt(cfg.mode, def.mode, v -> cfg.mode = v), FrameGenConfig.Mode.values(),
                v -> Component.translatable("vframegen.config.mode." + low(v))), () -> true);
        add("depthMode", cycle("depthMode", opt(cfg.depthMode, def.depthMode, v -> cfg.depthMode = v), FrameGenConfig.DepthMode.values(),
                v -> Component.translatable("vframegen.config.depthMode." + low(v))), () -> true);
        add("pacing", cycle("pacing", opt(cfg.pacing, def.pacing, v -> cfg.pacing = v), FrameGenConfig.Pacing.values(),
                v -> Component.translatable("vframegen.config.pacing." + low(v))), () -> true);
        add("presentThread", toggle("presentThread", bool(cfg.presentThread, def.presentThread, v -> cfg.presentThread = v)), () -> true);
        add("autoCap", toggle("autoCap", bool(cfg.autoCap, def.autoCap, v -> cfg.autoCap = v)), () -> true);
        // Starts at the detected refresh rate; left there it stays automatic (0 in the file).
        int hz = FrameGenerator.detectedRefreshHz(Minecraft.getInstance());
        add("displayHz", slider("displayHz", opt((cfg.displayHz > 0 ? cfg.displayHz : hz) * 1.0, hz * 1.0,
                        v -> cfg.displayHz = Math.round(v) == hz ? 0 : (int) Math.round(v)),
                30, 500, 1, v -> Math.round(v) == hz ? Component.translatable("vframegen.config.displayHz.detected", hz)
                        : Component.literal(Math.round(v) + " Hz")), () -> true);
        add("disableWhileScreenOpen", toggle("disableWhileScreenOpen",
                bool(cfg.disableWhileScreenOpen, def.disableWhileScreenOpen, v -> cfg.disableWhileScreenOpen = v)), () -> true);

        // Upscaling
        newTab("upscaling");
        add("dynamicRenderScale", toggle("dynamicRenderScale", dynamic), () -> true);
        add("renderScale", slider("renderScale", opt(Math.round(cfg.renderScale * 100) * 1.0, Math.round(def.renderScale * 100) * 1.0,
                v -> cfg.renderScale = v / 100.0), 50, 100, 1, pct()), () -> !dynamic.v);
        add("upscaler", cycle("upscaler", upscaler, FrameGenConfig.Upscaler.values(),
                v -> Component.translatable("vframegen.config.upscaler." + low(v))), () -> true);
        add("generatedUpscaler", cycle("generatedUpscaler", opt(cfg.generatedUpscaler, def.generatedUpscaler, v -> cfg.generatedUpscaler = v),
                FrameGenConfig.GeneratedUpscaler.values(), v -> Component.translatable("vframegen.config.generatedUpscaler." + low(v))),
                () -> upscaler.v == FrameGenConfig.Upscaler.TEMPORAL);
        add("upscaleSharpness", slider("upscaleSharpness", opt(Math.round(cfg.upscaleSharpness * 100) * 1.0,
                Math.round(def.upscaleSharpness * 100) * 1.0, v -> cfg.upscaleSharpness = v / 100.0), 0, 100, 1, pct()), () -> true);

        // Limits
        newTab("limits");
        add("maxCameraJumpBlocks", slider("maxCameraJumpBlocks", opt(cfg.maxCameraJumpBlocks, def.maxCameraJumpBlocks,
                v -> cfg.maxCameraJumpBlocks = v), 0, 64, 0.5, v -> Component.literal(fmt(v))), () -> true);
        add("maxCameraTurnDegrees", slider("maxCameraTurnDegrees", opt(cfg.maxCameraTurnDegrees, def.maxCameraTurnDegrees,
                v -> cfg.maxCameraTurnDegrees = v), 0, 180, 1, v -> Component.literal(fmt(v))), () -> true);
        add("maxRealFrameAgeMs", slider("maxRealFrameAgeMs", opt(cfg.maxRealFrameAgeMs * 1.0, def.maxRealFrameAgeMs * 1.0,
                v -> cfg.maxRealFrameAgeMs = (int) Math.round(v)), 20, 250, 1, v -> Component.literal(Math.round(v) + " ms")), () -> true);

        // Quality
        newTab("quality");
        // Temporal upscaling anti-aliases on its own, except with a shader pack (spatial fallback).
        BooleanSupplier temporalAa = () -> Compat.shaderPackActive() || upscaler.v != FrameGenConfig.Upscaler.TEMPORAL;
        add("sharpness", slider("sharpness", opt(cfg.sharpness * 1.0, def.sharpness * 1.0, v -> cfg.sharpness = (float) (double) v),
                0, 2, 0.05, v -> Component.literal(String.format(Locale.ROOT, "%.2f", v))), () -> true);
        add("antiAliasing", cycle("antiAliasing", opt(cfg.antiAliasing, def.antiAliasing, v -> cfg.antiAliasing = v),
                FrameGenConfig.AntiAliasingMode.values(), v -> Component.translatable("vframegen.config.antiAliasing." + low(v))), temporalAa);
        add("antiAliasingQuality", slider("antiAliasingQuality", opt(cfg.antiAliasingQuality * 1.0, def.antiAliasingQuality * 1.0,
                v -> cfg.antiAliasingQuality = (int) Math.round(v)), 1, 4, 1,
                v -> Component.translatable("vframegen.config.antiAliasingQuality." + Math.round(v))), temporalAa);
        add("motionBlur", toggle("motionBlur", motionBlur), () -> true);
        add("motionBlurStrength", slider("motionBlurStrength", opt(Math.round(cfg.motionBlurStrength * 100) * 1.0,
                Math.round(def.motionBlurStrength * 100) * 1.0, v -> cfg.motionBlurStrength = (float) (v / 100.0)), 10, 100, 1, pct()),
                () -> motionBlur.v);
        // NVIDIA optical flow hardware where there is one, otherwise shader optical flow (experimental).
        add(OpticalFlow.settingTooltipKey(), "opticalFlow", toggle("opticalFlow", bool(cfg.opticalFlow, def.opticalFlow, v -> cfg.opticalFlow = v)),
                OpticalFlow::usable);
        add("entityRotation", toggle("entityRotation", bool(cfg.entityRotation, def.entityRotation, v -> cfg.entityRotation = v)), () -> true);
        add("thirdPersonSmartLockBox", toggle("thirdPersonSmartLockBox", bool(cfg.thirdPersonSmartLockBox, def.thirdPersonSmartLockBox,
                v -> cfg.thirdPersonSmartLockBox = v)), () -> true);
        add("autoCompat", toggle("autoCompat", bool(cfg.autoCompat, def.autoCompat, v -> cfg.autoCompat = v)), () -> true);
        if (Compat.xaeroMinimapLoaded()) {
            add("xaeroMinimapRotation", toggle("xaeroMinimapRotation", bool(cfg.xaeroMinimapRotation, def.xaeroMinimapRotation,
                    v -> cfg.xaeroMinimapRotation = v)), () -> true);
        }
        if (XaeroWaypoints.loaded()) {
            add("xaeroWaypointMotion", toggle("xaeroWaypointMotion", bool(cfg.xaeroWaypointMotion, def.xaeroWaypointMotion,
                    v -> cfg.xaeroWaypointMotion = v)), () -> true);
        }
        if (KangetsuCompat.loaded()) {
            add("kangetsuLyricMotion", toggle("kangetsuLyricMotion", bool(cfg.kangetsuLyricMotion, def.kangetsuLyricMotion,
                    v -> cfg.kangetsuLyricMotion = v)), () -> true);
        }
        if (io.github.jmlambo.vframegen.api.VFrameGenOverlays.hasThirdParty()) {
            add("overlayApiMotion", toggle("overlayApiMotion", bool(cfg.overlayApiMotion, def.overlayApiMotion,
                    v -> cfg.overlayApiMotion = v)), () -> true);
        }
        add("autoHudMotion", toggle("autoHudMotion", bool(cfg.autoHudMotion, def.autoHudMotion,
                v -> cfg.autoHudMotion = v)), () -> true);
        add("guiDiffThreshold", slider("guiDiffThreshold", opt(cfg.guiDiffThreshold * 1.0, def.guiDiffThreshold * 1.0,
                v -> cfg.guiDiffThreshold = (float) (double) v), 0, 0.5, 0.001,
                v -> Component.literal(String.format(Locale.ROOT, "%.3f", v))), () -> true);

        // Debug
        newTab("debug");
        add("debugTint", toggle("debugTint", bool(cfg.debugTint, def.debugTint, v -> cfg.debugTint = v)), () -> true);
        add("debugCaptures", toggle("debugCaptures", bool(cfg.debugCaptures, def.debugCaptures, v -> cfg.debugCaptures = v)), () -> true);
        add("debugFrameLog", toggle("debugFrameLog", bool(cfg.debugFrameLog, def.debugFrameLog, v -> cfg.debugFrameLog = v)), () -> true);
        if (OpticalFlow.available()) {
            add("debugOpticalFlow", toggle("debugOpticalFlow", bool(cfg.debugOpticalFlow, def.debugOpticalFlow, v -> cfg.debugOpticalFlow = v)), () -> true);
        }
        add("debugStatsLog", toggle("debugStatsLog", bool(cfg.debugStatsLog, def.debugStatsLog, v -> cfg.debugStatsLog = v)), () -> true);
        add("debugPacingLog", toggle("debugPacingLog", bool(cfg.debugPacingLog, def.debugPacingLog, v -> cfg.debugPacingLog = v)), () -> true);
        add("debugStallLog", toggle("debugStallLog", bool(cfg.debugStallLog, def.debugStallLog, v -> cfg.debugStallLog = v)), () -> true);
    }

    private static String low(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    private static String fmt(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }

    private static Function<Double, Component> pct() {
        return v -> Component.literal(Math.round(v) + "%");
    }

    private void newTab(String key) {
        tabNames.add(key);
        tabs.add(new ArrayList<>());
    }

    private <T> Opt<T> opt(T value, T defValue, java.util.function.Consumer<T> save) {
        Opt<T> o = new Opt<>(value, defValue);
        commits.add(() -> save.accept(o.v));
        resets.add(() -> o.v = o.def);
        return o;
    }

    private Opt<Boolean> bool(boolean value, boolean defValue, java.util.function.Consumer<Boolean> save) {
        return opt(value, defValue, save);
    }

    private void add(String key, Supplier<AbstractWidget> make, BooleanSupplier enabled) {
        add(key, key, make, enabled);
    }

    private void add(String tipKey, String key, Supplier<AbstractWidget> make, BooleanSupplier enabled) {
        tabs.get(tabs.size() - 1).add(new Entry(tipKey, make, enabled));
    }

    private Supplier<AbstractWidget> toggle(String key, Opt<Boolean> o) {
        return () -> new Cycle<>(this, label(key), o, new Boolean[]{false, true},
                v -> v ? Component.translatable("options.on") : Component.translatable("options.off"));
    }

    private <E> Supplier<AbstractWidget> cycle(String key, Opt<E> o, E[] values, Function<E, Component> name) {
        return () -> new Cycle<>(this, label(key), o, values, name);
    }

    private Supplier<AbstractWidget> slider(String key, Opt<Double> o, double min, double max, double step, Function<Double, Component> fmt) {
        return () -> new Slide(this, label(key), o, min, max, step, fmt);
    }

    private static Component label(String key) {
        return Component.translatable("vframegen.config." + key);
    }

    // ---- layout ---------------------------------------------------------------------------

    @Override
    protected void init() {
        listWidth = Math.min(modern() ? 330 : 310, width - 20);
        listLeft = (width - listWidth) / 2;
        listTop = 56;
        listBottom = height - 36;

        // Tabs
        int n = tabNames.size();
        int tw = Math.min(90, (width - 20) / n);
        int tx = (width - tw * n) / 2;
        for (int i = 0; i < n; i++) {
            final int idx = i;
            Component name = Component.translatable("vframegen.config." + tabNames.get(i));
            AbstractWidget b = new Tab(this, tx + i * tw, 26, tw, 20, name, i == tab, () -> {
                tab = idx;
                scrollRows = 0;
                rebuildWidgets();
            });
            addRenderableWidget(b);
        }

        // Footer
        int fw = Math.min(70, (width - 30) / 4);
        int fx = (width - (fw * 4 + 15)) / 2;
        int fy = height - 28;
        addRenderableWidget(footer(fx, fy, fw, Component.translatable("vframegen.config.style." + low(style)), () -> {
            style = style == FrameGenConfig.ConfigStyle.MODERN ? FrameGenConfig.ConfigStyle.VANILLA : FrameGenConfig.ConfigStyle.MODERN;
            rebuildWidgets();
        }));
        addRenderableWidget(footer(fx + fw + 5, fy, fw, Component.translatable("vframegen.config.reset"), () -> {
            resets.forEach(Runnable::run);
            rebuildWidgets();
        }));
        addRenderableWidget(footer(fx + (fw + 5) * 2, fy, fw, CommonComponents.GUI_CANCEL, this::onClose));
        addRenderableWidget(footer(fx + (fw + 5) * 3, fy, fw, CommonComponents.GUI_DONE, this::save));

        // Settings list: widgets are created once per page, shown only when fully in view.
        pageEntries.clear();
        pageWidgets.clear();
        for (Entry e : tabs.get(tab)) {
            AbstractWidget w = e.make().get();
            w.setTooltip(Tooltip.create(Component.translatable("vframegen.config." + e.key() + ".tooltip")));
            pageEntries.add(e);
            pageWidgets.add(w);
            addRenderableWidget(w);
        }
        layoutList();
    }

    private AbstractWidget footer(int x, int y, int w, Component text, Runnable r) {
        return new Tab(this, x, y, w, 20, text, false, r);
    }

    private int visibleRows() {
        return Math.max(1, (listBottom - listTop) / ROW_H);
    }

    private void layoutList() {
        int maxScroll = Math.max(0, pageWidgets.size() - visibleRows());
        scrollRows = Math.clamp(scrollRows, 0, maxScroll);
        for (int i = 0; i < pageWidgets.size(); i++) {
            AbstractWidget w = pageWidgets.get(i);
            int row = i - scrollRows;
            boolean shown = row >= 0 && row < visibleRows();
            w.setX(listLeft);
            w.setWidth(listWidth);
            // Rows out of view are moved off the screen rather than hidden, so keyboard focus can
            // still reach them; focusing one scrolls it into view (see setFocused).
            w.setY(shown ? listTop + row * ROW_H + 2 : OFFSCREEN_Y);
            w.active = pageEntries.get(i).enabled().getAsBoolean();
        }
    }

    /** A value changed: re-check what is greyed out. */
    void changed() {
        layoutList();
    }

    @Override
    public void setFocused(GuiEventListener listener) {
        super.setFocused(listener);
        int i = listener instanceof AbstractWidget w ? pageWidgets.indexOf(w) : -1;
        if (i < 0) return;
        if (i < scrollRows) scrollRows = i;
        else if (i >= scrollRows + visibleRows()) scrollRows = i - visibleRows() + 1;
        layoutList();
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        // Up/Down step through the settings list, scrolling it along.
        int i = getFocused() instanceof AbstractWidget w ? pageWidgets.indexOf(w) : -1;
        int step = event.isDown() ? 1 : event.isUp() ? -1 : 0;
        if (i >= 0 && step != 0) {
            for (int j = i + step; j >= 0 && j < pageWidgets.size(); j += step) {
                AbstractWidget next = pageWidgets.get(j);
                if (next.active) {
                    setFocused(next);
                    return true;
                }
            }
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double sx, double sy) {
        if (sy != 0) {
            scrollRows -= (int) Math.signum(sy);
            layoutList();
            return true;
        }
        return super.mouseScrolled(x, y, sx, sy);
    }

    private void save() {
        commits.forEach(Runnable::run);
        // A preset picked: it wins over the individual settings saved with it, so apply it last.
        if (preset.v != presetAtOpen) Presets.apply(cfg, preset.v);
        cfg.configStyle = style;
        cfg.save();
        FrameGenerator.afterConfigSaved(Minecraft.getInstance());
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    // ---- drawing --------------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        if (modern()) {
            extractTransparentBackground(g);
            g.fill(0, 0, width, height, 0xE00D1117);
            g.fill(listLeft - 8, listTop - 4, listLeft + listWidth + 8, listBottom + 2, 0xFF161B22);
            g.fill(0, 0, width, 2, ACCENT);
        } else {
            super.extractBackground(g, mouseX, mouseY, partialTick);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        g.centeredText(font, title, width / 2, 10, modern() ? ACCENT : 0xFFFFFFFF);
        int rows = pageWidgets.size();
        if (rows > visibleRows()) {
            int trackH = listBottom - listTop;
            int barH = Math.max(12, trackH * visibleRows() / rows);
            int barY = listTop + (trackH - barH) * scrollRows / Math.max(1, rows - visibleRows());
            g.fill(listLeft + listWidth + 4, barY, listLeft + listWidth + 6, barY + barH, modern() ? ACCENT : 0xFFAAAAAA);
        }
    }

    // ---- widgets --------------------------------------------------------------------------

    private static void flat(GuiGraphicsExtractor g, AbstractWidget w, boolean accent) {
        int bg = !w.active ? 0xFF1C2128 : (w.isHovered() || w.isFocused()) ? 0xFF2D3440 : 0xFF21262D;
        g.fill(w.getX(), w.getY(), w.getX() + w.getWidth(), w.getY() + w.getHeight(), bg);
        if (accent) g.fill(w.getX(), w.getY(), w.getX() + 2, w.getY() + w.getHeight(), w.active ? ACCENT : 0xFF444C56);
    }

    private static void label(GuiGraphicsExtractor g, AbstractWidget w) {
        Minecraft mc = Minecraft.getInstance();
        Component m = w.getMessage();
        int tx = w.getX() + (w.getWidth() - mc.font.width(m)) / 2;
        g.text(mc.font, m, tx, w.getY() + (w.getHeight() - 8) / 2, w.active ? 0xFFE6EDF3 : 0xFF6E7681);
    }

    /** Click-to-cycle button for toggles and choices. */
    private static final class Cycle<T> extends AbstractButton {
        private final ConfigScreen screen;
        private final Component label;
        private final Opt<T> opt;
        private final T[] values;
        private final Function<T, Component> name;

        Cycle(ConfigScreen screen, Component label, Opt<T> opt, T[] values, Function<T, Component> name) {
            super(0, 0, 150, 20, label);
            this.screen = screen;
            this.label = label;
            this.opt = opt;
            this.values = values;
            this.name = name;
            refresh();
        }

        private void refresh() {
            setMessage(Component.empty().append(label).append(": ").append(name.apply(opt.v)));
        }

        @Override
        public void onPress(InputWithModifiers input) {
            int i = java.util.Arrays.asList(values).indexOf(opt.v);
            opt.v = values[(i + (input.hasShiftDown() ? values.length - 1 : 1)) % values.length];
            refresh();
            screen.changed();
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
            if (screen.modern()) {
                flat(g, this, true);
                label(g, this);
            } else {
                extractDefaultSprite(g);
                extractDefaultLabel(g.textRendererForWidget(this, GuiGraphicsExtractor.HoveredTextEffects.NONE));
            }
        }

        @Override
        public void updateWidgetNarration(net.minecraft.client.gui.narration.NarrationElementOutput out) {
            defaultButtonNarrationText(out);
        }
    }

    /** Slider over a numeric range with a step. */
    private static final class Slide extends AbstractSliderButton {
        private final ConfigScreen screen;
        private final Component label;
        private final Opt<Double> opt;
        private final double min, max, step;
        private final Function<Double, Component> fmt;

        Slide(ConfigScreen screen, Component label, Opt<Double> opt, double min, double max, double step, Function<Double, Component> fmt) {
            super(0, 0, 150, 20, label, (opt.v - min) / (max - min));
            this.screen = screen;
            this.label = label;
            this.opt = opt;
            this.min = min;
            this.max = max;
            this.step = step;
            this.fmt = fmt;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.empty().append(label).append(": ").append(fmt.apply(opt.v)));
        }

        @Override
        protected void applyValue() {
            double v = min + value * (max - min);
            opt.v = Math.clamp(Math.round(v / step) * step, min, max);
            screen.changed();
        }

        @Override
        public void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
            if (!screen.modern()) {
                super.extractWidgetRenderState(g, mouseX, mouseY, partialTick);
                return;
            }
            flat(g, this, false);
            int fill = (int) (value * (getWidth() - 2));
            g.fill(getX() + 1, getY() + getHeight() - 3, getX() + 1 + fill, getY() + getHeight() - 1, active ? ACCENT : 0xFF444C56);
            label(g, this);
            handleCursor(g);
        }
    }

    /** Tab and footer button. */
    private static final class Tab extends AbstractButton {
        private final ConfigScreen screen;
        private final boolean selected;
        private final Runnable action;

        Tab(ConfigScreen screen, int x, int y, int w, int h, Component text, boolean selected, Runnable action) {
            super(x, y, w, h, text);
            this.screen = screen;
            this.selected = selected;
            this.action = action;
        }

        @Override
        public void onPress(InputWithModifiers input) {
            action.run();
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
            if (screen.modern()) {
                flat(g, this, false);
                if (selected) g.fill(getX(), getY() + getHeight() - 2, getX() + getWidth(), getY() + getHeight(), ACCENT);
                label(g, this);
            } else {
                extractDefaultSprite(g);
                extractDefaultLabel(g.textRendererForWidget(this, GuiGraphicsExtractor.HoveredTextEffects.NONE));
            }
        }

        @Override
        public void updateWidgetNarration(net.minecraft.client.gui.narration.NarrationElementOutput out) {
            defaultButtonNarrationText(out);
        }
    }
}
