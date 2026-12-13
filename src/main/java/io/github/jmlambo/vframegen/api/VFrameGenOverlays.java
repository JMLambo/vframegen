package io.github.jmlambo.vframegen.api;

import net.fabricmc.loader.api.FabricLoader;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Entry point for overlay mods: a few lines to have their in-world HUD drawings protected from
 * frame generation. Example: {@code VFrameGenOverlays.register(sink -> sink.add(id, x, y, z, 1f, 0.3f));}
 */
public final class VFrameGenOverlays {
    /** At most this many overlays are handled per frame (all providers together). */
    public static final int MAX = 8;

    private static final List<OverlayProvider> PROVIDERS = new CopyOnWriteArrayList<>();
    private static boolean entrypointsLoaded;

    private VFrameGenOverlays() {
    }

    public static void register(OverlayProvider provider) {
        PROVIDERS.add(provider);
    }

    /** Providers named by other mods under the "vframegen" entrypoint (loaded once). */
    public static void loadEntrypoints() {
        if (entrypointsLoaded) return;
        entrypointsLoaded = true;
        for (OverlayProvider p : FabricLoader.getInstance().getEntrypoints("vframegen", OverlayProvider.class)) {
            PROVIDERS.add(p);
        }
    }

    /** Used by the generator: runs every provider; a failing one is dropped. */
    public static void collectAll(OverlayProvider.Sink sink) {
        for (OverlayProvider p : PROVIDERS) {
            try {
                p.collect(sink);
            } catch (Throwable t) {
                PROVIDERS.remove(p);
                io.github.jmlambo.vframegen.VFrameGen.LOGGER.warn("An overlay provider failed and was switched off", t);
            }
        }
    }
}
