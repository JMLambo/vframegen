#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: where things close to the camera went, for the search in reproject.fsh. That starts from where a pixel was if
// only the camera turned and from where nothing moved, and a post, a chain or a fence right in front of the camera that
// moved by more than its own width is at neither: it was split in two or lost pieces.
//
// A small picture, a pixel for every tile of a real frame: the nearest thing in each tile, drawn as a square over where
// it is in the generated frame. The nearest square wins (depth test). Left half: A, right half: B.
// Only for edges (something farther away is around it) and only if it moved by more than the turn of the camera.

uniform sampler2D TerrainA;
uniform sampler2D TerrainB;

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

layout(location = 0) flat out vec4 comesBy; // xy: from the generated frame to the real one (uv), z: 1

float nearnessAt(ivec2 at, ivec2 size, bool fromB) {
    at = clamp(at, ivec2(0), size - 1);
    float d = fromB ? texelFetch(TerrainB, at, 0).r : texelFetch(TerrainA, at, 0).r;
    return Params2.x > 0.5 ? d : 1.0 - d;
}

// The held item (with a shader pack it is in the depth too) is nearer than all else and stays where it is on the screen: taken
// for a thing close by, it hid the post or the fence next to it in here.
bool held(float near, bool fromB) {
    vec4 flags = fromB ? BFlags : AFlags;
    return flags.y > 0.5 && near > (Params2.x > 0.5 ? flags.z : 1.0 - flags.z);
}

// Where a pixel of the generated frame was if only the camera turned. z: 0 behind it.
vec3 turned(vec2 uv, mat4 viewProjRot) {
    vec4 a = DstInvViewProjRot * vec4(uv * 2.0 - 1.0, 1.0, 1.0), b = DstInvViewProjRot * vec4(uv * 2.0 - 1.0, 0.5, 1.0);
    vec3 dir = b.xyz / b.w - a.xyz / a.w;
    if (Params2.x < 0.5) dir = -dir; // without reversed Z, NDC z = 1 is the far end
    vec4 clip = viewProjRot * vec4(dir, 0.0);
    return clip.w <= 1.0e-6 ? vec3(0.0) : vec3(clip.xy / clip.w * 0.5 + 0.5, 1.0);
}

void main() {
    gl_Position = vec4(2.0, 2.0, 2.0, 1.0); // nothing drawn
    comesBy = vec4(0.0);
    ivec2 size = textureSize(TerrainA, 0);
    int tile = max(8, (size.y + 134) / 135); // (FrameGenerator.nearTile)
    ivec2 tiles = (size + tile - 1) / tile;
    int id = gl_VertexIndex / 6, v = gl_VertexIndex % 6;
    bool fromB = id >= tiles.x * tiles.y;
    if (fromB) id -= tiles.x * tiles.y;
    ivec2 corner = ivec2(id % tiles.x, id / tiles.x) * tile, best = corner;
    float high = 0.0, low = 1.0;
    for (int k = 0; k < 4; k++) {
        ivec2 at = corner + ivec2(k & 1, k >> 1) * (tile / 2);
        float n = nearnessAt(at, size, fromB);
        if (held(n, fromB)) continue;
        low = min(low, n);
        if (n > high) {
            high = n;
            best = at;
        }
    }
    if (high <= 1.0e-7) return; // sky
    for (int k = 0; k < 8 && high < 1.2 * low; k++) {
        float turn = 0.7854 * float(k);
        low = min(low, nearnessAt(best + ivec2(vec2(cos(turn), sin(turn)) * 6.0 * float(tile)), size, fromB));
    }
    if (high < 1.2 * low) return; // all one surface: the search finds that
    vec2 uv = (vec2(best) + 0.5) / vec2(size);
    float d = Params2.x > 0.5 ? high : 1.0 - high;
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    vec4 clip = (fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0);
    if (clip.w < 1.0e-4) return;
    vec2 to = clip.xy / clip.w * 0.5 + 0.5;
    if (any(greaterThan(abs(to - 0.5), vec2(0.55)))) return;
    vec3 start = turned(to, fromB ? BViewProjRot : AViewProjRot);
    if (length((uv - (start.z > 0.5 ? start.xy : to)) * vec2(size)) < float(tile)) return;
    comesBy = vec4(uv - to, 1.0, 1.0);
    vec2 side = vec2(v == 1 || v == 2 || v == 4 ? 1.0 : -1.0, v == 2 || v == 4 || v == 5 ? 1.0 : -1.0);
    vec2 at = clamp(to + side * 1.5 * float(tile) / vec2(size), 0.0, 1.0);
    at.x = (at.x + (fromB ? 1.0 : 0.0)) * 0.5;
    gl_Position = vec4(at * 2.0 - 1.0, 1.0 / (1.0 + clip.w), 1.0);
}
