#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, takes the picture of the world apart into two layers: translucent blocks (glass,
// ice, water) and the world behind them. One depth per pixel cannot move both: a pane moved by the depth behind it
// tears at its edges, and what is behind it moved by the pane's depth slides.
//
// The game blends each translucent surface as world * (1 - a) + colour * a, and keeps 1 - (1 - a1)(1 - a2)... in
// alpha when that starts at 0 (FrameGenerator clears it). So After = Before * (1 - After.a) + layer, exactly.
//
// LAYER: writes the layer: rgb what it adds (premultiplied), a how much it covers.
// Without: writes the world behind it.
// SCENE: from the finished picture (World: anti-aliased, with post effects); the plain one next to the held item.

uniform sampler2D Before;      // the world right before translucent blocks were drawn
uniform sampler2D BeforeDepth;
uniform sampler2D After;       // the world before the held item; a: how much translucent blocks cover
uniform sampler2D AfterDepth;
#ifdef SCENE
uniform sampler2D World;
uniform sampler2D Mask;        // r: held item (lockmask.fsh)
#endif

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

ivec2 last;

ivec2 inside(ivec2 at) {
    return clamp(at, ivec2(0), last);
}

// The layer at a pixel; behind: the world there without it.
vec4 layerOf(ivec2 at, out vec3 behind) {
    vec4 after = texelFetch(After, at, 0);
    float d = texelFetch(AfterDepth, at, 0).r, opaque = texelFetch(BeforeDepth, at, 0).r;
#ifdef REVERSED
    bool layer = d > opaque;
#else
    bool layer = d < opaque;
#endif
    // Drawn without a depth of its own (particles, rain, name tags): it stays with the world, as before.
    behind = after.rgb;
    if (!layer) return vec4(0.0);
    behind = texelFetch(Before, at, 0).rgb;
    return vec4(max(after.rgb - behind * (1.0 - after.a), vec3(0.0)), after.a);
}

void main() {
    last = textureSize(After, 0) - 1;
    ivec2 at = inside(ivec2(texCoord * vec2(last + 1)));
    vec3 base;
    vec4 layer = layerOf(at, base);
#ifdef SCENE
    bool item = false;
    for (int y = -1; y <= 1 && !item; y++) {
        for (int x = -1; x <= 1; x++) {
            if (texelFetch(Mask, inside(at + ivec2(x, y)), 0).r > 0.5) {
                item = true;
                break;
            }
        }
    }
    if (!item) {
        // Anti-aliasing mixed the pixels along a block's edge with their neighbour across it. Left in the world
        // behind, that would be a second, faint edge that moves on its own: how much was mixed in is worked out
        // here, and the layer gets its share.
        vec3 here = texelFetch(After, at, 0).rgb, shown = texelFetch(World, at, 0).rgb, rest = shown - here;
        vec4 mixed = layer;
        float left = dot(rest, rest);
        for (int k = 0; k < 4 && left > 1.0e-5; k++) {
            ivec2 other = inside(at + (k == 0 ? ivec2(1, 0) : k == 1 ? ivec2(-1, 0) : k == 2 ? ivec2(0, 1) : ivec2(0, -1)));
            vec3 unused;
            vec4 beside = layerOf(other, unused);
            if (abs(beside.a - layer.a) < 0.02) continue;
            vec3 step = texelFetch(After, other, 0).rgb - here;
            float size = dot(step, step);
            if (size < 1.0e-4) continue;
            float part = clamp(dot(shown - here, step) / size, 0.0, 0.6);
            vec3 r = shown - here - step * part;
            if (dot(r, r) < left) {
                left = dot(r, r);
                rest = r;
                mixed = mix(layer, beside, part);
            }
        }
        // Only on the block itself: a pixel beside it has the depth of the world, and would move with that.
        if (layer.a > 0.0) layer = mixed;
        base = max(base + rest, vec3(0.0));
    }
#endif
#ifdef LAYER
    fragColor = layer;
#else
    fragColor = vec4(base, 1.0);
#endif
}
