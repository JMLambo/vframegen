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
#ifndef LIGHT
uniform sampler2D Light;   // how the light on it has changed (the LIGHT pass)
#endif
#ifdef PICTURE
// The finished picture instead, translucent blocks in it: remembered by their depth.
uniform sampler2D Surface; // depth with translucent blocks
#endif

layout(std140) uniform SceneMemory {
    mat4 PrevInvViewProj; // previous NDC -> position relative to the previous camera
    mat4 PrevToCur;       // position relative to the previous camera -> this frame's clip space
    mat4 CurInvRot;       // this frame's NDC -> direction
    mat4 PrevRot;         // direction -> previous clip space
    vec4 Params;          // x: reversed Z, y: depth range zero-to-one, zw: size of Prev in pixels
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

// How many pixels the line of sight goes at first, from the sky in, by what is added to 1 / distance.
float moves(vec4 c0, vec4 c1, vec2 size) {
    vec4 c = c1 + c0 * 0.01;
    return c.w > 1.0e-4 && c1.w > 1.0e-4 ? clamp(length((c.xy / c.w - c1.xy / c1.w) * 0.5 * size) * 100.0, 1.0, 1.0e5) : 400.0;
}

vec4 landed(vec2 uv, vec2 uvDst, float near) {
    if (near > 1.0e-7) {
        float d = Params.x > 0.5 ? near : 1.0 - near;
        vec4 p = PrevInvViewProj * vec4(uv * 2.0 - 1.0, Params.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        vec4 clip = PrevToCur * vec4(p.xyz / p.w, 1.0);
        // Its depth as this camera sees it.
        float z = clip.z / clip.w;
        if (Params.y < 0.5) z = z * 0.5 + 0.5;
        near = max(Params.x > 0.5 ? z : 1.0 - z, 0.0);
    }
    return vec4(moveDarkening(sharpPrev(uv, Params.zw), uv, uvDst), near);
}

// What was remembered at this spot, moved to this frame's camera.
vec4 remembered(vec2 uvDst) {
    vec2 ndc = uvDst * 2.0 - 1.0;
    vec4 a = CurInvRot * vec4(ndc, 1.0, 1.0), b = CurInvRot * vec4(ndc, 0.5, 1.0);
    // (From a point on the line of sight, not from the camera's own spot: view bobbing moves it a little besides that. Walking,
    // everything remembered was a few pixels further off with every real frame.)
    vec3 near = Params.x > 0.5 ? a.xyz / a.w : b.xyz / b.w, dir = Params.x > 0.5 ? b.xyz / b.w - near : a.xyz / a.w - near;
    vec4 eye = CurInvRot * PrevToCur[3];
    // At distance 1 / q the line of sight is at c1 + c0 * q (the previous frame's clip space).
    vec4 c0 = PrevRot * vec4(near - eye.xyz / eye.w, 1.0), c1 = PrevRot * vec4(normalize(dir), 0.0);
    vec4 none = vec4(0.0, 0.0, 0.0, -1.0);
    // From the camera out to where the line of sight first goes behind something that was there. (Two searches from this very spot and from
    // the sky's came first: behind the item they started at a spot with nothing remembered, so walking along a wall it
    // was never found, and what had been far behind it before showed through.)
    float perQ = moves(c0, c1, Params.zw), q = 6.0, low = 0.5 / perQ, shrink = pow(low / q, 1.0 / 19.0), lo = 0.0, hi = 0.0, offLo = 0.0, offHi = 0.0, off = 0.0;
    int halving = 0;
    bool before = true, edge = false, enter = false; // (known, one step nearer; halving towards the border of what is known, or from it)
    float last = 0.0; // the step before
    for (int i = 0; i < 20 + 3 * 10; i++) {
        float now = q;
        if (halving > 0) {
            // (By the line between the two, and every third time the middle: an edge in there is no line.)
            float part = clamp(offHi / max(offHi - offLo, 1.0e-9), 0.02, 0.98);
            now = halving % 3 == 0 ? 0.5 * (lo + hi) : mix(hi, lo, part);
        }
        vec4 c = c1 + c0 * now, m = vec4(0.0, 0.0, 0.0, -1.0);
        vec2 uv = c.w > 1.0e-4 ? c.xy / c.w * 0.5 + 0.5 : vec2(-1.0);
        bool inside = all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0)));
        if (inside) m = halving > 0 ? prevAt(uv) : texelFetch(Prev, clamp(ivec2(uv * Params.zw), ivec2(0), ivec2(Params.zw) - 1), 0);
        bool known = m.a >= 0.0;
        off = now;
        if (known && m.a > 1.0e-7) {
            float d = Params.x > 0.5 ? m.a : 1.0 - m.a;
            off = now - c.w * (PrevInvViewProj * vec4(uv * 2.0 - 1.0, Params.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w;
        }
        if (halving > 0) {
            bool close = known && abs(off) * perQ < (halving < 9 ? 0.1 : 0.7);
            if (close) {
                return landed(uv, uvDst, m.a);
            }
            if (!known && enter && halving <= 9) {
                hi = now;
                offHi = -offLo;
                halving++;
                continue;
            }
            if (!known && edge && halving <= 9) {
                // (Past the border of what is remembered: nearer to the known side.)
                lo = now;
                offLo = -offHi;
                halving++;
                continue;
            }
            if (!known || halving > 9) {
                // (Behind the edge of something: what is there was not seen from there. Maybe further out.)
                halving = 0;
                q = lo * shrink;
                before = !edge;
                if (enter || (edge ? q < low : !known || q < low)) break;
                edge = false;
                continue;
            }
            if (off < 0.0) {
                lo = now;
                offLo = off;
                edge = false;
            } else {
                hi = now;
                offHi = off;
            }
            halving++;
            continue;
        }
        if (known && off < 0.0) {
            // (Out of a part that nothing is known of, and already behind something: that is where it went.)
            if (!before) {
                if (last <= 0.0) break;
                // (Or in between: something right inside the side of the picture, when the camera goes up a step.)
                lo = now;
                offLo = off;
                hi = last;
                offHi = -off;
                halving = 1;
                edge = false;
                enter = true;
                continue;
            }
            if (hi > 0.0) {
                lo = now;
                offLo = off;
                halving = 1;
                edge = false;
                continue;
            }
        } else if (known) {
            hi = now;
            offHi = off;
            // The sky, or too far off to have moved.
            if (q <= low * 1.001) {
                return landed(uv, uvDst, m.a);
            }
        }
        if (!known && inside && before && hi > 0.0) {
            // (From in front of something into a part that nothing is known of. It can have gone behind it right before that: along a
            // wall beside the camera one step is wider than what came into view since.)
            lo = now;
            offLo = -offHi;
            halving = 1;
            edge = true;
            continue;
        }
        before = known;
        last = q;
        q = max(q * shrink, low);
        if (i >= 20 && halving == 0 && q <= low) break;
    }
    return none;
}

// Whether this frame shows the scenery there.
bool shows(vec2 uv) {
    vec4 m = textureLod(Mask, uv, 0.0);
    if (max(max(m.r, m.g), max(m.b, m.a)) > 0.5) return false;
    return Params2.y < 0.5 || abs(depthAt(Terrain, uv) - depthAt(Depth, uv)) <= 1.0e-7;
}

#ifdef LIGHT
// A small picture: how much brighter the scenery is now than in the memory so far (logarithm, each colour). The light on it changes while it
// is hidden: the player's own shadow goes along with the camera, so what was remembered beside a wall came back too bright or too
// dark, in the shape of the held item. What can be seen around the item tells by how much, the nearest most. (Small, so that it is smooth: worked
// out for every pixel, it took on the scenery's own details, and that grew with every real frame.)
void main() {
    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
    if (Params2.x < 0.5) return;
    vec4 eye = CurInvRot * PrevToCur[3];
    eye.xyz /= eye.w;
    vec2 unit = max(Params.w / 1080.0, 0.5) / Params.zw;
    vec3 sum = vec3(0.0);
    float total = 0.0;
    for (int k = 0; k < 24; k++) {
        float turn = 0.2618 * float(k), far = 4.0;
        vec2 way = vec2(cos(turn), sin(turn)) * unit;
        int seen = 0;
        for (int i = 0; i < 26 && seen < 6; i++) {
            vec2 at = texCoord + way * far;
            float much = 1.0 / (far * far + 400.0);
            far += max(8.0, far * 0.12);
            if (any(lessThan(at, vec2(0.0))) || any(greaterThan(at, vec2(1.0)))) break;
            if (!shows(at)) continue;
            float d = depthAt(Depth, at);
            if ((Params.x > 0.5 ? d : 1.0 - d) < 1.0e-6) continue; // (the sky)
            vec4 p = CurInvRot * vec4(at * 2.0 - 1.0, Params.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
            vec4 c = PrevRot * vec4(p.xyz / p.w - eye.xyz, 1.0);
            if (c.w < 1.0e-4) continue;
            vec2 old = c.xy / c.w * 0.5 + 0.5;
            if (any(lessThan(old, vec2(0.0))) || any(greaterThan(old, vec2(1.0)))) continue;
            vec4 m = prevAt(old);
            float z = c.z / c.w;
            if (Params.y < 0.5) z = z * 0.5 + 0.5;
            z = Params.x > 0.5 ? z : 1.0 - z;
            if (m.a < 0.0 || abs(m.a - z) > 0.03 * z) continue; // (something else was there)
            sum += clamp(log((moveDarkening(textureLod(World, at, 0.0).rgb, at, texCoord) + 0.01) / (moveDarkening(m.rgb, old, texCoord) + 0.01)), -1.0, 1.0) * much;
            total += much;
            seen++;
        }
    }
    if (total > 0.0) fragColor.rgb = sum / total;
}
#else
void main() {
    vec2 uv = texCoord;
    vec4 m = textureLod(Mask, uv, 0.0);
    float d = depthAt(Depth, uv);
    bool entity = Params2.y > 0.5 && abs(depthAt(Terrain, uv) - d) > 1.0e-7;
#ifdef PICTURE
    d = depthAt(Surface, uv);
#endif
    bool shown = !entity && max(max(m.r, m.g), max(m.b, m.a)) <= 0.5, beside = false;
    // (The last of the item's colour goes on a little past the pack's reach. Remembered, it stayed there as a thin line.)
    if (shown) {
        vec2 by = max(Params.w / 190.0, 1.5) / Params.zw;
        for (int k = 0; k < 4; k++) {
            if (textureLod(Mask, uv + by * vec2((k & 1) == 0 ? -0.7 : 0.7, k < 2 ? -0.7 : 0.7), 0.0).b > 0.5) beside = true;
        }
    }
    fragColor = vec4(0.0, 0.0, 0.0, -1.0);
    if (Params2.x > 0.5 && (!shown || beside)) {
        fragColor = remembered(uv);
        if (fragColor.a > 1.0e-7) fragColor.rgb *= exp(textureLod(Light, uv, 0.0).rgb);
    }
    if (shown && (!beside || fragColor.a <= 1.0e-7)) {
        fragColor = vec4(textureLod(World, uv, 0.0).rgb, max(Params.x > 0.5 ? d : 1.0 - d, 0.0));
    }
    // A broken colour (some packs write them to float images) would spread from frame to frame in here.
    if (any(isnan(fragColor)) || any(isinf(fragColor))) fragColor = vec4(0.0, 0.0, 0.0, -1.0);
}
#endif
