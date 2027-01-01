#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: what the world looked like behind the held item, remembered from earlier real frames.
//
// With a shader pack the held item is part of the picture, so a real frame has nothing for the scenery
// behind it. That scenery was usually beside the item a frame or two earlier. This pass runs once per real
// frame: where the frame shows the world, that; behind the item (and what the pack smears around it) and
// behind mobs, the memory so far, moved to this frame's camera by its own depth.
//
// rgb: the world. a: its depth as a nearness (0: sky, bigger: nearer), -1: nothing remembered.

#include <vframegen:depth.glsl>

uniform sampler2D World;
uniform sampler2D Depth;
uniform sampler2D Mask;    // lockmask.fsh
uniform sampler2D Terrain; // depth before entities
uniform sampler2D Prev;    // the memory so far, in the previous frame's camera
#ifdef PICTURE
// The finished picture instead, translucent blocks in it: remembered by their depth.
uniform sampler2D Surface; // depth with translucent blocks
#endif

#ifdef LIGHT
uniform sampler2D Light;   // how the light changed from the previous frame to this one (lightspread.fsh)
#endif

layout(std140) uniform SceneMemory {
    mat4 PrevInvViewProj; // previous NDC -> position relative to the previous camera
    mat4 PrevToCur;       // position relative to the previous camera -> this frame's clip space
    mat4 CurInvRot;       // this frame's NDC -> direction
    mat4 PrevRot;         // direction -> previous clip space
    vec4 Params;          // x: reversed Z, y: depth range zero-to-one, zw: size in pixels
    vec4 Params2;         // x: Prev holds something, y: Terrain is valid, zw: the pack's darkening (moveDarkening)
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

vec4 prevAt(vec2 uv) {
    // Filtered, but never across the border of what is remembered (a = -1 there): a filtered a >= 0 can still
    // have a black, empty texel mixed in, so each of the four is looked at.
    ivec2 last = ivec2(Params.zw) - 1;
    ivec2 at = ivec2(floor(uv * Params.zw - 0.5));
    for (int k = 0; k < 4; k++) {
        if (texelFetch(Prev, clamp(at + ivec2(k & 1, k >> 1), ivec2(0), last), 0).a < 0.0) {
            return texelFetch(Prev, clamp(ivec2(uv * Params.zw), ivec2(0), last), 0);
        }
    }
    return textureLod(Prev, uv, 0.0);
}

// The remembered colour between its pixels, as sharp as it was (Catmull-Rom, kept within the four nearest). The
// memory is moved again with every real frame, and a plain filtered read each time blurred it more and more:
// next to the held item, generated frames were soft where real ones are sharp, a flicker in slow turns.
vec3 sharpPrev(vec2 uv, vec2 size) {
    vec2 pos = uv * size - 0.5;
    ivec2 at = ivec2(floor(pos)), last = ivec2(size) - 1;
    vec2 f = pos - vec2(at);
    vec4 wx = vec4(f.x * (-0.5 + f.x * (1.0 - 0.5 * f.x)), 1.0 + f.x * f.x * (-2.5 + 1.5 * f.x),
                   f.x * (0.5 + f.x * (2.0 - 1.5 * f.x)), f.x * f.x * (-0.5 + 0.5 * f.x));
    vec4 wy = vec4(f.y * (-0.5 + f.y * (1.0 - 0.5 * f.y)), 1.0 + f.y * f.y * (-2.5 + 1.5 * f.y),
                   f.y * (0.5 + f.y * (2.0 - 1.5 * f.y)), f.y * f.y * (-0.5 + 0.5 * f.y));
    vec3 sum = vec3(0.0), lo = vec3(1.0e9), hi = vec3(-1.0e9);
    float total = 0.0;
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            vec4 c = texelFetch(Prev, clamp(at + ivec2(x - 1, y - 1), ivec2(0), last), 0);
            if (c.a < 0.0) continue; // nothing remembered there
            float w = wx[x] * wy[y];
            sum += c.rgb * w;
            total += w;
            if ((x == 1 || x == 2) && (y == 1 || y == 2)) {
                lo = min(lo, c.rgb);
                hi = max(hi, c.rgb);
            }
        }
    }
    if (total < 0.5 || hi.x < lo.x) return texelFetch(Prev, clamp(ivec2(uv * size), ivec2(0), last), 0).rgb;
    return clamp(sum / total, lo, hi);
}

