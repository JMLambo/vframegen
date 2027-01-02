#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, mark the pixels of the held item so the reprojection pass
// reads one texel instead of re-testing depth around every pixel it looks at.
// r: held item from vanilla's separate hand depth buffer.
// g: held item by near depth, grown by 3 px (TAA blends the item's colour into its surroundings);
//    also the player's own body (First-person Model), which moves with the camera like the item.
//    A quarter: r is within 2 px (reproject.fsh sceneColor only looks for it there).
// With a shader pack (OwnExtra.y > 0) also:
// b: within the pack's reach of the held item. Blur and chromatic aberration smear the item's colour that
//    far into the world next to it, so a pixel there must not be moved elsewhere in a generated frame. (0.52, not 1:
//    guidim.fsh adds its own on top.)
// r: 0.3: see-through parts of the item that left no depth, and the pack's reach around them (Glow).
// a: the held item itself: what a generated frame keeps still (b keeps the rest clean, so
//    it need not freeze the 3 px of g). Without a shader pack, a = g.

#include <vframegen:depth.glsl>

uniform sampler2D Depth;
uniform sampler2D HandDepth;
uniform sampler2D Terrain;    // depth before entities were drawn
uniform sampler2D FullDepth;  // depth of the whole world, right before the held item
#ifndef TILES
uniform sampler2D World;      // the picture with the held item
uniform sampler2D NoHand;     // ...and right before it (without a shader pack)
#endif
#ifndef TILES
uniform sampler2D Tiles; // where the held item or the own body is near at all (this shader with TILES, run first)
#endif

