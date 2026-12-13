package io.github.jmlambo.vframegen;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Kangetsu Lyrics (soft, by reflection): lines of lyrics placed in the world around the player, but
 * drawn as HUD (over the finished frame), so a generated frame would keep them where the real frame
 * drew them. Each line is handed to the shared overlay API (VFrameGenOverlays) with a world position and a box;
 * reproject.fsh (lyricUv) then slides the GUI inside the line's box on screen with the line and the camera.
 */
public final class KangetsuCompat {
    /** Lyrics drawn at most this many at once (Kangetsu keeps one line and a short trail). */
    public static final int MAX_LINES = 7;
    /** World size of one Kangetsu text unit (its PX constant). */
    private static final float UNIT = 0.02f;

    private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("kangetsulyrics");
    private static boolean failed;
    private static Method active;
    private static Field current;
    private static Field trail;
    private static Field place;
    private static Field height;
    private static Field at;
    private static Field lift;
    private static Field size;
    private static Method halfWidth;

    private KangetsuCompat() {
    }

    public static boolean loaded() {
        return LOADED;
    }

    /**
     * Hands the lines drawn this frame to the overlay API: per line the world position of its
     * centre, and its box's half-width and half-height (at most MAX_LINES).
     */
    public static void collect(io.github.jmlambo.vframegen.api.OverlayProvider.Sink sink) {
        if (!LOADED || failed || !VFrameGen.config().kangetsuLyricMotion) return;
        try {
            if (active == null) init();
            if (!(boolean) active.invoke(null)) return;
            int n = 0;
            Object cur = current.get(null);
            if (cur != null) n = put(cur, n, sink);
            for (Object s : (List<?>) trail.get(null)) {
                if (n >= MAX_LINES) break;
                if (s != null && s != cur) n = put(s, n, sink);
            }
        } catch (Throwable t) {
            failed = true;
            VFrameGen.LOGGER.warn("Kangetsu Lyrics is installed but its lyrics could not be read; "
                    + "generated frames leave them where the real frame drew them", t);
        }
    }

    private static int put(Object shown, int n, io.github.jmlambo.vframegen.api.OverlayProvider.Sink sink) throws Exception {
        Object p = place.get(shown);
        if (p == null || !(at.get(p) instanceof net.minecraft.world.phys.Vec3 v)) return n;
        float sc = Math.max(size.getFloat(p), 0.01f);
        float hw = (float) halfWidth.invoke(shown) * UNIT * sc;
        float hh = Math.max(height.getFloat(shown), 14f) * UNIT * sc * 0.5f;
        // Per line object, not its lyric line number: a long line is split into chunks that share the number.
        // Padded: words bounce and scale with the beat, and glow past their letters.
        if (!sink.add(System.identityHashCode(shown) & 0x3fffffffL, v.x, v.y + lift.getFloat(p), v.z,
                Math.min(hw * 1.15f + 0.4f, 6f), Math.min(hh * 2f + 0.3f, 3f))) return n;
        return n + 1;
    }

    private static void init() throws Exception {
        Class<?> r = Class.forName("com.kangetsulyrics.lyrics.LyricsRenderer");
        Class<?> shown = Class.forName("com.kangetsulyrics.lyrics.LyricsRenderer$Shown");
        Class<?> pl = Class.forName("com.kangetsulyrics.lyrics.LyricsRenderer$Place");
        current = acc(r.getDeclaredField("current"));
        trail = acc(r.getDeclaredField("TRAIL"));
        place = acc(shown.getDeclaredField("place"));
        height = acc(shown.getDeclaredField("height"));
        halfWidth = shown.getDeclaredMethod("halfWidth");
        halfWidth.setAccessible(true);
        at = acc(pl.getDeclaredField("at"));
        lift = acc(pl.getDeclaredField("lift"));
        size = acc(pl.getDeclaredField("size"));
        active = r.getMethod("active");
    }

    private static Field acc(Field f) {
        f.setAccessible(true);
        return f;
    }
}
