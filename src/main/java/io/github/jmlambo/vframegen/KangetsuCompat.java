package io.github.jmlambo.vframegen;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Kangetsu Lyrics (soft, by reflection): lines of lyrics placed in the world around the player, but
 * drawn as HUD (over the finished frame), so a generated frame would keep them where the real frame
 * drew them. Each line is handed to the generator like an entity (an id, a world position and a box);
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
     * Writes the lines drawn this frame: per line its id (below zero), the world position of its
     * centre, and its box's half-width and half-height. Returns the number of lines (at most MAX_LINES).
     */
    public static int lines(int[] ids, double[] pos, float[] half) {
        if (!LOADED || failed) return 0;
        try {
            if (active == null) init();
            if (!(boolean) active.invoke(null)) return 0;
            int n = 0;
            Object cur = current.get(null);
            if (cur != null) n = put(cur, n, ids, pos, half);
            for (Object s : (List<?>) trail.get(null)) {
                if (n >= MAX_LINES) break;
                if (s != null && s != cur) n = put(s, n, ids, pos, half);
            }
            return n;
        } catch (Throwable t) {
            failed = true;
            VFrameGen.LOGGER.warn("Kangetsu Lyrics is installed but its lyrics could not be read; "
                    + "generated frames leave them where the real frame drew them", t);
            return 0;
        }
    }

    private static int put(Object shown, int n, int[] ids, double[] pos, float[] half) throws Exception {
        Object p = place.get(shown);
        if (p == null || !(at.get(p) instanceof net.minecraft.world.phys.Vec3 v)) return n;
        float sc = Math.max(size.getFloat(p), 0.01f);
        float hw = (float) halfWidth.invoke(shown) * UNIT * sc;
        float hh = Math.max(height.getFloat(shown), 14f) * UNIT * sc * 0.5f;
        // Ids below zero: never an entity's id. Per line object, not its lyric line number: a long
        // line is split into chunks that share the number.
        ids[n] = -1 - (System.identityHashCode(shown) & 0x3fffffff);
        pos[n * 3] = v.x;
        pos[n * 3 + 1] = v.y + lift.getFloat(p);
        pos[n * 3 + 2] = v.z;
        // Padded: words bounce and scale with the beat, and glow past their letters.
        half[n * 2] = Math.min(hw * 1.15f + 0.4f, 6f);
        half[n * 2 + 1] = Math.min(hh * 2f + 0.3f, 3f);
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