layout(std140) uniform MaskParams {
    vec4 Flags;   // x: hand buffer valid, y: near-depth lock, z: its depth threshold, w: own-body lock
    vec4 Params2; // x: reversed Z, y: Aetherium held item (see nearAt), z: 1/width, w: 1/height
    mat4 InvViewProj; // NDC -> position relative to the camera
    vec4 OwnLo;   // own body box min (w: depth range zero-to-one)
    vec4 OwnHi;   // max (w: water surface height around the body)
    vec4 OwnTag;  // third person: screen rectangle of the name tag (xMin, yMin, xMax, yMax), empty if zw <= xy
    vec4 OwnExtra; // x: how far bodyBehind shrinks the box on each side (x, z), y: shader pack reach (pixels, 0: off),
                   // z: size of a tile (pixels, 0: no tiles), w: how many quads there are in Glow
    vec4 GlowBox;  // all of those (xMin, yMin, xMax, yMax)
    vec4 Glow[32]; // see-through parts of the held item, such as a torch's flame: two corners each, four to a quad (0 to 1)
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

bool isSky(float d) {
    return Params2.x > 0.5 ? d <= 1.0e-7 : d >= 1.0 - 1.0e-7;
}

bool nearDepth(float d) {
    // Aetherium keeps the world's depth under the held item and squeezes the item's own into
    // 0.4375..0.5625, where the world only gets within about 10 cm of the camera.
    if (Params2.y > 0.5) return d > 0.4374 && d < 0.5626;
    return Params2.x > 0.5 ? d > Flags.z : d < Flags.z;
}

bool nearAt(vec2 uv) {
    return nearDepth(Params2.y > 0.5 ? depthAt(HandDepth, uv) : depthAt(Depth, uv));
}

// Whether the view ray, carried on past pos, meets the body itself (a narrower box than OwnLo/Hi,
// which leaves room for arms and for the body being moved back).
bool bodyBehind(vec3 pos) {
    vec3 shrink = vec3(OwnExtra.x, 0.0, OwnExtra.x);
    vec3 dir = mix(pos, vec3(1.0e-5), lessThan(abs(pos), vec3(1.0e-5)));
    vec3 a = (OwnLo.xyz + shrink) / dir, b = (OwnHi.xyz - shrink) / dir;
    vec3 near = min(a, b), far = max(a, b);
    return max(max(near.x, near.y), max(near.z, 1.0)) <= min(min(far.x, far.y), far.z);
}

// Whether the held item is within r pixels: 16 directions out at r, 8 at half of it. The item is much
// larger than the gaps between the samples.
bool itemWithin(vec2 uv, float r) {
    for (int i = 0; i < 24; i++) {
        float angle = float(i < 16 ? i : (i - 16) * 2) * 0.39269908;
        float d = i < 16 ? r : r * 0.5;
        if (nearAt(uv + vec2(cos(angle), sin(angle)) * d * Params2.zw)) return true;
    }
    return false;
}

// The player's own body: drawn after the terrain (depth changed since), inside its box. From the
// depth taken just before the held item: First-person Model draws the body after the depth that
// Depth holds (from before translucents).
bool ownAt(vec2 uv) {
    float d = depthAt(FullDepth, uv);
    if (isSky(d) || abs(depthAt(Terrain, uv) - d) <= 1.0e-7) return false;
    float ndcZ = OwnLo.w > 0.5 ? d : d * 2.0 - 1.0;
    vec4 p = InvViewProj * vec4(uv * 2.0 - 1.0, ndcZ, 1.0);
    if (abs(p.w) < 1.0e-12) return false;
    vec3 pos = p.xyz / p.w;
    // The water it stands in was drawn after the terrain too. It stays warped, except where the
    // body shows through it: there this depth is the water's, so test what lies behind it.
    if (abs(pos.y - OwnHi.w) < 0.03) return bodyBehind(pos);
    return all(greaterThanEqual(pos, OwnLo.xyz)) && all(lessThanEqual(pos, OwnHi.xyz));
}

// Whether one of the see-through parts of the item is within r pixels.
bool glowWithin(vec2 uv, float r) {
    vec2 around = r * Params2.zw;
    if (OwnExtra.w < 0.5 || any(lessThan(uv, GlowBox.xy - around)) || any(greaterThan(uv, GlowBox.zw + around))) return false;
    for (int q = 0; q < int(OwnExtra.w); q++) {
        vec4 ab = Glow[2 * q], cd = Glow[2 * q + 1];
        vec2 p[4] = vec2[4](ab.xy, ab.zw, cd.xy, cd.zw);
        vec2 x = (p[2] - p[0]) / Params2.zw, y = (p[3] - p[1]) / Params2.zw;
        float side = x.x * y.y - x.y * y.x < 0.0 ? -1.0 : 1.0;
        bool inside = true;
        for (int k = 0; k < 4 && inside; k++) {
            vec2 along = (p[(k + 1) & 3] - p[k]) / Params2.zw, to = (uv - p[k]) / Params2.zw;
            float len = length(along);
            if (len > 1.0e-3 && (along.x * to.y - along.y * to.x) * side < -r * len) inside = false;
        }
        if (inside) return true;
    }
    return false;
}

#ifdef TILES
// Whether ownAt could be true anywhere in this texel (never false where it is: a little room for where in it).
bool maybeOwn(ivec2 at, vec2 size) {
    float d = texelFetch(FullDepth, at, 0).r;
    if (isSky(d) || abs(texelFetch(Terrain, at, 0).r - d) <= 1.0e-7) return false;
    vec4 p = InvViewProj * vec4((vec2(at) + 0.5) / size * 2.0 - 1.0, OwnLo.w > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (abs(p.w) < 1.0e-12) return false;
    vec3 pos = p.xyz / p.w;
    if (abs(pos.y - OwnHi.w) < 0.3) return true;
    return all(greaterThanEqual(pos, OwnLo.xyz - 0.25)) && all(lessThanEqual(pos, OwnHi.xyz + 0.25));
}

// One pixel per tile of the screen, whether any of these is in it or within reach of it: r: the held item, g: the
// player's own body, b: the hand depth buffer has something. The mask's own searches (up to 100 reads a pixel) are only needed there, a small part of
// the screen.
void main() {
    vec2 tile = floor(gl_FragCoord.xy) * OwnExtra.z;
    float around = max(OwnExtra.y, 3.0) + 1.0;
    ivec2 size = Params2.y > 0.5 ? textureSize(HandDepth, 0) : textureSize(Depth, 0);
    vec2 lo = clamp((tile - around) * Params2.zw, 0.0, 1.0), hi = clamp((tile + OwnExtra.z + around) * Params2.zw, 0.0, 1.0);
    bool item = OwnExtra.w > 0.5 && all(lessThan(lo, GlowBox.zw)) && all(greaterThan(hi, GlowBox.xy)), own = false;
    if (Flags.y > 0.5) {
        ivec2 from = ivec2(floor(lo * vec2(size))), to = min(ivec2(floor(hi * vec2(size))), size - 1);
        for (int y = from.y; y <= to.y && !item; y++) {
            for (int x = from.x; x <= to.x; x++) {
                if (nearDepth(Params2.y > 0.5 ? texelFetch(HandDepth, ivec2(x, y), 0).r : texelFetch(Depth, ivec2(x, y), 0).r)) {
                    item = true;
                    break;
                }
            }
        }
    }
    if (Flags.w > 0.5) {
        size = textureSize(FullDepth, 0);
        own = size != textureSize(Terrain, 0);
        lo = clamp((tile - 4.0) * Params2.zw, 0.0, 1.0);
        hi = clamp((tile + OwnExtra.z + 4.0) * Params2.zw, 0.0, 1.0);
        ivec2 from = ivec2(floor(lo * vec2(size))), to = min(ivec2(floor(hi * vec2(size))), size - 1);
        for (int y = from.y; y <= to.y && !own; y++) {
            for (int x = from.x; x <= to.x; x++) {
                if (maybeOwn(ivec2(x, y), vec2(size))) {
                    own = true;
                    break;
                }
            }
        }
    }
    bool hand = false;
    if (Flags.x > 0.5) {
        size = textureSize(HandDepth, 0);
        lo = clamp((tile - 3.0) * Params2.zw, 0.0, 1.0);
        hi = clamp((tile + OwnExtra.z + 3.0) * Params2.zw, 0.0, 1.0);
        ivec2 from = ivec2(floor(lo * vec2(size))), to = min(ivec2(floor(hi * vec2(size))), size - 1);
        for (int y = from.y; y <= to.y && !hand; y++) {
            for (int x = from.x; x <= to.x; x++) {
                if (!isSky(texelFetch(HandDepth, ivec2(x, y), 0).r)) {
                    hand = true;
                    break;
                }
            }
        }
    }
    fragColor = vec4(item ? 1.0 : 0.0, own ? 1.0 : 0.0, hand ? 1.0 : 0.0, 1.0);
}
#else
void main() {
    vec2 uv = texCoord;
    vec4 near = OwnExtra.z > 0.0 ? texelFetch(Tiles, ivec2(gl_FragCoord.xy / OwnExtra.z), 0) : vec4(1.0);
    bool itemNear = Flags.y > 0.5 && near.r > 0.5, ownNear = Flags.w > 0.5 && near.g > 0.5;
    float hand = 0.0, beside = 0.0;
    if (Flags.x > 0.5 && near.b > 0.5) {
        if (!isSky(depthAt(HandDepth, uv))) hand = 1.0;
        beside = hand * 0.25;
        for (int y = -2; y <= 2 && beside == 0.0; y++) {
            for (int x = -2; x <= 2; x++) {
                if (!isSky(depthAt(HandDepth, uv + vec2(x, y) * Params2.zw))) {
                    beside = 0.25;
                    break;
                }
            }
        }
    }
    float locked = 0.0;
    if (itemNear || ownNear) {
        // Every texel within 3 px (a disc), so a thin item edge leaves no gaps.
        for (int y = -3; y <= 3 && locked < 0.5; y++) {
            for (int x = -3; x <= 3; x++) {
                if (x * x + y * y > 10) continue;
                vec2 at = uv + vec2(x, y) * Params2.zw;
                if ((itemNear && nearAt(at)) || (ownNear && ownAt(at))) {
                    locked = 1.0;
                    break;
                }
            }
        }
    }
    // The name tag is also drawn see-through, with no depth: pin its rectangle as it is.
    if (Flags.w > 0.5 && OwnTag.z > OwnTag.x && OwnTag.w > OwnTag.y
            && uv.x >= OwnTag.x && uv.x <= OwnTag.z && uv.y >= OwnTag.y && uv.y <= OwnTag.w) locked = 1.0;
    float reach = 0.0;
    float tight = locked;
    if (OwnExtra.y > 0.0) {
        reach = locked > 0.5 || (itemNear && itemWithin(uv, OwnExtra.y)) ? 0.52 : 0.0;
        // Only the item's own pixels stay still: a pixel beside it, copied unmoved, shows that frame's
        // background there, a dark or light outline around the item when the scenery changes.
        if (Flags.w <= 0.5 && locked > 0.5) tight = nearAt(uv) ? 1.0 : 0.0;
    }
    // See-through parts of it, without any depth.
    if (tight < 0.5 && hand < 0.5 && OwnExtra.w > 0.5) {
        if (OwnExtra.y > 0.0) {
            if (glowWithin(uv, OwnExtra.y)) {
                hand = 0.3;
                reach = 0.52;
            }
        } else if (glowWithin(uv, 1.0)) {
            // (Only what can be seen of it: the rest of the quad is nothing but the world.)
            vec3 more = abs(textureLod(World, uv, 0.0).rgb - textureLod(NoHand, uv, 0.0).rgb);
            if (max(more.r, max(more.g, more.b)) > 0.04) hand = locked = tight = 1.0;
        }
    }
    fragColor = vec4(hand, max(locked, beside), reach, tight);
}
#endif
