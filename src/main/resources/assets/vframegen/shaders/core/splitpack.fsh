#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: splitlayers.fsh for a shader pack. The pack blends translucent blocks into its own scene picture and then
// changes that a lot (reflections, fog, exposure, tone mapping, temporal anti-aliasing), so what is behind a pane is
// not in the finished picture. It is worked out from the pack's scene before and after the blocks were drawn:
//
//  - how the pack turns scene colour into the finished picture around here (an exposure per colour channel), from the
//    scene with the blocks and the finished picture, and at each distance (its haze), from where no block is in front;
//    with it, the scene without them gives the world behind;
//  - how much of that still shows through the block: how closely the scene with the blocks follows the one without.
//
// The layer is what is left: Picture = behind * (1 - a) + layer holds whatever the estimates are, so a generated frame
// at the real frame's own camera is that frame. An estimate that is off only moves a little with the wrong surface.
//
// In this order. SURFACE: the depth that moves the layer. SAMPLES and CURVE (both tiny): the power the pack's
// scene is stored with, and its haze by distance. STATS (half the size): the exposure, and how much shows through. BEHIND: the world behind, and
// in alpha how much of it shows through. LAYER: the layer (premultiplied).

#ifdef FIRST // CURVE, with none before it
#define CURVE
#endif

// (Only what a step uses: the game refuses a shader with a texture its pipeline does not have.)
#if defined(SURFACE) || defined(SAMPLES) || defined(STATS) || defined(BEHIND)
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
#ifndef FIRST
uniform sampler2D Last;        // what this step wrote for the real frame before
#endif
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

#if defined(SURFACE) || defined(SAMPLES)
// The mask is as big as the window, the rest as the world is drawn (render scale): read pixel for pixel, it had the item
// somewhere else, and the blocks were left out there in the shape of it.
float itemAt(ivec2 p) {
    vec2 more = vec2(textureSize(Mask, 0)) / vec2(textureSize(OpaqueDepth, 0));
    return texelFetch(Mask, ivec2((vec2(p) + 0.5) * more), 0).a;
}
#endif

#ifdef SURFACE
// Whether something is in front of what is behind it, and does not lie right on it. The outline of the block the player looks
// at does, and moves along with the block: split off as a layer, what is behind it was a guess, and it came out frayed.
bool inFront(float a, float b) {
#ifdef REVERSED
    return a > b * 1.0125;
#else
    return 1.0 - a > (1.0 - b) * 1.0125;
#endif
}

bool blockAt(ivec2 p) {
    return inFront(texelFetch(Surface, p, 0).r, texelFetch(OpaqueDepth, p, 0).r);
}

// The half of that outline that is past the block's edge: a few pixels wide, right beside something solid just as far away.
bool outline(ivec2 at, float d) {
#ifdef INTERPOLATE // (only then it can move with the block's soft rim: rimMoved in reproject.fsh)
    const ivec2 next[4] = ivec2[4](ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1));
    int wide = max(3, (last.y + 360) / 360); // (Lines are wider in a bigger window.)
    for (int i = 0; i < 4; i++) {
        if (blockAt(inside(at - next[i] * (wide + 2)))) continue;
        bool beside = false;
        for (int k = 1; k <= wide && !beside; k++) {
            float solid = texelFetch(OpaqueDepth, inside(at + next[i] * k), 0).r;
            beside = !inFront(d, solid) && !inFront(solid, d);
        }
        if (beside) return true;
    }
#endif
    return false;
}