// A shader pack's darkening towards the screen edges (measured: EdgeDarkening) stays where it is on the screen
// when a pixel moves: taken off for where it was read, put back for where it is shown.
vec3 moveDarkening(vec3 c, vec2 from, vec2 to) {
    if (Params2.z <= 0.0 || from == to) return c;
    vec2 a = from - 0.5, b = to - 0.5;
    float qa = min(Params2.z * dot(a, a), 0.95), qb = min(Params2.z * dot(b, b), 0.95);
    if (Params2.w < 0.5) return c * ((1.0 - qb) / (1.0 - qa));
    // It darkens by 1 - q * (1 - x), x: the brightness before it (EdgeDarkening.undarkened).
    float l = dot(c, vec3(0.299, 0.587, 0.114));
    if (l <= 1.0e-5 || l >= 1.0) return c;
    float x = qa < 1.0e-4 ? l : (qa - 1.0 + sqrt((1.0 - qa) * (1.0 - qa) + 4.0 * qa * l)) / (2.0 * qa);
    return c * ((1.0 - qb * (1.0 - x)) / (1.0 - qa * (1.0 - x)));
}

// Where a remembered spot is in this frame. z: 0 behind the camera, or nothing remembered there, or the sky. near: its nearness in
// the previous frame, now: in this one.
vec3 lands(vec2 uv, out float near, out float now) {
    now = 0.0;
    near = any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0))) ? -1.0
            : texelFetch(Prev, clamp(ivec2(uv * Params.zw), ivec2(0), ivec2(Params.zw) - 1), 0).a;
    if (near <= 1.0e-7) return vec3(0.0);
    float d = Params.x > 0.5 ? near : 1.0 - near;
    vec4 p = PrevInvViewProj * vec4(uv * 2.0 - 1.0, Params.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    vec4 clip = PrevToCur * vec4(p.xyz / p.w, 1.0);
    if (clip.w <= 1.0e-6) return vec3(0.0);
    float z = clip.z / clip.w;
    if (Params.y < 0.5) z = z * 0.5 + 0.5;
    now = max(Params.x > 0.5 ? z : 1.0 - z, 0.0);
    return vec3(clip.xy / clip.w * 0.5 + 0.5, 1.0);
}

