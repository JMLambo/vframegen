#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: where a real frame's translucent blocks are, for layertiles.vsh. Each pixel: the nearest block in 8 x 8
// pixels of the step before (FIRST: of the layer itself), as nearness ^ 0.25, or 0 where there is none.
// MARK: with layertiles.vsh, which only marks squares in the depth buffer. No colour is written.

#ifdef MARK
layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = vec4(0.0);
}
#else
#ifdef FIRST
uniform sampler2D Layer; // splitlayers.fsh, splitpack.fsh
uniform sampler2D Depth; // with the blocks in it
#else
uniform sampler2D Tiles;
#endif

layout(location = 0) out vec4 fragColor;

void main() {
    ivec2 from = ivec2(gl_FragCoord.xy) * 8;
    float nearest = 0.0;
#ifdef FIRST
    ivec2 to = min(from + 8, textureSize(Layer, 0));
    for (int y = from.y; y < to.y; y++) {
        for (int x = from.x; x < to.x; x++) {
            if (texelFetch(Layer, ivec2(x, y), 0).a <= 0.0) continue;
            float d = texelFetch(Depth, ivec2(x, y), 0).r;
#ifndef REVERSED
            d = 1.0 - d;
#endif
            nearest = max(nearest, max(d, 1.0e-8));
        }
    }
    // (Half floats: the root keeps far blocks apart from none.)
    nearest = sqrt(sqrt(nearest));
#else
    ivec2 to = min(from + 8, textureSize(Tiles, 0));
    for (int y = from.y; y < to.y; y++) {
        for (int x = from.x; x < to.x; x++) nearest = max(nearest, texelFetch(Tiles, ivec2(x, y), 0).r);
    }
#endif
    fragColor = vec4(nearest, 0.0, 0.0, 1.0);
}
#endif
