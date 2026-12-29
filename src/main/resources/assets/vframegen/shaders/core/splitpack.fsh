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
// In this order. SURFACE: the depth that moves the layer. SAMPLES (16 x 9) and CURVE (one pixel): the power the pack's
// scene is stored with. STATS (half the size): the exposure, and how much shows through. BEHIND: the world behind, and
// in alpha how much of it shows through. LAYER: the layer (premultiplied).

// (Only what a step uses: the game refuses a shader with a texture its pipeline does not have.)
#if defined(SURFACE) || defined(STATS) || defined(BEHIND)
uniform sampler2D OpaqueDepth; // the world before translucent blocks
uniform sampler2D Surface;     // SURFACE: the depth with them in it; after that: what SURFACE wrote
#endif
#if defined(SURFACE) || defined(SAMPLES)
uniform sampler2D Mask;        // g, a: held item, own body (lockmask.fsh)
#endif
#if defined(STATS) || defined(BEHIND)
uniform sampler2D Before;      // the pack's scene without them (any range, linear or not: see SAMPLES)
uniform sampler2D Curve;       // what the step of that name wrote
#endif
#if defined(SAMPLES) || defined(STATS) || defined(BEHIND)
uniform sampler2D After;       // the pack's scene with them
#endif
#if defined(SAMPLES) || defined(STATS) || defined(BEHIND) || defined(LAYER)
uniform sampler2D Picture;     // the finished picture
#endif
#ifdef CURVE
uniform sampler2D Samples;
#endif
#ifdef BEHIND
uniform sampler2D Stats;
#endif
#ifdef LAYER
uniform sampler2D Behind;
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
            const ivec2 next[4] = ivec2[4](ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1));
            for (int i = 0; i < 4; i++) {
                ivec2 p = inside(at + next[i]);
                float d = texelFetch(Surface, p, 0).r;
                if (nearer(d, best) && nearer(d, texelFetch(OpaqueDepth, p, 0).r) && texelFetch(Mask, p, 0).a < 0.5) best = d;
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

#ifdef SAMPLES
void main() {
    // Some packs keep their scene linear, others as pow(light, 1 / 2.2) or their own. The slope between the
    // logarithms of the scene and of the light in the finished picture, all over the screen, is that power.
    // Each pixel here: the averages of 3 x 3 spots of its part of the screen (x, y, x * y, x * x), for CURVE to add up.
    ivec2 size = textureSize(Picture, 0);
    vec4 sum = vec4(0.0);
    float n = 0.0;
    for (int j = 0; j < 3; j++) {
        for (int i = 0; i < 3; i++) {
            ivec2 p = ivec2((floor(gl_FragCoord.xy) * 3.0 + vec2(i, j) + 0.5) / vec2(48.0, 27.0) * vec2(size));
            vec3 shown = texelFetch(Picture, p, 0).rgb;
            float s = dot(shown, luma), a = dot(texelFetch(After, p, 0).rgb, luma);
            // (Too dark or too bright says nothing; the comparisons are also false for NaN.)
            if (!(s > 0.03 && s < 0.95 && a > 1.0e-4 && a < 1.0e4) || texelFetch(Mask, p, 0).a > 0.5) continue;
            float x = log(a), y = log(dot(untone(shown), luma));
            n += 1.0;
            sum += vec4(x, y, x * y, x * x);
        }
    }
    // (x * x is never negative: that marks a part with too little to go by.)
    fragColor = n < 5.0 ? vec4(0.0, 0.0, 0.0, -1.0) : sum / n;
}
#elif defined(CURVE)
void main() {
    vec4 sum = vec4(0.0);
    float n = 0.0;
    for (int j = 0; j < 9; j++) {
        for (int i = 0; i < 16; i++) {
            vec4 part = texelFetch(Samples, ivec2(i, j), 0);
            if (part.w < 0.0) continue;
            n += 1.0;
            sum += part;
        }
    }
    // Few parts, or all about as bright: held to linear.
    const float few = 1.0;
    float var = sum.w - sum.x * sum.x / max(n, 1.0), cov = sum.z - sum.x * sum.y / max(n, 1.0);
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

float nearness(float d) {
#ifdef REVERSED
    return d;
#else
    return 1.0 - d;
#endif
}

vec3 tone(vec3 x) {
    return pow(x / (1.0 + x), vec3(1.0 / 2.2));
}

#ifdef STATS
// Half the size: what is worked out here hardly changes from one pixel to the next.
void main() {
    last = textureSize(Picture, 0) - 1;
    ivec2 at = ivec2(gl_FragCoord.xy) * 2;
    fragColor = vec4(0.0);
    if (!layerAt(inside(at)) && !layerAt(inside(at + ivec2(1, 0))) && !layerAt(inside(at + ivec2(0, 1)))
            && !layerAt(inside(at + 1))) return;
    vec3 power = vec3(texelFetch(Curve, ivec2(0), 0).r);
    const int reach[4] = int[4](-2, 0, 1, 3);
    // The exposure over a few pixels: one pixel's would carry the block's own edges into the world behind.
    vec3 light = vec3(0.0), from = vec3(0.0);
    vec2 seen[16];
    int count = 0;
    for (int i = 0; i < 16; i++) {
        ivec2 p = inside(at + ivec2(reach[i & 3], reach[i >> 2]));
        if (!layerAt(p)) continue;
        vec3 after = scene(After, p);
        light += untone(texelFetch(Picture, p, 0).rgb);
        from += pow(after, power);
        seen[count++] = vec2(dot(scene(Before, p), luma), dot(after, luma));
    }
    vec3 exposure = light / max(from, vec3(1.0e-5));
    // How much of the world behind shows through: its detail with the blocks in front against its own. (Not from the
    // finished picture: the pack's anti-aliasing has moved and softened that detail.)
    float n = max(float(count), 1.0), bright = dot(exposure, luma);
    vec2 sum = vec2(0.0), squares = vec2(0.0);
    float both = 0.0;
    for (int i = 0; i < count; i++) {
        // x: before, y: after. (tone(), of the brightness only.)
        vec2 v = pow(seen[i], power.xy) * bright;
        v = pow(v / (1.0 + v), vec2(1.0 / 2.2));
        sum += v;
        squares += v * v;
        both += v.x * v.y;
    }
    vec2 var = max(squares / n - sum * sum / (n * n), vec2(0.0));
    float cov = both / n - sum.x * sum.y / (n * n);
    // The part of the detail that is the world behind's; the rest is the block's own (a frame, a wave).
    float known = clamp(cov * cov / max(var.x * var.y, 1.0e-10), 0.0, 1.0);
    // Little to tell it by (a plain wall behind, a busy block): as in a wider part of the same surface around it, and
    // where that does not tell either, towards halfway. (Always halfway was far off on plain ground below ice, and right
    // where the ground has an edge: that showed as lines in the ice.)
    float unsure = 1.0e-4 + var.y * (1.0 - known), usual = 0.5;
    if (unsure > 0.25 * var.x) {
        vec2 total = sum, square = squares;
        float cross = both, m = float(count);
        float mine = nearness(texelFetch(Surface, inside(at), 0).r);
        for (int i = 0; i < 10; i++) {
            float turn = 2.3999632 * float(i), r = 4.0 + 64.0 * sqrt((float(i) + 0.5) / float(10));
            ivec2 p = inside(at + ivec2(vec2(cos(turn), sin(turn)) * r));
            if (!layerAt(p)) continue;
            float near = nearness(texelFetch(Surface, p, 0).r);
            if (mine > 0.0 && abs(near / mine - 1.0) > 0.3) continue;
            vec2 v = pow(vec2(dot(scene(Before, p), luma), dot(scene(After, p), luma)), power.xy) * bright;
            v = pow(v / (1.0 + v), vec2(1.0 / 2.2));
            total += v;
            square += v * v;
            cross += v.x * v.y;
            m += 1.0;
        }
        m = max(m, 1.0);
        vec2 vary = max(square / m - total * total / (m * m), vec2(0.0));
        float with = cross / m - total.x * total.y / (m * m);
        float told = clamp(with * with / max(vary.x * vary.y, 1.0e-10), 0.0, 1.0);
        float doubt = 1.0e-4 + 1.0 * vary.y * (1.0 - told);
        usual = clamp((with + 0.5 * doubt) / (vary.x + doubt), 0.0, 1.0);
    }
    float through = clamp((cov + usual * unsure) / (var.x + unsure), 0.0, 1.0);
    // Both in one channel: known in 16 steps, and the fraction is through.
    // (Within what a half float can hold.)
    fragColor = vec4(min(exposure, vec3(6.0e4)), floor(known * 15.0 + 0.5) + through * 0.99);
}
#else
void main() {
    last = textureSize(Picture, 0) - 1;
    ivec2 at = inside(ivec2(texCoord * vec2(last + 1)));
    vec3 shown = texelFetch(Picture, at, 0).rgb;
    vec3 behind = shown;
    float through = 1.0;
    if (layerAt(at)) {
        vec3 power = vec3(texelFetch(Curve, ivec2(0), 0).r);
        vec4 stats = texelFetch(Stats, at / 2, 0);
        float known = floor(stats.a) / 15.0;
        through = min(fract(stats.a) / 0.99, 1.0);
        behind = tone(pow(scene(Before, at), power) * stats.rgb);
        // The scene is raw: grainy shadows, unsmoothed edges. What the pack did about that is in the finished picture,
        // and belongs to the world behind as far as that is what is seen here.
        vec3 smoothed = shown - tone(pow(scene(After, at), power) * stats.rgb);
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
#endif
