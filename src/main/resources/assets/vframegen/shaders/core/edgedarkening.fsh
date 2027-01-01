#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: the same places in the world as real frame B and real frame A show them, a small grid of them, to
// measure how much a shader pack darkens the picture towards the sides of the screen (EdgeDarkening).
//
// r: brightness in B, g: in A. b, a: squared distance from the middle of the screen in B and in A (uv units).
// r = -1: no such pair (off A's screen, or the held item).

#include <vframegen:depth.glsl>

uniform sampler2D WorldA;
uniform sampler2D WorldB;
uniform sampler2D DepthB;
uniform sampler2D MaskA; // lockmask.fsh
uniform sampler2D MaskB;

layout(std140) uniform EdgeProbe {
    mat4 BInvViewProj; // B NDC -> position relative to B's camera
    mat4 BToA;         // position relative to B's camera -> A clip
    vec4 Params;       // x: reversed Z, y: depth range zero-to-one, zw: 1 / size in pixels
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

bool marked(sampler2D mask, vec2 uv) {
    vec4 m = textureLod(mask, uv, 0.0);
    return max(max(m.r, m.g), max(m.b, m.a)) > 0.5;
}

float brightness(sampler2D world, vec2 uv) {
    vec3 c = vec3(0.0);
    for (int k = 0; k < 4; k++) c += textureLod(world, uv + (vec2(k & 1, k >> 1) * 4.0 - 2.0) * Params.zw, 0.0).rgb;
    return dot(c * 0.25, vec3(0.299, 0.587, 0.114));
}

void main() {
    vec2 uv = texCoord;
    fragColor = vec4(-1.0, 0.0, 0.0, 0.0);
    if (marked(MaskB, uv)) return;
    float d = depthAt(DepthB, uv);
    // The sky as something very far away, so that it has a place too.
    d = Params.x > 0.5 ? max(d, 1.0e-5) : min(d, 1.0 - 1.0e-5);
    vec4 p = BInvViewProj * vec4(uv * 2.0 - 1.0, Params.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (abs(p.w) < 1.0e-12) return;
    vec4 clip = BToA * vec4(p.xyz / p.w, 1.0);
    if (clip.w <= 1.0e-6) return;
    vec2 from = (clip.xy / clip.w) * 0.5 + 0.5;
    if (any(lessThan(from, vec2(0.0))) || any(greaterThan(from, vec2(1.0))) || marked(MaskA, from)) return;
    vec2 b = uv - 0.5, a = from - 0.5;
    fragColor = vec4(brightness(WorldB, uv), brightness(WorldA, from), dot(b, b), dot(a, a));
}
