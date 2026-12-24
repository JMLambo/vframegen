#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: splitlayers.fsh for a shader pack. The pack blends translucent blocks into its own scene picture and then
// changes that a lot (reflections, fog, exposure, tone mapping, temporal anti-aliasing), so what is behind a pane is
// not in the finished picture. It is worked out from the pack's scene before and after the blocks were drawn:
//
//  - how the pack turns scene colour into the finished picture around here (an exposure per colour channel), from the
//    scene with the blocks and the finished picture; with it, the scene without them gives the world behind;
//  - how much of that still shows through the block: how closely the scene with the blocks follows the one without.
//
// The layer is what is left: Picture = behind * (1 - a) + layer holds whatever the estimates are, so a generated frame
// at the real frame's own camera is that frame. An estimate that is off only moves a little with the wrong surface.
//
// SURFACE (first): the depth that moves the layer. CURVE (one pixel): the power the pack's scene is stored with.
// Neither: the world behind, and in alpha how much of it shows through. LAYER (last): the layer (premultiplied).

#ifdef LAYER
uniform sampler2D Picture;
uniform sampler2D Behind;      // the world behind, as written before
#else
#ifndef CURVE
uniform sampler2D OpaqueDepth; // the world before translucent blocks
uniform sampler2D Surface;     // SURFACE: the depth with them in it; after that: what SURFACE wrote
#endif
uniform sampler2D Mask;        // g, a: held item, own body (lockmask.fsh)
#ifndef SURFACE
uniform sampler2D After;       // the pack's scene with them and without them (any range, linear or not: see CURVE)
uniform sampler2D Picture;     // the finished picture
#ifndef CURVE
uniform sampler2D Before;
uniform sampler2D Curve;       // what CURVE wrote
#endif
#endif
#endif

layout(location = 0) in vec2 texCoord;
#ifndef SURFACE
layout(location = 0) out vec4 fragColor;
#endif

#ifdef LAYER
void main() {
    ivec2 at = ivec2(texCoord * vec2(textureSize(Picture, 0)));
    vec4 behind = texelFetch(Behind, at, 0);
    fragColor = vec4(max(texelFetch(Picture, at, 0).rgb - behind.rgb * behind.a, vec3(0.0)), 1.0 - behind.a);
}
#else
ivec2 last;

ivec2 inside(ivec2 at) {
    return clamp(at, ivec2(0), last);
}

bool nearer(float a, float b) {
#ifdef REVERSED
    return a > b;
#else
    return a < b;
#endif
}

#ifdef SURFACE
void main() {
    last = textureSize(OpaqueDepth, 0) - 1;
    ivec2 at = inside(ivec2(texCoord * vec2(last + 1)));
    float opaque = texelFetch(OpaqueDepth, at, 0).r;
    float best = opaque;
    if (texelFetch(Mask, at, 0).a < 0.5) {
        best = texelFetch(Surface, at, 0).r;
        if (!nearer(best, opaque)) {
            // Anti-aliasing carries a block's colour into the pixels around it: they move with the block too.
            best = opaque;
            for (int y = -1; y <= 1; y++) {
                for (int x = -1; x <= 1; x++) {
                    ivec2 p = inside(at + ivec2(x, y));
                    float d = texelFetch(Surface, p, 0).r;
                    if (nearer(d, texelFetch(OpaqueDepth, p, 0).r) && nearer(d, best) && texelFetch(Mask, p, 0).a < 0.5) best = d;
                }
            }
        }
    }
    gl_FragDepth = best;
}
#else
const vec3 luma = vec3(0.299, 0.587, 0.114);

// The finished picture's brightness as scene light, for some exposure: x / (1 + x), as most tone mapping is about.
vec3 untone(vec3 c) {
    vec3 l = pow(clamp(c, 0.0, 0.99), vec3(2.2));
    return l / (1.0 - l);
}

