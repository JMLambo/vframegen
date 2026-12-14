package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;

/**
 * Finds out whether Xaero's minimap picture changed from one real frame to the next. Mods that cache
 * or space out the HUD show an older picture in some real frames, while the camera has moved on; the
 * turn of the map in generated frames only makes sense when the pictures are up to date. A small part
 * of each real frame's minimap is copied out and hashed (read back a frame later, without waiting).
 */
final class MinimapProbe {
    /** A small square is enough: the hash only has to tell a changed picture from the same one. */
    private static final int SIDE = 16;
    private static final int MAX_IN_FLIGHT = 3;
    /**
     * The last four real frames' pictures must each differ from the one before: a mod that redraws the HUD
     * every few frames shows the same picture in some of them (every 2nd to 4th), which this catches.
     */
    private static final int FRESH_MASK = 0xF;

    private static GpuTexture probe;
    private static GpuFormat probeFormat;
    private static volatile int changeBits;
    private static volatile int inFlight;
    /** Bumped by reset(): reads queued before it are ignored when they finish. */
    private static volatile int generation;
    /** A longer gap than this between two sampled frames (paused, skipped, aborted) breaks the run. */
    private static final long MAX_GAP_NS = 250_000_000L;
    private static long lastSampleNs;
    private static long previousHash;
    private static boolean havePrevious;

    private MinimapProbe() {
    }

    /** The last real frames' pictures each differed from the one before them. */
    static boolean fresh() {
        return (changeBits & FRESH_MASK) == FRESH_MASK;
    }

    /** No history (no minimap, it was off, or a frame was not sampled). */
    static void reset() {
        generation++;
        changeBits = 0;
        havePrevious = false;
    }

    /**
     * Queue a read of the lower middle of the map picture in this real frame (away from the text at
     * its top). m is Compat.xaeroMinimapState, gs the GUI scale, height the frame's height in pixels.
     */
    static void sample(GpuTexture finalImage, float[] m, int gs, int height) {
        long now = System.nanoTime();
        if (now - lastSampleNs > MAX_GAP_NS) reset();
        lastSampleNs = now;
        boolean counted = false;
        GpuBuffer buffer = null;
        boolean[] released = {false};
        try {
            float x = m[0] + (int) (20f * m[5]), y = m[1] + (int) (5f * m[5]);
            float box = m[2] - x - (int) (20f * m[5]);
            float half = box * 0.5f * gs - FrameGenerator.minimapFrameInsetPx(m);
            float cx = (x + box * 0.5f) * gs, cyDown = (y + box * 0.5f) * gs;
            int side = SIDE;
            // The square sits a little below the middle: all of it, with a pixel of margin, must be inside the picture.
            float offset = half * 0.35f;
            if (offset + side / 2f + 1f > half || side / 2f + 1f > half) {
                reset();
                return;
            }
            int sx = Math.round(cx - side / 2f);
            int syDown = Math.round(cyDown + offset - side / 2f);
            // Texture rows run from the bottom of the screen.
            int sy = height - syDown - side;
            if (sx < 0 || sy < 0 || sx + side > finalImage.getWidth(0) || sy + side > finalImage.getHeight(0)) {
                reset();
                return;
            }
            var device = RenderSystem.getDevice();
            GpuFormat format = finalImage.getFormat();
            // Reads still queued use the texture: it is only replaced once they are done, and no more
            // pile up. A frame that is not sampled breaks the run of consecutive pictures.
            if (inFlight >= MAX_IN_FLIGHT) {
                reset();
                return;
            }
            if (probe != null && probeFormat != format) {
                if (inFlight > 0) {
                    reset();
                    return;
                }
                probe.close();
                probe = null;
            }
            if (probe == null) {
                probe = device.createTexture("VFrameGen minimap probe", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC,
                        format, side, side, 1, 1);
                probeFormat = format;
                reset();
            }
            int bpp = format == GpuFormat.RGBA16_FLOAT ? 8 : 4;
            long size = (long) side * side * bpp;
            buffer = device.createBuffer(() -> "VFrameGen minimap probe", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, size);
            GpuBuffer queued = buffer;
            int gen = generation;
            inFlight++;
            counted = true;
            var encoder = device.createCommandEncoder();
            encoder.copyTextureToTexture(finalImage, probe, 0, 0, 0, sx, sy, side, side);
            encoder.copyTextureToBuffer(probe, queued, 0L, 0);
            RenderSystem.queueFencedTask(() -> {
                try (GpuBufferSlice.MappedView view = queued.map(true, false)) {
                    // Only a read from the current run of frames counts.
                    if (gen == generation) noteHash(hash(view.data()));
                } catch (RuntimeException e) {
                    reset();
                } finally {
                    release(queued, released);
                    inFlight--;
                }
            });
        } catch (RuntimeException e) {
            // Nothing was queued for the callback to release: free the buffer here.
            if (buffer != null) release(buffer, released);
            if (counted) inFlight--;
            reset();
        }
    }

    private static void release(GpuBuffer buffer, boolean[] released) {
        if (released[0]) return;
        released[0] = true;
        buffer.close();
    }

    private static long hash(ByteBuffer data) {
        long h = 0xcbf29ce484222325L;
        int n = data.remaining() & ~3;
        for (int i = 0; i < n; i += 4) {
            h = (h ^ data.getInt(data.position() + i)) * 0x100000001b3L;
        }
        return h;
    }

    private static void noteHash(long h) {
        boolean changed = havePrevious && h != previousHash;
        changeBits = (changeBits << 1) | (changed ? 1 : 0);
        previousHash = h;
        havePrevious = true;
    }
}
