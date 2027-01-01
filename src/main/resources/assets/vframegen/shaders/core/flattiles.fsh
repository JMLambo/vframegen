#version 330
#extension GL_ARB_separate_shader_objects : require
#extension GL_ARB_texture_gather : require

// VFrameGen: which tiles of a real frame can be moved as a whole (flatmap.vsh), without a search. Made once per real frame, a
// pixel a tile. SECOND: the frame is B in the block below.
// x, y: the farthest and the nearest thing in the tile (nearness as in reproject.fsh, 0: sky).
// z: 0: no, something in it moves by itself, or is the held item, 1: yes, if w is little enough, 2: yes, and with see-through
// blocks (LAYER), -1: all of it is behind the held item.
// w: how far what is in it, and right beside it, is from one flat surface (nearness). -1: the held item, or the reach of its
// blurred edge, is in it.

uniform sampler2D Depth;
uniform sampler2D Other;  // the depth without mobs and particles, or with LAYER the blocks' colour (a: 0 where there is none)
uniform sampler2D Mask;   // the held item
#ifdef LAYER
uniform sampler2D Ground; // the depth without mobs, particles and see-through blocks
#endif

// (The same block as in reproject.fsh.)
layout(std140) uniform FrameGen {
    mat4 DstInvViewProjRot; // output NDC -> view direction (rotation only)
    mat4 AInvViewProj;      // A NDC -> position relative to A's camera
    mat4 ADstViewProj;      // position relative to A's camera -> output clip
    mat4 AViewProjRot;      // direction -> A clip
    mat4 BInvViewProj;
    mat4 BDstViewProj;
    mat4 BViewProjRot;
    vec4 Params;   // x: GUI diff threshold, y: debug tint, z: sharpness, w: debug view
    vec4 Params2;  // x: reversed Z, y: depth range zero-to-one, z: 1/width, w: 1/height
    vec4 AFlags;   // x: hand buffer valid, y: near-depth hand lock, z: its depth threshold, w: use depth
    vec4 BFlags;
    vec4 Mix;      // x: position between A (0) and B (1), y: mobs move with their body only (setting entityRotation),
                   // z: a shader pack's darkening towards the screen edges (0: none), w: 1: dark places more
    vec4 EntCount; // x: entities in A, y: in B, z/w: TerrainA/B valid
    // Per source, 32 x (box min (w: screen motion x), box max (w: y), motion to the output frame (w:
    // body turn, radians), screen rectangle in the output, position it turns about), relative to its camera.
    vec4 EntA[160];
    vec4 EntB[160];
    mat4 AToB;      // position relative to A's camera -> B clip (optical flow)
    mat4 BToA;      // position relative to B's camera -> A clip
    vec4 FlowParams; // x: optical flow on, y: trusted forward/backward disagreement (pixels^2), zw: texel value -> uv
    vec4 FlowLimits; // x: smallest residual used (pixels), y: largest, zw: measured image size (pixels)
    vec4 Out;        // x: output pixels per full-resolution pixel (the render scale in the LOWRES pass, else 1),
                     // y: LOWRES reads NoHand, the image the real frames are upscaled from,
                     // z: World is the temporal upscaler's image (read with Catmull-Rom),
                     // w: autoHudMotion on (any mod's world-anchored HUD is found, LABELMARKS, and moved)
    // Xaero's rotating minimap, per source: centre and half size (output pixels, y up; w: on), then
    // the turn to the output frame (radians), the radius at its centre (player arrow) kept still and, in z,
    // 1 for a round map (turned inside its disc, not its square).
    vec4 MapA;
    vec4 MapA2;
    vec4 MapB;
    vec4 MapB2;
    // Where each source's minimap picture (MapA / MapB, nothing of the rest of the HUD over it) is on screen:
    // lower left corner and size (output pixels, y up); empty without one.
    vec4 LayerA;
    vec4 LayerB;
};

layout(location = 0) out vec4 fragColor;

#ifdef SECOND
#define FLAGS BFlags
#define HAS_GROUND EntCount.w
#else
#define FLAGS AFlags
#define HAS_GROUND EntCount.z
#endif

float nearnessAt(ivec2 at) {
    float d = texelFetch(Depth, at, 0).r;
    return Params2.x > 0.5 ? d : 1.0 - d;
}

// Whether something is there that moves by itself.
bool loose(ivec2 at, float n) {
    if (HAS_GROUND < 0.5) return false;
#ifdef LAYER
    if (texelFetch(Other, at, 0).a > 0.0) return false;
    float t = texelFetch(Ground, at, 0).r;
#else
    float t = texelFetch(Other, at, 0).r;
#endif
    return abs((Params2.x > 0.5 ? t : 1.0 - t) - n) > 1.0e-7;
}

// The held item, or its shape's soft edge: nothing of the world to see.
bool held(ivec2 at) {
    vec4 m = texelFetch(Mask, at * textureSize(Mask, 0) / textureSize(Depth, 0), 0);
    return (FLAGS.y > 0.5 && max(m.g, m.b) > 0.5) || (FLAGS.x > 0.5 && m.g > 0.1);
}

