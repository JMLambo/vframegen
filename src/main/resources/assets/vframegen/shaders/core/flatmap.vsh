#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: where the flat pieces of both real frames are in the generated frame (flattiles.fsh says which are flat): a
// picture with, for every pixel, where in the real frame it comes from. A flat tile is moved with its corners, and that is
// exact, however close it is. The nearest wins (depth test), the frame nearer in time before the other.
// A tile that is not flat enough covers all it can reach, as a mark: reproject.fsh searches there.

uniform sampler2D DepthA;
uniform sampler2D DepthB;
uniform sampler2D TilesA;
uniform sampler2D TilesB;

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

layout(location = 0) out vec2 from;     // the spot in the real frame (uv)
layout(location = 2) out vec3 spot; // where in the generated frame (clip space, x, y and w)
layout(location = 1) flat out vec2 kind; // x: 0 a mark, 1 flat, 2 flat with see-through blocks; y: 1: B

float nearnessAt(ivec2 at, bool fromB) {
    float d = fromB ? texelFetch(DepthB, at, 0).r : texelFetch(DepthA, at, 0).r;
    return Params2.x > 0.5 ? d : 1.0 - d;
}

// The point at that spot and depth, in the generated frame's clip space, not divided (so the sky works as well: its last is 0).
vec4 landing(vec2 uv, float near, bool fromB, out float scale) {
    float d = Params2.x > 0.5 ? near : 1.0 - near;
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w < 0.0) p = -p;
    scale = p.w;
    return (fromB ? BDstViewProj : ADstViewProj) * p;
}

void main() {
    gl_Position = vec4(2.0, 2.0, 2.0, 1.0); // nothing drawn
    from = kind = vec2(0.0);
    spot = vec3(0.0, 0.0, 1.0);
    ivec2 size = textureSize(DepthA, 0), tiles = textureSize(TilesA, 0);
    int tile = max(8, (size.y + 134) / 135); // (FrameGenerator.nearTile)
    int id = gl_VertexIndex / 6, v = gl_VertexIndex % 6;
    bool fromB = id >= tiles.x * tiles.y;
    if (fromB) id -= tiles.x * tiles.y;
    ivec2 at = ivec2(id % tiles.x, id / tiles.x), corner = at * tile;
    vec4 info = fromB ? texelFetch(TilesB, at, 0) : texelFetch(TilesA, at, 0);
    if (info.z < -0.5) return;
    ivec2 side = ivec2(v == 1 || v == 2 || v == 4 ? 1 : 0, v == 2 || v == 4 || v == 5 ? 1 : 0);
    bool first = fromB == (Mix.x >= 0.5);
    float scale;
    // Flat enough: what is off the surface would land less than a quarter of a pixel from where it is taken to.
    bool whole = info.z > 0.5;
    if (whole && info.w > 0.004 * info.x + 1.0e-7) {
        vec2 middle = (vec2(corner) + 0.5 * float(tile)) / vec2(size);
        vec4 c = landing(middle, info.x, fromB, scale), d = landing(middle, min(info.x + info.w, 1.0), fromB, scale);
        whole = c.w > 1.0e-7 && d.w > 1.0e-7 && length((c.xy / c.w - d.xy / d.w) * 0.5 * vec2(size)) < 0.25;
    }
    kind = vec2(whole ? info.z : 0.0, fromB ? 1.0 : 0.0);
    if (whole) {
        ivec2 texel = min(corner + side * tile, size - 1);
        from = (vec2(texel) + 0.5) / vec2(size);
        vec4 c = landing(from, nearnessAt(texel, fromB), fromB, scale);
        gl_Position = vec4(c.xy, 0.01 * scale, c.w);
    } else {
        vec2 low = vec2(2.0), high = vec2(-2.0);
        float close = 0.0;
        for (int k = 0; k < 8; k++) {
            vec2 uv = (vec2(corner) + vec2(k & 1, (k >> 1) & 1) * float(tile + 1)) / vec2(size);
            vec4 c = landing(uv, k < 4 ? info.x * 0.998 : min(info.y * 1.002, 1.0), fromB, scale);
            c /= max(c.w, 1.0e-3 * max(scale, 1.0e-6));
            low = min(low, c.xy);
            high = max(high, c.xy);
            close = max(close, 0.01 * scale / max(c.w, 1.0e-3 * max(scale, 1.0e-6)));
        }
        close = min(close, 0.99);
        vec2 to = mix(low - 2.0 / vec2(size), high + 2.0 / vec2(size), vec2(side));
        gl_Position = vec4(to, close, 1.0);
        from = (vec2(corner) + 0.5 * float(tile)) / vec2(size);
    }
    // (The other frame's are behind all of this one's.)
    gl_Position.z = 0.5 * gl_Position.z + (first ? 0.5 * gl_Position.w : 0.0);
    spot = gl_Position.xyw;
}
