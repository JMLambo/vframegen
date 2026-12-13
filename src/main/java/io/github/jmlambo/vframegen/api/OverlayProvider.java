package io.github.jmlambo.vframegen.api;

/**
 * Lets a mod that draws text or icons as HUD at a place in the world (labels, lyrics, markers) have
 * them slide with the camera in generated frames, instead of staying where the real frame drew them.
 * Register one with {@link VFrameGenOverlays#register}, or name the class under the "vframegen"
 * entrypoint in fabric.mod.json. Called once per real frame on the render thread, only while
 * interpolated frame generation is on.
 */
@FunctionalInterface
public interface OverlayProvider {
    void collect(Sink sink);

    interface Sink {
        /**
         * One overlay drawn this frame. key: the same overlay has the same key in every frame (not
         * reused for another overlay). x, y, z: its centre in the world. halfWidth, halfHeight: half the
         * size of its box in world blocks (a little padding for glow is fine; at most 6 wide and 3 high are used).
         * Returns false once the limit is reached.
         */
        boolean add(long key, double x, double y, double z, float halfWidth, float halfHeight);
    }
}
