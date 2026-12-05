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
    private static final int SIDE = 32;
    private static final int MAX_IN_FLIGHT = 3;

    private static GpuTexture probe;
    private static GpuFormat probeFormat;
    private static volatile int changeBits;
    private static volatile int inFlight;
    private static long previousHash;
    private static boolean havePrevious;

    private MinimapProbe() {
    }

    /** The last two real frames' pictures both differed from the one before them. */
    static boolean fresh() {
        return (changeBits & 3) == 3;
    }

    /** No history (no minimap, or it was off). */
    static void reset() {
        changeBits = 0;
        havePrevious = false;
    }

    /**
     * Queue a read of the lower middle of the map picture in this real frame (away from the text at
     * its top). m is Compat.xaeroMinimapState, gs the GUI scale, height the frame's height in pixels.
     */
    static void sample(GpuTexture finalImage, float[] m, int gs, int height) {
        boolean counted = false;
        try {
            float x = m[0] + (int) (20f * m[5]), y = m[1] + (int) (5f * m[5]);
            float box = m[2] - x - (int) (20f * m[5]);
            float half = (box * 0.5f - 4.5f * m[5]) * gs;
            float cx = (x + box * 0.5f) * gs, cyDown = (y + box * 0.5f) * gs;
            int side = SIDE;
            if (half * 0.8f < side) {
                reset();
                return;
            }
            int sx = Math.round(cx - side / 2f);
            int syDown = Math.round(cyDown + half * 0.35f - side / 2f);
            // Texture rows run from the bottom of the screen.
            int sy = height - syDown - side;
            if (sx < 0 || sy < 0 || sx + side > finalImage.getWidth(0) || sy + side > finalImage.getHeight(0)) {
                reset();
                return;
            }
            var device = RenderSystem.getDevice();
            GpuFormat format = finalImage.getFormat();
            // Reads still queued use the texture: it is only replaced once they are done, and no more
            // pile up (if a read never finishes, the map is simply left still).
            if (inFlight >= MAX_IN_FLIGHT) return;
            if (probe != null && probeFormat != format) {
                if (inFlight > 0) return;
                probe.close();
                probe = null;
            }
            if (probe == null) {
                probe = device.createTexture("VFrameGen minimap probe", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC,
                        format, side, side, 1, 1);
                probeFormat = format;
                reset();
            }
            inFlight++;
            counted = true;
            int bpp = format == GpuFormat.RGBA16_FLOAT ? 8 : 4;
            long size = (long) side * side * bpp;
            GpuBuffer buffer = device.createBuffer(() -> "VFrameGen minimap probe", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, size);
            var encoder = device.createCommandEncoder();
            encoder.copyTextureToTexture(finalImage, probe, 0, 0, 0, sx, sy, side, side);
            encoder.copyTextureToBuffer(probe, buffer, 0L, 0);
            RenderSystem.queueFencedTask(() -> {
                try (GpuBufferSlice.MappedView view = buffer.map(true, false)) {
                    noteHash(hash(view.data()));
                } catch (RuntimeException e) {
                    reset();
                } finally {
                    inFlight--;
                    buffer.close();
                }
            });
        } catch (RuntimeException e) {
            if (counted) inFlight--;
            reset();
        }
    }

    private static long hash(ByteBuffer data) {
        long h = 0xcbf29ce484222325L;
        int n = data.remaining() & ~3;
        for (int i = 0; i < n; i += 12) {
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
