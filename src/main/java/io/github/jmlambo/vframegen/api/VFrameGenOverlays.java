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

    // Providers of other mods (switched by the "overlayApiMotion" setting) and VFrameGen's own, built-in
    // ones (each with a setting of its own).
    private static final List<OverlayProvider> PROVIDERS = new CopyOnWriteArrayList<>();
    private static final List<OverlayProvider> BUILT_IN = new CopyOnWriteArrayList<>();
    private static boolean entrypointsLoaded;

    private VFrameGenOverlays() {
    }

    public static void register(OverlayProvider provider) {
        PROVIDERS.add(java.util.Objects.requireNonNull(provider, "provider"));
    }

    /** For VFrameGen's own compatibility code: not affected by the "overlayApiMotion" setting. */
    public static void registerBuiltIn(OverlayProvider provider) {
        BUILT_IN.add(java.util.Objects.requireNonNull(provider, "provider"));
    }

    /** Whether another mod has registered a provider (the settings screen shows its switch only then). */
    public static boolean hasThirdParty() {
        loadEntrypoints();
        return !PROVIDERS.isEmpty();
    }

    /** Providers named by other mods under the "vframegen" entrypoint (loaded once). */
    public static synchronized void loadEntrypoints() {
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

    /** Used by the generator: runs the built-in providers, and the other mods' when allowed. */
    public static void collectAll(OverlayProvider.Sink sink, boolean thirdParty) {
        run(BUILT_IN, sink);
        if (thirdParty) run(PROVIDERS, sink);
    }

    /** A failing provider is dropped. */
    private static void run(List<OverlayProvider> list, OverlayProvider.Sink sink) {
        for (OverlayProvider p : list) {
            // The same key from two different providers must not be taken for one overlay.
            final long salt = System.identityHashCode(p);
            OverlayProvider.Sink own = (key, x, y, z, hw, hh) ->
                    sink.add(key * 0x9E3779B97F4A7C15L + salt, x, y, z, hw, hh);
            try {
                p.collect(own);
            } catch (Throwable t) {
                list.remove(p);
                io.github.jmlambo.vframegen.VFrameGen.LOGGER.warn("An overlay provider failed and was switched off", t);
            }
        }
    }
}
