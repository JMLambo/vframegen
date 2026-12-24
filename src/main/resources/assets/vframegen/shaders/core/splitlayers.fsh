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
// Without: writes the world behind it. SCENE: from the finished picture (World: anti-aliased, with post effects),
// with only what the translucent blocks changed taken out; the plain picture next to the held item.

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

void main() {
    ivec2 last = textureSize(After, 0) - 1;
    ivec2 at = clamp(ivec2(texCoord * vec2(last + 1)), ivec2(0), last);
    vec4 after = texelFetch(After, at, 0);
    vec3 before = texelFetch(Before, at, 0).rgb;
    float d = texelFetch(AfterDepth, at, 0).r, behind = texelFetch(BeforeDepth, at, 0).r;
#ifdef REVERSED
    bool layer = d > behind;
#else
    bool layer = d < behind;
#endif
    // Drawn without a depth of its own (particles, rain, name tags): it stays with the world, as before.
#ifdef LAYER
    fragColor = layer ? vec4(max(after.rgb - before * (1.0 - after.a), vec3(0.0)), after.a) : vec4(0.0);
#else
    vec3 base = layer ? before : after.rgb;
#ifdef SCENE
    bool item = false;
    for (int y = -1; y <= 1 && !item; y++) {
        for (int x = -1; x <= 1; x++) {
            if (texelFetch(Mask, clamp(at + ivec2(x, y), ivec2(0), last), 0).r > 0.5) {
                item = true;
                break;
            }
        }
    }
    if (!item) base = max(texelFetch(World, at, 0).rgb + base - after.rgb, vec3(0.0));
#endif
    fragColor = vec4(base, 1.0);
#endif
}