void main() {
    last = textureSize(OpaqueDepth, 0) - 1;
    ivec2 at = inside(ivec2(texCoord * vec2(last + 1)));
    float opaque = texelFetch(OpaqueDepth, at, 0).r;
    float best = opaque;
    if (itemAt(at) < 0.5) {
        best = texelFetch(Surface, at, 0).r;
        bool block = inFront(best, opaque);
        if (block && outline(at, best)) best = opaque;
        else if (!block) {
            // Anti-aliasing carries a block's colour into the pixels around it: they move with the block too.
            best = opaque;
            const ivec2 next[4] = ivec2[4](ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1));
            for (int i = 0; i < 4; i++) {
                ivec2 p = inside(at + next[i]);
                float d = texelFetch(Surface, p, 0).r;
                if (inFront(d, best) && blockAt(p) && itemAt(p) < 0.5 && !outline(p, d)) best = d;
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

#ifndef CURVE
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

#endif

// The table of the pack's haze by distance (CURVE): a step for each half octave, and the last one for the sky.
const int STEPS = 18;
// SAMPLES below the first 9 rows: spots all over the screen to make it from.
const ivec2 SPOTS = ivec2(36, 20);

#ifndef CURVE
float hazeStep(float near) {
    if (near <= 0.0) return float(STEPS - 1);
    return clamp(-2.0 * log2(max(near, 1.0e-9)) - 9.0, 0.0, float(STEPS - 2));
}
#endif

#ifdef SAMPLES
void main() {
    ivec2 texel = ivec2(gl_FragCoord.xy);
    if (texel.y >= 9) {
        // Left half: the scene there, and the step of its distance (or -1: not to go by). Right half: the picture.
        ivec2 spot = ivec2(texel.x % SPOTS.x, texel.y - 9);
        last = textureSize(Picture, 0) - 1;
        vec2 shift = 0.35 * vec2(cos(float(spot.x * 7 + spot.y * 3)), sin(float(spot.x * 5 + spot.y * 11)));
        ivec2 p = inside(ivec2((vec2(spot) + 0.5 + shift) / vec2(SPOTS) * vec2(last + 1)));
        float d = nearness(texelFetch(OpaqueDepth, p, 0).r);
        bool good = !layerAt(p) && itemAt(p) < 0.5;
        fragColor = texel.x < SPOTS.x ? vec4(scene(After, p), good ? hazeStep(d) : -1.0) : vec4(untone(texelFetch(Picture, p, 0).rgb), 1.0);
        return;
    }
    if (texel.x >= 16) {
        fragColor = vec4(0.0);
        return;
    }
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
            if (!(s > 0.03 && s < 0.95 && a > 1.0e-4 && a < 1.0e4) || itemAt(p) > 0.5) continue;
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
    float power = clamp((cov + few) / (var + few), 0.5, 4.0);
    fragColor = vec4(power, 0.0, 0.0, 1.0);
    int texel = int(gl_FragCoord.x) - 1;
    if (texel < 0) return;
    // The rest: what the pack does to the world at each distance, light = scene * x + y (x: the first STEPS texels,
    // y: the others). Haze adds light and leaves less of the detail: by an exposure alone, the world behind a pane
    // came out too dark and harsh, and showed as a dark strip next to a pane that moved off it. From the whole screen,
    // where no block is in front (ice has a pattern of its own, which would pass for haze).
    float here = float(texel % STEPS);
    vec3 lights = vec3(0.0), froms = vec3(0.0);
    vec2 squares = vec2(0.0); // from * from, from * light
    float m = 1.0e-9, found = 0.0;
    for (int j = 0; j < SPOTS.y; j++) {
        for (int i = 0; i < SPOTS.x; i++) {
            vec4 spot = texelFetch(Samples, ivec2(i, 9 + j), 0);
            if (spot.w < 0.0) continue;
            // (The sky has no haze, and is no example for the world far away.)
            if ((spot.w > float(STEPS) - 1.5) != (texel % STEPS == STEPS - 1)) continue;
            float off = spot.w - here;
            float w = 1.0 / (1.0 + 1.0 * off * off);
            w = w * w;
            found += w;
            vec3 shown = texelFetch(Samples, ivec2(SPOTS.x + i, 9 + j), 0).rgb, made = pow(spot.rgb, vec3(power));
            // (Bright things would outweigh all others.)
            float x = dot(made, luma), y = dot(shown, luma);
            w /= 1.0e-3 + y * y;
            lights += w * shown;
            froms += w * made;
            squares += w * x * vec2(x, y);
            m += w;
        }
    }
    float middle = dot(froms, luma) / m, middleLight = dot(lights, luma) / m;
    float spread = max(squares.x / m - middle * middle, 0.0), joint = squares.y / m - middle * middleLight;
    float plain = 0.005 * middle * middle + 1.0e-12;
    float left = clamp((joint * middle / max(middleLight, 1.0e-6) + plain) / (spread + plain), 0.1, 1.0);
    vec3 clear = lights / max(froms, vec3(1.0e-9)) * left;
    vec4 now = texel < STEPS ? vec4(min(clear, vec3(6.0e4)), 0.0) : vec4(max(lights - clear * froms, vec3(0.0)) / m, 0.0);
    // One frame's spots are few for that, and it would flicker: a tenth of the way per frame. What is not in sight now
    // stays known for a few seconds. (Alpha: how well it is known.)
#ifdef FIRST
    vec4 old = vec4(0.0);
#else
    vec4 old = texelFetch(Last, ivec2(gl_FragCoord.xy), 0);
#endif
    float sure = smoothstep(2.0, 8.0, found);
    fragColor = vec4(mix(old.rgb, now.rgb, sure / max(sure + 9.0 * old.a, 1.0e-6)), max(sure, 0.99 * old.a));
}
#else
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
    // Sky behind: as the pack shows the clear sky around here, the nearest most, or anywhere (the table's last step).
    // Its own glow lights up a thin frame in front, and by that alone the sky behind came out as a pale line.
    bool sky = false;
    for (int i = 0; i < 4; i++) sky = sky || nearness(texelFetch(OpaqueDepth, inside(at + ivec2(i & 1, i >> 1)), 0).r) <= 0.0;
    if (sky) {
        vec4 any = texelFetch(Curve, ivec2(STEPS, 0), 0);
        float all = 1.0e-9 + any.a / (240.0 * 240.0);
        vec3 lit = any.rgb * all, raw = vec3(all);
        for (int i = 0; i < 16; i++) {
            float turn = 2.3999632 * float(i), r = 3.0 * pow(60.0, (float(i) + 0.5) / float(16));
            ivec2 p = inside(at + ivec2(vec2(cos(turn), sin(turn)) * r));
            if (nearness(texelFetch(OpaqueDepth, p, 0).r) > 0.0 || layerAt(p)) continue;
            vec3 made = pow(scene(After, p), power);
            float w = 1.0 / (r * r) / max(dot(made, luma), 1.0e-4);
            lit += untone(texelFetch(Picture, p, 0).rgb) * w;
            raw += made * w;
            all += w;
        }
        if (all > 1.0e-6) exposure = lit / max(raw, vec3(1.0e-9));
    }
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
    float unsure = 1.0e-4 + var.y * (1.0 - known) + 1.0 * var.x * known, usual = 0.5;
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
    // The layer only adds light, so no more than the brightness here allows. (Bright clouds behind tinted glass: before the
    // glass they are where the tone curve is flat, and their detail seemed to come through it whole.)
    through = min(through, sum.y / max(sum.x, 1.0e-4));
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
        vec3 before = pow(scene(Before, at), power);
        // By the haze there, else by the exposure alone.
        float d = nearness(texelFetch(OpaqueDepth, at, 0).r), place = hazeStep(d);
        int one = int(place), two = min(one + 1, STEPS - 1);
        vec4 clear = mix(texelFetch(Curve, ivec2(1 + one, 0), 0), texelFetch(Curve, ivec2(1 + two, 0), 0), fract(place));
        vec4 haze = mix(texelFetch(Curve, ivec2(1 + STEPS + one, 0), 0), texelFetch(Curve, ivec2(1 + STEPS + two, 0), 0), fract(place));
        float use = d > 0.0 ? clear.a : 0.0; // (The sky: STATS has seen to it.)
        vec3 much = mix(stats.rgb, clear.rgb, use), more = haze.rgb * use;
        vec3 lit = pow(scene(After, at), power);
        float there = hazeStep(nearness(texelFetch(Surface, at, 0).r));
        int p1 = int(there), p2 = min(p1 + 1, STEPS - 1);
        vec3 m1 = mix(texelFetch(Curve, ivec2(1 + p1, 0), 0).rgb, texelFetch(Curve, ivec2(1 + p2, 0), 0).rgb, fract(there));
        vec3 h1 = mix(texelFetch(Curve, ivec2(1 + STEPS + p1, 0), 0).rgb, texelFetch(Curve, ivec2(1 + STEPS + p2, 0), 0).rgb, fract(there));
        float over = dot(lit * stats.rgb, luma) / max(dot(lit * m1 + h1, luma), 1.0e-6);
        // The table is of the whole screen: somewhere dark it has far too much haze, and the ground came out pale beside the block.
        // As much too much as it says about the block itself here.
        over = mix(1.0, min(over, 1.0), use * (1.0 - smoothstep(0.3, 0.6, over)));
        much *= over;
        more *= over;
        behind = tone(before * much + more);
        // The scene is raw: grainy shadows, unsmoothed edges. What the pack did about that is in the finished picture,
        // and belongs to the world behind as far as that is what is seen here.
        vec3 smoothed = shown - tone(pow(scene(After, at), power) * stats.rgb);
        // (But no further than to what is right beside it there: more than that is the block's own edge. Before a plain sky
        // that left a dotted line where a thin frame was.)
        vec3 least = scene(Before, at), greatest = least;
        for (int i = 0; i < 4; i++) {
            vec3 beside = scene(Before, inside(at + ivec2((i & 1) * 2 - 1, (i >> 1) * 2 - 1)));
            least = min(least, beside);
            greatest = max(greatest, beside);
        }
        least = tone(pow(least, power) * much + more) - 0.01;
        greatest = tone(pow(greatest, power) * much + more) + 0.01;
        behind += smoothed * known * through / (through * through + (1.0 - through) * (1.0 - through));
        behind = clamp(clamp(behind, least, greatest), 0.0, 1.0);
        // Never more than the picture has: the layer can only add light. Where the detail here is the world behind's, that
        // is an edge of it, softened: it stays with the world. (In the layer, it was a thin dark line beside that edge.)
        behind = mix(behind, min(behind, shown / max(through, 1.0e-3)), known);
        vec3 most = shown / max(behind, vec3(1.0e-4));
        through = min(through, min(most.r, min(most.g, most.b)));
    }
    fragColor = vec4(behind, through);
}
#endif
#endif
#endif
#endif
