package io.github.jmlambo.vframegen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * With "autoCompat" on, the first time a supported mod is found its smooth-motion setting is turned on
 * and one toast says so. Each mod is handled once (FrameGenConfig.announcedCompat), so a setting the
 * player switches off later is never turned on again. Checked every few seconds because other mods
 * may register with the overlay API after VFrameGen has started.
 */
final class CompatAuto {
    static final String KANGETSU = "kangetsu";
    static final String XAERO = "xaero";
    static final String OVERLAY = "overlay";
    /** Marks written for configs from before this existed, so nothing is announced for them. */
    static final String ALL = KANGETSU + "," + XAERO + "," + OVERLAY;

    private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId(8100L);
    private static int ticks;

    private CompatAuto() {
    }

    static void tick(Minecraft mc) {
        if (++ticks % 100 != 40) return;
        FrameGenConfig cfg = VFrameGen.config();
        if (!cfg.autoCompat || mc.gui == null) return;
        List<String> handled = new ArrayList<>(Arrays.asList(cfg.announcedCompat.split(",")));
        List<String> turnedOn = new ArrayList<>();
        boolean marked = false;

        if (KangetsuCompat.loaded() && !handled.contains(KANGETSU)) {
            handled.add(KANGETSU);
            marked = true;
            if (!cfg.kangetsuLyricMotion) {
                cfg.kangetsuLyricMotion = true;
                turnedOn.add(KANGETSU);
            }
        }
        if ((Compat.xaeroMinimapLoaded() || XaeroWaypoints.loaded()) && !handled.contains(XAERO)) {
            handled.add(XAERO);
            marked = true;
            if (!cfg.xaeroMinimapRotation || !cfg.xaeroWaypointMotion) {
                cfg.xaeroMinimapRotation = true;
                cfg.xaeroWaypointMotion = true;
                turnedOn.add(XAERO);
            }
        }
        if (!handled.contains(OVERLAY) && io.github.jmlambo.vframegen.api.VFrameGenOverlays.hasThirdParty()) {
            handled.add(OVERLAY);
            marked = true;
            if (!cfg.overlayApiMotion) {
                cfg.overlayApiMotion = true;
                turnedOn.add(OVERLAY);
            }
        }
        if (!marked) return;

        cfg.announcedCompat = String.join(",", handled.stream().filter(s -> !s.isBlank()).toList());
        cfg.save();
        if (turnedOn.isEmpty()) return;
        FrameGenerator.afterConfigSaved(mc);
        VFrameGen.LOGGER.info("Turned on smooth motion for: {}", turnedOn);
        Component names = Component.empty();
        for (int i = 0; i < turnedOn.size(); i++) {
            if (i > 0) names = Component.empty().append(names).append(", ");
            names = Component.empty().append(names).append(Component.translatable("vframegen.autoCompat." + turnedOn.get(i)));
        }
        SystemToast.addOrUpdate(mc.gui.toastManager(), TOAST,
                Component.translatable("vframegen.autoCompat.title", names),
                Component.translatable("vframegen.autoCompat.message"));
    }
}
