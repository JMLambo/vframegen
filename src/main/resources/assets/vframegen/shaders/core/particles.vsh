#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: the game's opaque particles, flat squares, each where it is in the generated frame, for reproject.fsh's BITS
// pass to fill (BITMARKS: where it was in the source, to mark its pixels there; those of B from square 8192 on).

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
    vec4 DepthSize; // xy: size of every depth texture here (pixels), for depth.glsl
};

// Per particle 6 texels: middle and half size in A (relative to its camera; size 0: not in it), rotation there, the same
// in B, then in the output, relative to A's camera (FrameGenerator.putParticles).
uniform samplerBuffer Bits;

layout(location = 0) out vec4 spotA; // the point in A's clip space
layout(location = 1) out vec4 spotB;
layout(location = 2) flat out vec2 known; // above 0: A, B has it
layout(location = 3) flat out int bitSource;

vec3 corner(int row, vec2 c) {
    vec4 middle = texelFetch(Bits, row), q = texelFetch(Bits, row + 1);
    vec3 v = vec3(c, 0.0);
    return middle.xyz + middle.w * (v + 2.0 * cross(q.xyz, cross(q.xyz, v) + q.w * v));
}

void main() {
    int id = gl_VertexIndex / 6, k = gl_VertexIndex % 6;
    vec2 c = vec2(k == 1 || k == 2 || k == 4 ? 1.0 : -1.0, k == 2 || k == 4 || k == 5 ? 1.0 : -1.0);
    bitSource = id >= 8192 ? 1 : 0;
    int row = (id & 8191) * 6;
    known = vec2(texelFetch(Bits, row).w, texelFetch(Bits, row + 2).w);
    spotA = AViewProjRot * vec4(corner(row, c), 1.0);
    spotB = BViewProjRot * vec4(corner(row + 2, c), 1.0);
#ifdef BITMARKS
    // Bigger by three pixels on each side, for its smoothed edge there.
    if ((bitSource > 0 ? known.y : known.x) <= 0.0) gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
    else {
        int own = row + (bitSource > 0 ? 2 : 0);
        mat4 view = bitSource > 0 ? BViewProjRot : AViewProjRot;
        vec4 middle = texelFetch(Bits, own);
        float far = (view * vec4(middle.xyz, 1.0)).w, up = length(vec3(view[0].y, view[1].y, view[2].y));
        c *= 1.0 + min(6.0 * Params2.w * max(far, 0.05) / (up * max(middle.w, 1.0e-4)), 4.0);
        gl_Position = view * vec4(corner(own, c), 1.0);
        if (bitSource > 0) spotB = gl_Position; else spotA = gl_Position;
        gl_Position.z = 0.5 * gl_Position.w;
    }
#else
    // Bigger by a pixel and a half on each side, for its smoothed edge.
    vec4 middle = texelFetch(Bits, row + 4);
    float far = (ADstViewProj * vec4(middle.xyz, 1.0)).w, up = length(vec3(ADstViewProj[0].y, ADstViewProj[1].y, ADstViewProj[2].y));
    c *= 1.0 + min(3.0 * Params2.w / Out.x * max(far, 0.05) / (up * max(middle.w, 1.0e-4)), 4.0);
    spotA = AViewProjRot * vec4(corner(row, c), 1.0);
    spotB = BViewProjRot * vec4(corner(row + 2, c), 1.0);
    gl_Position = ADstViewProj * vec4(corner(row + 4, c), 1.0);
    // One that is not in the frame nearer in time is gone already, or not there yet.
    if ((Mix.x >= 0.5 ? known.y : known.x) <= 0.0) gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
#endif
}
