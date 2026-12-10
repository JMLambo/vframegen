package io.github.jmlambo.vframegen;

/**
 * The name tags submitted this frame, as the exact corners of their background plate (the rectangle the
 * text and its backing fill), in space relative to the camera. The own player's is pinned in third person
 * (FrameGenerator.ownTagRect): it is also drawn see-through, with no depth, so the lock mask cannot find it.
 * Render thread only.
 */
public final class NameTags {
    private static final int MAX = 16;
    /** Per tag: entity x, z (relative to the camera), then four corners (x, y, z). */
    private static final float[] DATA = new float[MAX * 14];
    private static int count;

    private NameTags() {
    }

    public static void beginFrame() {
        count = 0;
    }

    public static void add(float entityX, float entityZ, float[] corners) {
        if (count >= MAX) return;
        int o = count++ * 14;
        DATA[o] = entityX;
        DATA[o + 1] = entityZ;
        System.arraycopy(corners, 0, DATA, o + 2, 12);
    }

    /** The corners (12 floats) of the tag nearest to this entity position, or false when none is within 0.6 blocks. */
    public static boolean find(double x, double z, float[] out) {
        int best = -1;
        double bestD = 0.36;
        for (int i = 0; i < count; i++) {
            double dx = DATA[i * 14] - x, dz = DATA[i * 14 + 1] - z;
            double d = dx * dx + dz * dz;
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        if (best < 0) return false;
        System.arraycopy(DATA, best * 14 + 2, out, 0, 12);
        return true;
    }
}
