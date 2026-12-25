package io.github.jmlambo.vframegen;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.joml.Matrix4f;

/**
 * The parts (head, legs, arms, body...) of the mob models drawn this frame, each with where it was drawn:
 * its pose (model space to camera-relative space, as the game drew it) and the box its cubes fill in model
 * space. Recorded while the game draws a model (ModelFeatureRendererMixin, ModelPartCubesMixin, ModelPartMixin) and taken by
 * the frame that is captured (FrameGenerator.captureEntities), so a generated frame can move every pixel
 * of a mob with the limb it belongs to, not with the whole body. Only models drawn for an entity (its
 * render state) are recorded; any model mod that draws with the game's model parts works the same way.
 * Render thread only.
 */
public final class EntityParts {
    /** Parts kept per frame (all entities together). Which of them are near is only known once all are drawn. */
    public static final int MAX = 8192;
    /** Entities with parts kept per frame. */
    private static final int MAX_OWNERS = 2048;

    /** Whether generated frames use them: asked once a frame. */
    private static boolean recording;
    /** The entity whose model is being drawn now (-1: none), and where it is drawn. */
    private static int owner = -1;
    private static int owners;
    private static final double[] ownerPos = new double[MAX_OWNERS * 3];
    /** Per entity: its first and last part (-1: none yet), and whether some did not fit. */
    private static final int[] first = new int[MAX_OWNERS], tail = new int[MAX_OWNERS];
    private static final boolean[] cut = new boolean[MAX_OWNERS];
    /** Entities by position: 0 or an entity counted from 1 (a taken slot: the next one). */
    private static final int[] table = new int[MAX_OWNERS * 2];

    private static int count;
    /** The part the last cube went to (-1: none yet for this entity). */
    private static int last = -1;
    /** Per part: the next one of the same entity (-1: none). */
    private static final int[] next = new int[MAX];
    /** Per part: which one it is, the same in every frame (its first cube). */
    static final int[] key = new int[MAX];
    /** Per part: pose (column-major 4x4), and its cubes' box in model space (min xyz, max xyz). */
    static final float[] pose = new float[MAX * 16];
    static final float[] box = new float[MAX * 6];

    private EntityParts() {
    }

    /** A model starts being drawn for this render state (null: not an entity's). */
    public static void begin(Object state) {
        // (Shader packs draw every mob a second time, for its shadow, from the sun: that is not where it is on screen, and
        // mobs out of view are drawn there as well.)
        if (recording && state instanceof EntityRenderState es && !Compat.irisShadowPass()) {
            // (Its armour and other layers come as models of their own, often much later.)
            if (owner < 0 || !at(owner, es.x, es.y, es.z)) {
                owner = find(es.x, es.y, es.z);
                last = -1;
            }
        } else {
            end();
        }
    }

    /** Whether what is drawn now belongs to an entity whose parts are recorded. */
    public static boolean wanted() {
        return owner >= 0;
    }

    public static void end() {
        owner = -1;
        last = -1;
    }

    private static boolean at(int o, double x, double y, double z) {
        return ownerPos[o * 3] == x && ownerPos[o * 3 + 1] == y && ownerPos[o * 3 + 2] == z;
    }

    /** The entity drawn at this position, a new one if there was none yet. -1: no room. */
    private static int find(double x, double y, double z) {
        long h = (Double.doubleToLongBits(x) * 31 + Double.doubleToLongBits(y)) * 31 + Double.doubleToLongBits(z);
        h *= 0x9E3779B97F4A7C15L;
        int slot = (int) (h >>> 32) & (table.length - 1);
        while (table[slot] != 0) {
            if (at(table[slot] - 1, x, y, z)) return table[slot] - 1;
            slot = (slot + 1) & (table.length - 1);
        }
        if (owners >= MAX_OWNERS) return -1;
        int o = owners++;
        table[slot] = o + 1;
        ownerPos[o * 3] = x;
        ownerPos[o * 3 + 1] = y;
        ownerPos[o * 3 + 2] = z;
        first[o] = tail[o] = -1;
        cut[o] = false;
        return o;
    }

    /**
     * A cube of a model is drawn with this pose; it fills b (min xyz, max xyz; model units, 1/16 block). The cubes
     * of one model part share its pose: they are one part, with the box around them all. drawn: the cube
     * itself, the same object in every frame. What is drawn a second time in the same place (a glowing or
     * coloured layer over the mob) is the same part.
     */
    public static void cube(Object drawn, Matrix4f m, float[] b) {
        if (owner < 0 || !(b[0] <= b[3])) return; // (no sides at all)
        int id = System.identityHashCode(drawn);
        int i = last;
        if (i < 0 || !samePose(m, i)) {
            i = first[owner];
            while (i >= 0 && !(key[i] == id && samePose(m, i))) i = next[i];
        }
        if (i >= 0) {
            last = i;
            box[i * 6] = Math.min(box[i * 6], b[0] / 16f);
            box[i * 6 + 1] = Math.min(box[i * 6 + 1], b[1] / 16f);
            box[i * 6 + 2] = Math.min(box[i * 6 + 2], b[2] / 16f);
            box[i * 6 + 3] = Math.max(box[i * 6 + 3], b[3] / 16f);
            box[i * 6 + 4] = Math.max(box[i * 6 + 4], b[4] / 16f);
            box[i * 6 + 5] = Math.max(box[i * 6 + 5], b[5] / 16f);
            return;
        }
        if (count >= MAX) {
            cut[owner] = true;
            return;
        }
        last = i = count++;
        if (tail[owner] < 0) first[owner] = i;
        else next[tail[owner]] = i;
        tail[owner] = i;
        next[i] = -1;
        key[i] = id;
        m.get(pose, i * 16);
        for (int k = 0; k < 6; k++) box[i * 6 + k] = b[k] / 16f;
    }

    /**
     * The parts of the entity drawn at this position, in the order they were drawn, into out. Returns how many: 0 when
     * there are none, or not all of them were kept or fit (it then moves as a whole).
     */
    static int of(double x, double y, double z, int[] out) {
        int n = 0;
        for (int o = 0; o < owners; o++) {
            if (Math.abs(ownerPos[o * 3] - x) > 1.0e-3 || Math.abs(ownerPos[o * 3 + 1] - y) > 1.0e-3
                    || Math.abs(ownerPos[o * 3 + 2] - z) > 1.0e-3) continue;
            if (cut[o]) return 0;
            for (int i = first[o]; i >= 0; i = next[i]) {
                if (n >= out.length) return 0;
                out[n++] = i;
            }
        }
        return n;
    }

    private static boolean samePose(Matrix4f m, int i) {
        m.get(scratch, 0);
        for (int k = 0; k < 16; k++) if (Math.abs(scratch[k] - pose[i * 16 + k]) > 1.0e-6f) return false;
        return true;
    }

    private static final float[] scratch = new float[16];

    /** A new frame starts: what an uncaptured frame drew is dropped. */
    public static void reset() {
        if (owners > 0) java.util.Arrays.fill(table, 0);
        count = 0;
        owners = 0;
        end();
        FrameGenConfig cfg = VFrameGen.config();
        recording = cfg.enabled && cfg.entityRotation && cfg.mode == FrameGenConfig.Mode.INTERPOLATED;
    }
}
