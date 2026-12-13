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
        // One broken mod must not take the render thread (or the other providers) down with it.
        try {
            for (var c : FabricLoader.getInstance().getEntrypointContainers("vframegen", OverlayProvider.class)) {
                try {
                    PROVIDERS.add(c.getEntrypoint());
                } catch (Throwable t) {
                    io.github.jmlambo.vframegen.VFrameGen.LOGGER.warn("Could not load the overlay provider of mod {}",
                            c.getProvider().getMetadata().getId(), t);
                }
            }
        } catch (Throwable t) {
            io.github.jmlambo.vframegen.VFrameGen.LOGGER.warn("Could not read the overlay provider entrypoints", t);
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