#ifdef CURVE
void main() {
    // Some packs keep their scene linear, others as pow(light, 1 / 2.2) or their own. The slope between the
    // logarithms of the scene and of the light in the finished picture, all over the screen, is that power.
    ivec2 size = textureSize(Picture, 0);
    float n = 0.0, sx = 0.0, sy = 0.0, xx = 0.0, xy = 0.0;
    for (int j = 0; j < 27; j++) {
        for (int i = 0; i < 48; i++) {
            ivec2 p = ivec2((vec2(i, j) + 0.5) / vec2(48.0, 27.0) * vec2(size));
            vec3 shown = texelFetch(Picture, p, 0).rgb;
            float s = dot(shown, luma), a = dot(texelFetch(After, p, 0).rgb, luma);
            // (Too dark or too bright says nothing; the comparisons are also false for NaN.)
            if (!(s > 0.03 && s < 0.95 && a > 1.0e-4 && a < 1.0e4) || texelFetch(Mask, p, 0).a > 0.5) continue;
            float x = log(a), y = log(dot(untone(shown), luma));
            n += 1.0; sx += x; sy += y; xx += x * x; xy += x * y;
        }
    }
    // Few pixels, or all about as bright: held to linear.
    const float few = 8.0;
    float var = xx - sx * sx / max(n, 1.0), cov = xy - sx * sy / max(n, 1.0);
    fragColor = vec4(clamp((cov + few) / (var + few), 0.5, 4.0), 0.0, 0.0, 1.0);
}
#else
bool layerAt(ivec2 p) {
    return nearer(texelFetch(Surface, p, 0).r, texelFetch(OpaqueDepth, p, 0).r);
}

vec3 scene(sampler2D tex, ivec2 p) {
    vec3 c = texelFetch(tex, p, 0).rgb;
    // (A pack can leave infinities or NaN in its scene.)
    return mix(vec3(0.0), min(c, vec3(1.0e4)), greaterThan(c, vec3(0.0)));
}

vec3 tone(vec3 x) {
    return pow(x / (1.0 + x), vec3(1.0 / 2.2));
}

void main() {
    last = textureSize(Picture, 0) - 1;
    ivec2 at = inside(ivec2(texCoord * vec2(last + 1)));
    vec3 shown = texelFetch(Picture, at, 0).rgb;
    vec3 behind = shown;
    float through = 1.0;
    if (layerAt(at)) {
        vec3 power = vec3(texelFetch(Curve, ivec2(0), 0).r);
        // The exposure over a few pixels: one pixel's would carry the block's own edges into the world behind.
        vec3 light = vec3(0.0), from = vec3(0.0);
        for (int y = -2; y <= 2; y += 2) {
            for (int x = -2; x <= 2; x += 2) {
                ivec2 p = inside(at + ivec2(x, y));
                if (!layerAt(p)) continue;
                light += untone(texelFetch(Picture, p, 0).rgb);
                from += pow(scene(After, p), power);
            }
        }
        vec3 exposure = light / max(from, vec3(1.0e-5));
        behind = tone(pow(scene(Before, at), power) * exposure);
        // How much of the world behind shows through: its detail with the blocks in front against its own. (Not from the
        // finished picture: the pack's anti-aliasing has moved and softened that detail.)
        float n = 0.0, sb = 0.0, sa = 0.0, bb = 0.0, aa = 0.0, ab = 0.0, bright = dot(exposure, luma);
        for (int y = -2; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) {
                ivec2 p = inside(at + ivec2(x, y));
                if (!layerAt(p)) continue;
                // x: before, y: after. (tone(), of the brightness only: this runs 25 times a pixel.)
                vec2 v = pow(vec2(dot(scene(Before, p), luma), dot(scene(After, p), luma)), power.xy) * bright;
                v = pow(v / (1.0 + v), vec2(1.0 / 2.2));
                n += 1.0; sb += v.x; sa += v.y; bb += v.x * v.x; aa += v.y * v.y; ab += v.x * v.y;
            }
        }
        float varB = max(bb / n - sb * sb / (n * n), 0.0), varA = max(aa / n - sa * sa / (n * n), 0.0);
        float cov = ab / n - sa * sb / (n * n);
        // The part of the detail that is the world behind's; the rest is the block's own (a frame, a wave).
        float known = clamp(cov * cov / max(varA * varB, 1.0e-10), 0.0, 1.0);
        // Little to tell it by (a plain wall behind, a busy block): towards halfway.
        float unsure = 1.0e-4 + varA * (1.0 - known);
        through = clamp((cov + 0.5 * unsure) / (varB + unsure), 0.0, 1.0);
        // The scene is raw: grainy shadows, unsmoothed edges. What the pack did about that is in the finished picture,
        // and belongs to the world behind as far as that is what is seen here.
        vec3 smoothed = shown - tone(pow(scene(After, at), power) * exposure);
        behind = clamp(behind + smoothed * known * through / (through * through + (1.0 - through) * (1.0 - through)), 0.0, 1.0);
        // Never more than the picture has: the layer can only add light.
        vec3 most = shown / max(behind, vec3(1.0e-4));
        through = min(through, min(most.r, min(most.g, most.b)));
    }
    fragColor = vec4(behind, through);
}
#endif
#endif
#endif