vec4 remembered(vec2 uvDst) {
    vec2 ndc = uvDst * 2.0 - 1.0;
    vec4 a = CurInvRot * vec4(ndc, 1.0, 1.0);
    vec4 b = CurInvRot * vec4(ndc, 0.5, 1.0);
    vec3 dir = b.xyz / b.w - a.xyz / a.w;
    if (Params.x < 0.5) dir = -dir;
    vec4 s = PrevRot * vec4(dir, 0.0);
    bool behind = s.w <= 1.0e-6;
    vec2 skyUv = behind ? uvDst : (s.xy / s.w) * 0.5 + 0.5;
    vec4 best = vec4(0.0, 0.0, 0.0, -1.0);
    vec2 bestUv = uvDst, closest = uvDst;
    float closestErr = 1.0e9;
    for (int chain = behind ? 1 : 0; chain < 2; chain++) {
        vec2 uv = chain == 0 ? skyUv : uvDst;
        for (int i = 0; i < 5; i++) {
            if (any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) break;
            vec4 m = prevAt(uv);
            if (m.a < 0.0) break;
            vec2 landed;
            if (m.a <= 1.0e-7) {
                if (behind) break;
                landed = uvDst + (uv - skyUv);
            } else {
                float d = Params.x > 0.5 ? m.a : 1.0 - m.a;
                vec4 p = PrevInvViewProj * vec4(uv * 2.0 - 1.0, Params.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
                if (abs(p.w) < 1.0e-12) break;
                vec4 clip = PrevToCur * vec4(p.xyz / p.w, 1.0);
                if (clip.w <= 1.0e-6) break;
                landed = (clip.xy / clip.w) * 0.5 + 0.5;
                // Its depth as this camera sees it.
                float z = clip.z / clip.w;
                if (Params.y < 0.5) z = z * 0.5 + 0.5;
                m.a = max(Params.x > 0.5 ? z : 1.0 - z, 0.0);
            }
            float err = length((landed - uvDst) * Params.zw);
            if (err < 1.0 && m.a > best.a) {
                best = m;
                bestUv = uv;
            }
            if (m.a > 1.0e-7 && err < closestErr) {
                closestErr = err;
                closest = uv;
            }
            if (err < 0.05) break;
            uv += uvDst - landed;
        }
    }
    // A wall right beside the camera grows so much from one frame to the next that those steps did not get there in time, and it was
    // forgotten. So by how it really moves around there (as in memoryAt() in reproject.fsh).
    if (best.a < 0.0 && closestErr < 400.0) {
        vec2 uv = closest;
        for (int i = 0; i < 5; i++) {
            float near, now, beside, other;
            uv = (floor(uv * Params.zw) + 0.5) / Params.zw; // (the depth there is that of the pixel's middle)
            vec3 spot = lands(uv, near, now);
            if (spot.z < 0.5) break;
            vec2 off = uvDst - spot.xy, across[2];
            bool flatThere = true;
            for (int k = 0; k < 2 && flatThere; k++) {
                float by = 4.0 / (k == 0 ? Params.z : Params.w);
                flatThere = false;
                for (int side = 0; side < 2 && !flatThere; side++) {
                    if (side == 1) by = -by;
                    vec3 there = lands(uv + (k == 0 ? vec2(by, 0.0) : vec2(0.0, by)), beside, other);
                    flatThere = there.z > 0.5 && abs(beside - near) <= 0.1 * near;
                    across[k] = (there.xy - spot.xy) / by;
                }
            }
            if (!flatThere) break;
            float det = across[0].x * across[1].y - across[1].x * across[0].y;
            if (abs(det) < 0.02) break;
            vec2 go = vec2(across[1].y * off.x - across[1].x * off.y, across[0].x * off.y - across[0].y * off.x) / det;
            if (max(abs(go.x * Params.z), abs(go.y * Params.w)) < 1.0) {
                vec2 to = uv + go;
                if (all(greaterThanEqual(to, vec2(0.0))) && all(lessThanEqual(to, vec2(1.0)))) {
                    best = vec4(0.0, 0.0, 0.0, now);
                    bestUv = to;
                }
                break;
            }
            uv += go;
        }
    }
    if (best.a >= 0.0) best.rgb = moveDarkening(sharpPrev(bestUv, Params.zw), bestUv, uvDst);
    return best;
}

void main() {
    vec2 uv = texCoord;
    vec4 m = textureLod(Mask, uv, 0.0);
    float d = depthAt(Depth, uv);
    bool entity = Params2.y > 0.5 && abs(depthAt(Terrain, uv) - d) > 1.0e-7;
#ifdef PICTURE
    d = depthAt(Surface, uv);
#endif
    if (!entity && max(max(m.r, m.g), max(m.b, m.a)) <= 0.5) {
        fragColor = vec4(textureLod(World, uv, 0.0).rgb, max(Params.x > 0.5 ? d : 1.0 - d, 0.0));
    } else {
        fragColor = Params2.x > 0.5 ? remembered(uv) : vec4(0.0, 0.0, 0.0, -1.0);
#ifdef LIGHT
        if (fragColor.a > 1.0e-7) {
            vec3 change = textureLod(Light, uv, 0.0).rgb;
            float much = max(abs(change.r), max(abs(change.g), abs(change.b)));
            fragColor.rgb = min(fragColor.rgb * exp(change * smoothstep(0.03, 0.1, much)), max(vec3(1.0), fragColor.rgb));
        }
#endif
    }
    // A broken colour (some packs write them to float images) would spread from frame to frame in here.
    if (any(isnan(fragColor)) || any(isinf(fragColor))) fragColor = vec4(0.0, 0.0, 0.0, -1.0);
}
