#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: how much of the change of the light (lightspread.fsh) has happened by the time of the generated frame, in a: 0 as in
// real frame A, 1 as in B. The player's own shadow moves along with the player. On the way back along that move, how the
// light changed adds up to how it was: so where the edge of the shadow is by now is known, whatever the wall looks like.
// Where that comes to nothing sensible it is another shadow: by the time alone.

#include <vframegen:depth.glsl>

uniform sampler2D Light;
#ifndef SMOOTH
uniform sampler2D Map;
uniform sampler2D DepthA;
uniform sampler2D DepthB;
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

#ifndef SMOOTH
// How much brighter B is than A at that place in the generated frame.
float change(vec4 clip, out bool seen) {
    vec2 uv = clip.xy / clip.w * 0.5 + 0.5;
    seen = clip.w > 1.0e-4 && all(greaterThan(uv, vec2(-0.02))) && all(lessThan(uv, vec2(1.02)));
    return seen ? dot(textureLod(Light, uv, 0.0).rgb, vec3(0.3, 0.6, 0.1)) : 0.0;
}
#endif

void main() {
#ifdef SMOOTH
    // Second: evenly over the squares around, the most by where the light changed the most.
    ivec2 mid = ivec2(gl_FragCoord.xy), last = textureSize(Light, 0) - 1;
    fragColor = texelFetch(Light, mid, 0);
    float sum = Mix.x * 0.002, total = 0.002;
    for (int k = 0; k < 49; k++) {
        ivec2 by = ivec2(k % 7, k / 7) - 3;
        vec4 l = texelFetch(Light, clamp(mid + by, ivec2(0), last), 0);
        if (l.a < 0.0) continue;
        float w = abs(dot(l.rgb, vec3(0.3, 0.6, 0.1))) * exp(-0.2 * float(by.x * by.x + by.y * by.y));
        sum += l.a * w;
        total += w;
    }
    fragColor.a = sum / total;
#else
    ivec2 at = ivec2(gl_FragCoord.xy), size = textureSize(Light, 0);
    vec2 uv = (vec2(at) + 0.5) / vec2(size);
    fragColor = vec4(texelFetch(Light, at, 0).rgb, -1.0); // (a: -1 not known)
    float whole = dot(fragColor.rgb, vec3(0.3, 0.6, 0.1));
    vec4 way = BDstViewProj[3] - ADstViewProj[3]; // from A's camera to B's
    if (abs(whole) < 0.04 || dot(abs(way.xyw), vec3(1.0)) < 1.0e-4) return;
    // Where that is, by either frame.
    vec4 map = vec4(0.0);
    for (int k = 0; k < 25 && map.z < 0.5; k++) {
        // (Not known here: the nearest that is. How far away the world is changes little from one square to the next.)
        float turn = 0.7854 * float(k), reach = k == 0 ? 0.0 : float((k + 7) / 8);
        map = textureLod(Map, uv + vec2(cos(turn), sin(turn)) * reach / vec2(size), 0.0);
    }
    bool fromB = map.z > 0.5 ? map.w > 1.5 : Mix.x >= 0.5;
    vec2 from = clamp(map.z > 0.5 ? uv + map.xy : uv, 0.0, 1.0);
    float d = fromB ? depthAt(DepthB, from) : depthAt(DepthA, from);
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(from * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (abs(p.w) < 1.0e-6) return;
    float far = ((fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0)).w;
    vec4 here = vec4((uv * 2.0 - 1.0) * far, 0.0, far);
    // Back along the move, and on along it: either way ends where the shadow's edge has not been.
    float gone = 0.0, sure = 0.0;
    for (int side = 0; side < 2; side++) {
        float sum = 0.0;
        bool all_ = true;
        for (int j = 0; j < 4; j++) {
            float a = side == 0 ? -float(j) : float(j + 1) - Mix.x, b = side == 0 ? -float(j) - Mix.x : float(j + 1);
            bool s, t;
            sum += change(here + way * a, s) - change(here + way * b, t);
            if (j == 0) all_ = s && t;
        }
        float part = sum / whole;
        float good = all_ ? 1.0 - smoothstep(0.1, 0.5, abs(part - clamp(part, 0.0, 1.0))) : 0.0;
        gone += clamp(part, 0.0, 1.0) * good;
        sure += good;
    }
    if (sure > 0.2) fragColor.a = gone / sure;
#endif
}
