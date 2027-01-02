package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.multiplayer.ClientLevel;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;

/** Everything kept of one real frame: its images and the camera it was rendered with. */
final class FrameSlot {
    final String name;

    GpuTexture world, noHand, depth, handDepth, finalImage, mask, terrainDepth, fixedMask, fullDepth;
    GpuTextureView worldView, noHandView, depthView, handDepthView, finalView, maskView, terrainDepthView, fixedMaskView;
    /** Depth right before the held item, with everything drawn (own-body test). Null without First-person Model. */
    GpuTextureView fullDepthView;
    boolean hasFullDepth;
    /** Translucent blocks alone (splitlayers.fsh), and the depth with them in it. Made on first use (ensureLayer). */
    GpuTexture layer, layerDepth;
    GpuTextureView layerView, layerDepthView;
    /** Where layer has anything (blocktiles.fsh): a pixel for every 8, 64 and 512 pixels. */
    final GpuTexture[] layerTiles = new GpuTexture[3];
    final GpuTextureView[] layerTilesView = new GpuTextureView[3];
    /** Which tiles show one flat surface (flattiles.fsh): of the world, and with the translucent blocks. Made on first use. */
    final GpuTexture[] flatTiles = new GpuTexture[2];
    final GpuTextureView[] flatTilesView = new GpuTextureView[2];
    /** The frame flatTiles were made for (its extractNs), 0: none. */
    final long[] flatNs = new long[2];
    /** layer holds this frame's translucent blocks, and noHand the world behind them. */
    boolean layered;
    private GpuFormat colorFormat;
    /** fixedMask was drawn for this frame (it is skipped when no effect reads it). */
    boolean fixedMaskValid;
    /** terrainDepth holds this frame's depth from before entities were drawn. */
    boolean hasTerrainDepth;

    /** Images and camera are complete (world captured and the final image copied). */
    boolean valid;
    boolean hasFinal;
    boolean hasHand;
    /**
     * The player's head was inside a block: the game covered the screen with that block's texture,
     * drawn after the image generated frames are made from. No frames are generated from it, as they
     * would lack that cover.
     */
    boolean viewBlocked;
    /** What the camera is in (water, lava, powder snow, or none of them): the whole picture changes with it. */
    net.minecraft.world.level.material.FogType inside = net.minecraft.world.level.material.FogType.NONE;
    boolean firstPerson;
    final Vector3d pos = new Vector3d();
    // Entities seen in this frame (nearest first): id, position (world), box around that position.
    static final int MAX_ENTITIES = 32;
    int entityCount;
    final int[] entityIds = new int[MAX_ENTITIES];
    final double[] entityPos = new double[MAX_ENTITIES * 3];
    final float[] entityBox = new float[MAX_ENTITIES * 6];
    /** A waypoint label's key (XaeroWaypoints.key) and, once the GUI is drawn, its exact rectangle in GUI units (NaN: none). */
    final long[] entityKey = new long[MAX_ENTITIES];
    final float[] entityRect = new float[MAX_ENTITIES * 4];
    /** Each entity's velocity, blocks per second (motion blur). */
    final float[] entityVel = new float[MAX_ENTITIES * 3];
    /** Body rotation (yaw, degrees) the model is drawn with. */
    final float[] entityYaw = new float[MAX_ENTITIES];
    /** Whether it is a mob or a player (a dropped item turns and floats where it lies). */
    final boolean[] entityLiving = new boolean[MAX_ENTITIES];
    /**
     * The parts of each entity's model as drawn in this frame (EntityParts): entity i has parts
     * partStart[i] .. partStart[i] + partCount[i] - 1 (0 when none were recorded). Per part its pose
     * (column-major 4x4, model space to this frame's camera-relative space) and its cubes' box in model space.
     */
    static final int MAX_PARTS = 256;
    final int[] partStart = new int[MAX_ENTITIES];
    /** Counts the real frames captured: which one this is. */
    long serial;
    final int[] partCount = new int[MAX_ENTITIES];
    final float[] partPose = new float[MAX_PARTS * 16];
    final float[] partBox = new float[MAX_PARTS * 6];
    /** Which part it is, the same in every frame (EntityParts.key). */
    final int[] partKey = new int[MAX_PARTS];
    /** Its opaque particles (ParticleQuads): which one, and per particle its middle relative to the camera, half size and rotation. */
    int bitCount;
    int[] bitKey = new int[0];
    float[] bitData = new float[0];
    /** Per entity with parts: the box around them all, relative to this frame's camera. */
    final float[] partBounds = new float[MAX_ENTITIES * 6];
    /**
     * First person with the own body drawn (First-person Model): ownBox is a box around it,
     * relative to the camera. Its pixels are kept still like the held item's.
     */
    boolean ownBody;
    final float[] ownBox = new float[6];
    /** Height of the water surface around the own body, relative to the camera. */
    float ownWaterY;
    /** How far the water-silhouette test (lockmask.fsh bodyBehind) shrinks the box on each side (x and z). */
    float ownShrink = 0.45f;
    /** Third person: screen rectangle (0..1: xMin, yMin, xMax, yMax) of the name tag; empty when 0. */
    final float[] ownTag = new float[4];
    final float[] ownTagAt = new float[3];
    boolean ownTagPending;
    /** How many see-through parts of the held item its mask has (HeldGlow). */
    int glows;
    /** Xaero's Minimap as laid out for this frame (Compat.xaeroMinimapState). */
    boolean hasMinimap;
    final float[] minimap = new float[11];
    /**
     * Xaero's minimap picture with nothing over it (XaeroMinimapLayer), one texel per screen pixel of its rectangle:
     * rgb the picture, a 0 as it shows / 1 something drawn over it / 0.5 not the picture. mapRect: lower left corner
     * (pixels, y up) and size of that rectangle on screen.
     */
    GpuTexture mapLayer;
    GpuTextureView mapLayerView;
    boolean hasMapLayer;
    final float[] mapRect = new float[4];

