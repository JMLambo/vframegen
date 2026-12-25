package io.github.jmlambo.vframegen;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.joml.Matrix4f;

/**
 * The parts (head, legs, arms, body...) of the mob models drawn this frame, each with where it was drawn:
 * its pose (model space to camera-relative space, as the game drew it) and the box its cubes fill in model
 * space. Recorded while the game draws a model (ModelFeatureRendererMixin, ModelPartMixin) and taken by
 * the frame that is captured (FrameGenerator.captureEntities), so a generated frame can move every pixel
 * of a mob with the limb it belongs to, not with the whole body. Only models drawn for an entity (its
 * render state) are recorded; any model mod that draws with the game's model parts works the same way.
 * Render thread only.
 */
public final class EntityParts {
    /** Parts kept per frame (all entities together). */
    public static final int MAX = 1024;

    /** The entity whose model is being drawn now: its drawn position, or NaN when none. */
    private static double ownerX = Double.NaN, ownerY, ownerZ;

    static int count;
    /** The part the last cube went to (-1: none yet). */
    private static int last = -1;
    /** Per part: which one it is, the same in every frame (its first cube). */
    static final int[] key = new int[MAX];
    /** Per part: the drawn position of the entity it belongs to. */
    static final double[] ownerPos = new double[MAX * 3];
    /** Per part: pose (column-major 4x4), and its cubes' box in model space (min xyz, max xyz). */
    static final float[] pose = new float[MAX * 16];
    static final float[] box = new float[MAX * 6];

    private EntityParts() {
    }

    /** A model starts being drawn for this render state (null: not an entity's). */
    public static void begin(Object state) {
        if (state instanceof EntityRenderState es) {
            ownerX = es.x;
            ownerY = es.y;
            ownerZ = es.z;
        } else {
            ownerX = Double.NaN;
        }
    }

    public static void end() {
        ownerX = Double.NaN;
    }

    /**
     * A cube of a model is drawn with this pose; it spans min..max (model units, 1/16 block). The cubes
     * of one model part share its pose: they are one part, with the box around them all. drawn: the cube
     * itself, the same object in every frame. What is drawn a second time in the same place (a glowing or
     * coloured layer over the mob) is the same part.
     */
    public static void cube(Object drawn, Matrix4f m, float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        if (Double.isNaN(ownerX) || !VFrameGen.config().entityRotation) return;
        int id = System.identityHashCode(drawn);
        int i = last;
        if (i < 0 || !sameOwner(i) || !samePose(m, i)) {
            i = count - 1;
            while (i >= 0 && !(key[i] == id && sameOwner(i) && samePose(m, i))) i--;
        }
        if (i >= 0) {
            last = i;
            box[i * 6] = Math.min(box[i * 6], minX / 16f);
            box[i * 6 + 1] = Math.min(box[i * 6 + 1], minY / 16f);
            box[i * 6 + 2] = Math.min(box[i * 6 + 2], minZ / 16f);
            box[i * 6 + 3] = Math.max(box[i * 6 + 3], maxX / 16f);
            box[i * 6 + 4] = Math.max(box[i * 6 + 4], maxY / 16f);
            box[i * 6 + 5] = Math.max(box[i * 6 + 5], maxZ / 16f);
            return;
        }
        if (count >= MAX) return;
        last = i = count++;
        key[i] = id;
        ownerPos[i * 3] = ownerX;
        ownerPos[i * 3 + 1] = ownerY;
        ownerPos[i * 3 + 2] = ownerZ;
        m.get(pose, i * 16);
        box[i * 6] = minX / 16f;
        box[i * 6 + 1] = minY / 16f;
        box[i * 6 + 2] = minZ / 16f;
        box[i * 6 + 3] = maxX / 16f;
        box[i * 6 + 4] = maxY / 16f;
        box[i * 6 + 5] = maxZ / 16f;
    }

    private static boolean sameOwner(int i) {
        return ownerPos[i * 3] == ownerX && ownerPos[i * 3 + 1] == ownerY && ownerPos[i * 3 + 2] == ownerZ;
    }

    private static boolean samePose(Matrix4f m, int i) {
        m.get(scratch, 0);
        for (int k = 0; k < 16; k++) if (Math.abs(scratch[k] - pose[i * 16 + k]) > 1.0e-6f) return false;
        return true;
    }

    private static final float[] scratch = new float[16];

    /** A new frame starts: what an uncaptured frame drew is dropped. */
    public static void reset() {
        count = 0;
        last = -1;
    }
}
