#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: marks (in the depth buffer) the squares of the screen that reproject.fsh's LAYER pass has to draw. Most have
// no translucent block in reach, and searching for one at every pixel cost as much there as on the blocks. Six vertices
// a square; the squares to leave out have no area.
//
// A block is looked for where the square was in the source if it were infinitely far away (the turn of the camera; near
// the edges of a wide view that stretches it), and up to REACH pixels around that for the camera's own movement. If the
// nearest block moved farther than that, the square is drawn.

uniform sampler2D Layer;    // only for its size: that of the picture generated frames are built from
uniform sampler2D TilesA;   // blocktiles.fsh: 64 x 64 pixels of A each
uniform sampler2D CoarseA;  // 512 x 512
#ifdef INTERPOLATE
uniform sampler2D TilesB;
uniform sampler2D CoarseB;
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
                     // w: autoHudMotion on (any mod's world-anchored HUD is found and moved)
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
    vec4 DepthScale; // xy: size of every depth texture here (pixels), less 0.002 (depth.glsl)
};

const float SQUARE = 64.0, REACH = 32.0;

vec3 projectDirection(vec2 uvDst, mat4 srcViewProjRot) {
    vec2 ndc = uvDst * 2.0 - 1.0;
    vec4 a = DstInvViewProjRot * vec4(ndc, 1.0, 1.0);
    vec4 b = DstInvViewProjRot * vec4(ndc, 0.5, 1.0);
    vec3 dir = b.xyz / b.w - a.xyz / a.w;
    if (Params2.x < 0.5) dir = -dir; // without reversed Z, NDC z = 1 is the far end
    vec4 clip = srcViewProjRot * vec4(dir, 0.0);
    if (clip.w <= 1.0e-6) return vec3(-1.0, -1.0, 0.0);
    return vec3((clip.xy / clip.w) * 0.5 + 0.5, 1.0);
}

// Where a point of the source at uv and nearness is in the output.
vec2 landing(vec2 uv, float nearness, mat4 invViewProj, mat4 dstViewProj) {
    float d = Params2.x > 0.5 ? nearness : 1.0 - nearness;
    vec4 p = invViewProj * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    vec4 clip = dstViewProj * vec4(p.xyz / p.w, 1.0);
    return clip.w <= 1.0e-6 ? vec2(1.0e4) : clip.xy / clip.w * 0.5 + 0.5;
}

bool inReach(vec2 uv, sampler2D tiles, sampler2D coarse, mat4 invViewProj, mat4 dstViewProj, mat4 viewProjRot, vec4 flags,
             vec2 size) {
    float nearest = 0.0;
    ivec2 n = textureSize(coarse, 0);
    for (int y = 0; y < n.y; y++) {
        for (int x = 0; x < n.x; x++) nearest = max(nearest, texelFetch(coarse, ivec2(x, y), 0).r);
    }
    if (nearest <= 0.0) return false;
    vec3 sky = projectDirection(uv, viewProjRot);
    if (sky.z < 0.5) return true;
    vec2 low = sky.xy * size, high = low;
    for (int i = 0; i < 4; i++) {
        vec3 corner = projectDirection(uv + (vec2(i & 1, i >> 1) - 0.5) * SQUARE / size, viewProjRot);
        if (corner.z < 0.5) return true;
        low = min(low, corner.xy * size);
        high = max(high, corner.xy * size);
    }
    // How much larger the square was in the source.
    float stretch = max(1.0, max(high.x - low.x, high.y - low.y) / SQUARE);
    if (stretch > 4.0) return true;
    if (flags.w > 0.5) {
        nearest *= nearest;
        nearest *= nearest;
        // (Against where the sky there lands: the output's own turn is in both.)
        vec2 moved = (landing(sky.xy, nearest, invViewProj, dstViewProj) - uv) * size;
        if (max(abs(moved.x), abs(moved.y)) * stretch > REACH * 0.8) return true;
    }
    // (Past the edge of the screen the pixels at the edge are used.)
    ivec2 last = textureSize(tiles, 0) - 1;
    ivec2 from = clamp(ivec2(floor((low - REACH) / SQUARE)), ivec2(0), last), to = clamp(ivec2(floor((high + REACH) / SQUARE)), ivec2(0), last);
    for (int y = from.y; y <= to.y; y++) {
        for (int x = from.x; x <= to.x; x++) {
            if (texelFetch(tiles, ivec2(x, y), 0).r > 0.0) return true;
        }
    }
    return false;
}

void main() {
    vec2 size = vec2(textureSize(Layer, 0));
    ivec2 squares = textureSize(TilesA, 0);
    int square = gl_VertexIndex / 6, corner = gl_VertexIndex % 6;
    ivec2 at = ivec2(square % squares.x, square / squares.x);
    vec2 middle = (vec2(at) + 0.5) * SQUARE / size;
    bool draw = inReach(middle, TilesA, CoarseA, AInvViewProj, ADstViewProj, AViewProjRot, AFlags, size);
#ifdef INTERPOLATE
    draw = draw || inReach(middle, TilesB, CoarseB, BInvViewProj, BDstViewProj, BViewProjRot, BFlags, size);
#endif
    ivec2 to = at + ivec2(corner == 1 || corner == 2 || corner == 4 ? 1 : 0, corner == 2 || corner == 4 || corner == 5 ? 1 : 0);
    vec2 uv = draw ? min(vec2(to) * SQUARE / size, 1.0) : vec2(0.0);
    // The far end: the LAYER pass is drawn in front of it, but not of the rest (0).
    gl_Position = vec4(uv * 2.0 - 1.0, 1.0, 1.0);
}