    /** Camera.yRot of this frame (what Xaero's minimap turns with). */
    float camYaw;
    /** GUI scale the minimap was laid out with. */
    int guiScale;
    final Matrix4f viewRot = new Matrix4f();
    final Matrix4f proj = new Matrix4f();
    // Debug: both candidates for proj, with and without vanilla's view bobbing.
    final Matrix4f projBob = new Matrix4f();
    final Matrix4f projPlain = new Matrix4f();
    long extractNs;
    ClientLevel level;

    private int rw, rh;
    private GpuFormat depthFormat;
    private boolean fullDepthFailed;

    /** The depth taken just before the held item, for the own-body lock; made when first needed. False if it cannot be. */
    boolean ensureFullDepth() {
        if (fullDepth != null) return true;
        if (fullDepthFailed || depthFormat == null) return false;
        GpuDevice device = RenderSystem.getDevice();
        try {
            int sampled = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC;
            fullDepth = device.createTexture("VFrameGen " + name + " depth before hand", sampled, depthFormat, rw, rh, 1, 1);
            fullDepthView = device.createTextureView(fullDepth);
            return true;
        } catch (RuntimeException e) {
            if (fullDepth != null) fullDepth.close();
            fullDepth = null;
            fullDepthView = null;
            fullDepthFailed = true;
            VFrameGen.LOGGER.warn("Could not allocate the depth for the own-body lock; it stays off", e);
            return false;
        }
    }

    /** The textures for translucent blocks. Throws when they cannot be made. */
    void ensureLayer() {
        if (layerDepthView != null) return;
        closeLayer(); // (what an attempt that failed halfway left)
        GpuDevice device = RenderSystem.getDevice();
        layer = device.createTexture("VFrameGen " + name + " translucent blocks",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, colorFormat, rw, rh, 1, 1);
        layerView = device.createTextureView(layer);
        layerDepth = device.createTexture("VFrameGen " + name + " depth with translucent blocks",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, depthFormat, rw, rh, 1, 1);
        for (int i = 0, w = rw, h = rh; i < 3; i++) {
            w = Math.ceilDiv(w, 8);
            h = Math.ceilDiv(h, 8);
            layerTiles[i] = device.createTexture("VFrameGen " + name + " translucent block tiles " + i,
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.R16_FLOAT, w, h, 1, 1);
            layerTilesView[i] = device.createTextureView(layerTiles[i]);
        }
        // Last: ensureLayer goes by it.
        layerDepthView = device.createTextureView(layerDepth);
    }

    /** The tiles of flattiles.fsh, across x up of them. Throws when they cannot be made. */
    void ensureFlat(int i, int across, int up) {
        if (flatTilesView[i] != null && flatTiles[i].getWidth(0) == across && flatTiles[i].getHeight(0) == up) return;
        closeFlat(i);
        GpuDevice device = RenderSystem.getDevice();
        flatTiles[i] = device.createTexture("VFrameGen " + name + " flat tiles " + i,
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA32_FLOAT, across, up, 1, 1);
        flatTilesView[i] = device.createTextureView(flatTiles[i]);
    }

    private void closeFlat(int i) {
        if (flatTilesView[i] != null) flatTilesView[i].close();
        if (flatTiles[i] != null) flatTiles[i].close();
        flatTilesView[i] = null;
        flatTiles[i] = null;
        flatNs[i] = 0;
    }

