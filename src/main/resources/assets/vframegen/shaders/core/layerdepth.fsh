#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, the depth a generated frame moves each pixel by, where translucent blocks
// (ice, stained glass, water) are drawn in front of the opaque world.
//
// The depth from before the translucents (OpaqueDepth) is right when what is seen is the world behind them
// (water: the sand under it). When what is seen is the translucent surface itself (ice, the frame of a pane,
// stained glass) it is wrong: the surface moves with the background, and tears at its edges. So there, the
// depth with the translucents in it (SurfaceDepth) is used.
//
// Which one is seen: over a small window, how well the finished picture (ColorAfter) is explained by the
// picture before the translucents (ColorBefore) alone, as a dimmed copy of it (a tint) with a constant on top.
// Explained: the background's detail shows through. Not explained: the surface has detail of its own.

uniform sampler2D OpaqueDepth;
uniform sampler2D SurfaceDepth;
uniform sampler2D ColorBefore;
uniform sampler2D ColorAfter;

layout(location = 0) in vec2 texCoord;

const int R = 3; // window: 7 x 7

// Brighter is nearer or not: with reversed Z the nearer depth is the larger.
bool nearer(float a, float b) {
#ifdef REVERSED
    return a > b * 1.002 + 1.0e-7;
#else
    return a < b - (1.0 - b) * 0.002 - 1.0e-7;
#endif
}

float lum(vec3 c) {
    // Compressed, so that a dark and a bright part count alike.
    return sqrt(max(dot(c, vec3(0.299, 0.587, 0.114)), 0.0));
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    float opaque = texelFetch(OpaqueDepth, p, 0).r;
    float surface = texelFetch(SurfaceDepth, p, 0).r;
    gl_FragDepth = opaque;
    if (!nearer(surface, opaque)) return; // nothing translucent in front here

    ivec2 hi = textureSize(OpaqueDepth, 0) - 1;
    float n = 0.0, sa = 0.0, sb = 0.0, saa = 0.0, sbb = 0.0, sab = 0.0;
    for (int y = -R; y <= R; y++) {
        for (int x = -R; x <= R; x++) {
            ivec2 q = clamp(p + ivec2(x, y), ivec2(0), hi);
            float a = lum(texelFetch(ColorAfter, q, 0).rgb);
            float b = lum(texelFetch(ColorBefore, q, 0).rgb);
            n += 1.0;
            sa += a;
            sb += b;
            saa += a * a;
            sbb += b * b;
            sab += a * b;
        }
    }
    float ma = sa / n, mb = sb / n;
    float va = max(saa / n - ma * ma, 0.0);
    float vb = max(sbb / n - mb * mb, 0.0);
    float cab = sab / n - ma * mb;
    // After = c * Before + constant, the best c in 0..1 (a tint dims what is behind it, never inverts it).
    float c = vb > 1.0e-6 ? clamp(cab / vb, 0.0, 1.0) : 0.0;
    float residual = max(va - 2.0 * c * cab + c * c * vb, 0.0);
    // The background's detail is what is seen only where there is detail and it is (mostly) the background's. Flat
    // spots (a pane's middle, water over smooth ground) go with the surface: it is the same plane all around, so
    // the depth stays even, where choosing by the little detail there made it flicker from pixel to pixel.
    bool background = va > 1.5e-4 && residual < 0.4 * va;
    if (!background) gl_FragDepth = surface;
}