void main() {
    ivec2 size = textureSize(Depth, 0), last = size - 1;
    int tile = max(8, (size.y + 134) / 135);
    ivec2 corner = ivec2(gl_FragCoord.xy) * tile;
    // Depth goes evenly across a flat surface: from three corners, what it is everywhere else in the tile.
    float a = nearnessAt(min(corner, last)), b = nearnessAt(min(corner + ivec2(tile, 0), last)), c = nearnessAt(min(corner + ivec2(0, tile), last));
    vec2 span = vec2(max(min(corner + tile, last) - corner, ivec2(1)));
    vec2 slope = vec2(b - a, c - a) / span;
    float low = 1.0, high = 0.0, off = 0.0;
    int with = 0, count = 0;
    bool whole = true;
    // (Every other pixel for all but the depth: the item, a mob and a block are never a single one.)
    int hidden = 0;
    for (int y = 0; y <= tile; y += 4) {
        for (int x = 0; x <= tile; x += 4) if (held(min(corner + ivec2(x, y), last))) hidden++;
    }
    whole = hidden == 0;
    if (hidden > 0) {
        for (int y = 0; y < tile; y++) {
            for (int x = 0; x < tile; x++) {
                ivec2 at = min(corner + ivec2(x, y), last);
                if (held(at)) continue;
                float n = nearnessAt(at);
                low = min(low, n);
                high = max(high, n);
                count++;
            }
        }
    } else {
        // Four pixels at a time.
        count = 1;
        for (int y = 0; y < tile; y += 2) {
            for (int x = 0; x < tile; x += 2) {
                // (Not textureGather: see depth.glsl. In its order.)
                ivec2 at = min(corner + ivec2(x, y), last), to = min(at + 1, last);
                vec4 n = vec4(texelFetch(Depth, ivec2(at.x, to.y), 0).r, texelFetch(Depth, to, 0).r,
                        texelFetch(Depth, ivec2(to.x, at.y), 0).r, texelFetch(Depth, at, 0).r);
                if (Params2.x < 0.5) n = 1.0 - n;
                low = min(low, min(min(n.x, n.y), min(n.z, n.w)));
                high = max(high, max(max(n.x, n.y), max(n.z, n.w)));
                vec4 flat4 = vec4(a + dot(slope, vec2(x, y))) + vec4(slope.y, slope.x + slope.y, slope.x, 0.0);
                vec4 differ = abs(n - flat4);
                off = max(off, max(max(differ.x, differ.y), max(differ.z, differ.w)));
            }
        }
    }
    vec2 far = vec2(min(corner + tile, last) - corner);
    off = max(off, abs(nearnessAt(min(corner + tile, last)) - a - dot(slope, far)));
    int asked = 0;
#ifdef LAYER
    // (Every pixel: the outline of the block the player looks at is only one or two wide.)
    for (int y = 0; y < tile && whole; y++) {
        for (int x = 0; x < tile; x++) {
            if (texelFetch(Other, min(corner + ivec2(x, y), last), 0).a > 0.0) with++;
            asked++;
        }
    }
#endif
    for (int y = 0; y <= tile && whole; y += 2) {
        for (int x = 0; x <= tile; x += 2) {
            ivec2 at = min(corner + ivec2(x, y), last);
            if (loose(at, nearnessAt(at))) whole = false;
        }
    }
    if (count == 0) {
        fragColor = vec4(0.0, 0.0, -1.0, -1.0); // all of it behind the item
        return;
    }
#ifdef LAYER
    // (The side of a block: only as good as one surface if what is around it moves alike.)
    if (with != 0 && with != asked) off = max(off, high - low);
#endif
    // Right beside something nearer (or the sky beside anything): its smooth edge reaches into this tile.
    for (int k = 0; k < 16 && whole; k++) {
        int side = k >> 2, along = (k & 3) * (tile + 8) / 3 - 4, out1 = side < 2 ? -4 : tile + 4;
        ivec2 at = corner + ((side & 1) == 0 ? ivec2(along, out1) : ivec2(out1, along));
        if (any(lessThan(at, ivec2(0))) || any(greaterThan(at, last))) continue;
        float n = nearnessAt(at);
        // (Nearer than the surface would be there: seen at a flat angle, that itself comes a lot nearer in a few pixels.)
        float there = max(a + dot(slope, vec2(at - corner)), 0.0);
        if (n > there * 1.25 + 1.0e-7) off = max(off, n - there);
#ifdef LAYER
        if ((texelFetch(Other, at, 0).a > 0.0) != (with > 0)) off = max(off, abs(n - there));
#endif
        if (loose(at, n) || held(at)) whole = false;
    }
    fragColor = vec4(low, high, whole ? (with > 0 ? 2.0 : 1.0) : 0.0, hidden > 0 ? -1.0 : off);
}