    void closeLayer() {
        layered = false;
        for (int i = 0; i < 3; i++) {
            if (layerTilesView[i] != null) layerTilesView[i].close();
            if (layerTiles[i] != null) layerTiles[i].close();
            layerTilesView[i] = null;
            layerTiles[i] = null;
        }
        if (layerView != null) layerView.close();
        if (layer != null) layer.close();
        if (layerDepthView != null) layerDepthView.close();
        if (layerDepth != null) layerDepth.close();
        layerView = layerDepthView = null;
        layer = layerDepth = null;
    }

    /** The minimap layer texture, made (or remade) at w x h. False if it cannot be. */
    boolean ensureMapLayer(int w, int h) {
        if (mapLayer != null && mapLayer.getWidth(0) == w && mapLayer.getHeight(0) == h) return true;
        closeMapLayer();
        if (w < 1 || h < 1 || w > 4096 || h > 4096) return false;
        try {
            GpuDevice device = RenderSystem.getDevice();
            mapLayer = device.createTexture("VFrameGen " + name + " minimap picture",
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
            mapLayerView = device.createTextureView(mapLayer);
            return true;
        } catch (RuntimeException e) {
            closeMapLayer();
            VFrameGen.LOGGER.warn("Could not allocate the minimap picture texture; the minimap is turned with what is over it", e);
            return false;
        }
    }

    private void closeMapLayer() {
        hasMapLayer = false;
        if (mapLayerView != null) mapLayerView.close();
        if (mapLayer != null) mapLayer.close();
        mapLayerView = null;
        mapLayer = null;
    }

    FrameSlot(String name) {
        this.name = name;
    }

    /** w/h: output (window) size; rw/rh: the size the world renders at (render scale). */
    void create(int w, int h, int rw, int rh, GpuFormat color, GpuFormat depthFormat) {
        release();
        GpuDevice device = RenderSystem.getDevice();
        int sampled = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC;
        world = device.createTexture("VFrameGen " + name + " world", sampled, color, w, h, 1, 1);
        // Also a render target: the glowing outline is drawn into it (FrameGenerator.blitOutlineIntoNoHand).
        noHand = device.createTexture("VFrameGen " + name + " world without hand", sampled | GpuTexture.USAGE_RENDER_ATTACHMENT, color, rw, rh, 1, 1);
        finalImage = device.createTexture("VFrameGen " + name + " final", sampled, color, w, h, 1, 1);
        // Also a render target: with a shader pack it is drawn from Iris' depth (not copyable).
        depth = device.createTexture("VFrameGen " + name + " depth", sampled | GpuTexture.USAGE_RENDER_ATTACHMENT, depthFormat, rw, rh, 1, 1);
        handDepth = device.createTexture("VFrameGen " + name + " hand depth", sampled, depthFormat, rw, rh, 1, 1);
        terrainDepth = device.createTexture("VFrameGen " + name + " depth before entities", sampled, depthFormat, rw, rh, 1, 1);
        terrainDepthView = device.createTextureView(terrainDepth);
        // The depth before the held item (own-body lock) is made on first use: ensureFullDepth.
        this.rw = rw;
        this.rh = rh;
        this.depthFormat = depthFormat;
        fullDepthFailed = false;
        colorFormat = color;
        mask = device.createTexture("VFrameGen " + name + " hand mask",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
        maskView = device.createTextureView(mask);
        // r: GUI, g: GUI or held item. Built once per real frame, after the GUI is drawn.
        fixedMask = device.createTexture("VFrameGen " + name + " GUI mask",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
        fixedMaskView = device.createTextureView(fixedMask);
        worldView = device.createTextureView(world);
        noHandView = device.createTextureView(noHand);
        finalView = device.createTextureView(finalImage);
        depthView = device.createTextureView(depth);
        handDepthView = device.createTextureView(handDepth);
        valid = false;
        hasFinal = false;
    }

    void release() {
        for (int i = 0; i < 2; i++) closeFlat(i);
        closeMapLayer();
        closeLayer();
        for (GpuTextureView v : new GpuTextureView[]{worldView, noHandView, finalView, depthView, handDepthView, maskView, terrainDepthView, fixedMaskView, fullDepthView}) {
            if (v != null) v.close();
        }
        for (GpuTexture t : new GpuTexture[]{world, noHand, finalImage, depth, handDepth, mask, terrainDepth, fixedMask, fullDepth}) {
            if (t != null) t.close();
        }
        worldView = noHandView = finalView = depthView = handDepthView = maskView = terrainDepthView = fixedMaskView = fullDepthView = null;
        world = noHand = finalImage = depth = handDepth = mask = terrainDepth = fixedMask = fullDepth = null;
        hasFullDepth = false;
        hasTerrainDepth = false;
        valid = false;
        hasFinal = false;
    }

    boolean usable() {
        return valid && hasFinal && world != null;
    }

    Quaternionf rotation(Quaternionf out) {
        return viewRot.getNormalizedRotation(out);
    }
}
