package io.github.jmlambo.vframegen;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Xaero's Minimap (soft, by reflection): the waypoints shown in the world (an icon with the name and
 * the distance) are drawn as HUD over the finished frame, at the place the waypoint is on screen, so a
 * generated frame would keep them where the real frame drew them. Each waypoint is handed to the
 * generator like Kangetsu's lyric lines (an id, a world position and a box); reproject.fsh (lyricAt)
 * then slides the label with the camera.
 */
public final class XaeroWaypoints {
    /** At most this many labels are moved (the nearest, in front of the camera). */
    public static final int MAX_LABELS = 8;

    private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("xaerominimap");
    private static boolean failed;
    private static Object module;
    private static Method currentSession, waypointSession, collector, collect, getX, getY, getZ, isDisabled, getName;

    private XaeroWaypoints() {
    }

    // The label rectangles of this frame, as Xaero's draw calls report them (GUI units; render thread).
    private static final java.util.HashMap<Long, float[]> DRAWN = new java.util.HashMap<>();
    private static long drawing;
    private static boolean inLabel;
    private static Method wpX, wpY, wpZ;

    /** The block-position key of a waypoint (the same one the generator uses). */
    public static long key(int x, int y, int z) {
        return ((long) x & 0x3ffffffL) << 38 | ((long) z & 0x3ffffffL) << 12 | ((long) y & 0xfffL);
    }

    /** A new frame: forget last frame's rectangles. */
    public static void beginFrame() {
        DRAWN.clear();
    }

    public static void labelStart(Object waypoint) {
        try {
            if (wpX == null) {
                Class<?> c = waypoint.getClass();
                wpX = c.getMethod("getX");
                wpY = c.getMethod("getY");
                wpZ = c.getMethod("getZ");
            }
            drawing = key((int) wpX.invoke(waypoint), (int) wpY.invoke(waypoint), (int) wpZ.invoke(waypoint));
            inLabel = true;
        } catch (Throwable t) {
            inLabel = false;
        }
    }

    public static void labelEnd() {
        inLabel = false;
    }

    public static void labelPoint(float x, float y) {
        if (!inLabel) return;
        float[] r = DRAWN.get(drawing);
        if (r == null) {
            DRAWN.put(drawing, new float[] {x, y, x, y});
        } else {
            r[0] = Math.min(r[0], x);
            r[1] = Math.min(r[1], y);
            r[2] = Math.max(r[2], x);
            r[3] = Math.max(r[3], y);
        }
    }

    /** The label's exact rectangle (minX, minY, maxX, maxY in GUI units) drawn this frame, or null. */
    public static float[] rectOf(long key) {
        return DRAWN.get(key);
    }

    public static boolean loaded() {
        return LOADED;
    }

    /** A waypoint: its block position and its name. */
    public record Spot(int x, int y, int z, String name) {
    }

    /** The waypoints Xaero collects for the world; empty when none or on a failure. */
    public static List<Spot> positions() {
        List<Spot> out = new ArrayList<>();
        if (!LOADED || failed) return out;
        try {
            if (module == null) init();
            Object session = currentSession.invoke(module);
            if (session == null) return out;
            Object collectorObj = collector.invoke(waypointSession.invoke(session));
            List<Object> list = new ArrayList<>();
            collect.invoke(collectorObj, list);
            for (Object w : list) {
                if (w == null || (boolean) isDisabled.invoke(w)) continue;
                Object name = getName.invoke(w);
                out.add(new Spot((int) getX.invoke(w), (int) getY.invoke(w), (int) getZ.invoke(w), name == null ? "" : name.toString()));
            }
        } catch (Throwable t) {
            failed = true;
            VFrameGen.LOGGER.warn("Xaero's Minimap is installed but its waypoints could not be read; "
                    + "generated frames leave their labels where the real frame drew them", t);
            out.clear();
        }
        return out;
    }

    private static void init() throws Exception {
        Class<?> modules = Class.forName("xaero.hud.minimap.BuiltInHudModules");
        module = modules.getField("MINIMAP").get(null);
        currentSession = module.getClass().getMethod("getCurrentSession");
        Class<?> session = Class.forName("xaero.hud.minimap.module.MinimapSession");
        waypointSession = session.getMethod("getWaypointSession");
        Class<?> ws = Class.forName("xaero.hud.minimap.waypoint.WaypointSession");
        collector = ws.getMethod("getCollector");
        Class<?> col = Class.forName("xaero.hud.minimap.waypoint.WaypointCollector");
        collect = col.getMethod("collect", List.class);
        Class<?> wp = Class.forName("xaero.common.minimap.waypoints.Waypoint");
        getX = wp.getMethod("getX");
        getY = wp.getMethod("getY");
        getZ = wp.getMethod("getZ");
        isDisabled = wp.getMethod("isDisabled");
        getName = wp.getMethod("getName");
    }
}
