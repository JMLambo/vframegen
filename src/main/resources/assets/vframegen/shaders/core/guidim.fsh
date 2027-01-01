#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, how much a dark see-through part of the GUI (a vignette, the box behind the chat)
// darkens the world, added to the blue of the held item mask (lockmask.fsh). In generated frames the world moves under
// it like anywhere else and is darkened at the end; kept still like the rest of the GUI, it showed twice at its edge.
// b: 0 nothing, up to 0.45: that much of the world's colour (of 0.45) is taken away.

uniform sampler2D World;     // without the GUI
uniform sampler2D Final;     // with it
uniform sampler2D PrevWorld; // the same of the real frame before (this one's again without one)
uniform sampler2D PrevFinal;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// What part of the world's colour is left at the texel, from it and those around it: the same part of every colour, or it
// is something solid. -1: not that kind of GUI, -2: too dark there to tell.
float left(sampler2D world, sampler2D final, vec2 uv, vec3 w0, vec3 f0) {
    if (any(greaterThan(f0, w0 + 0.004))) return -1.0;
    float sum = dot(w0, w0) + 1.0e-5, k = dot(f0, w0) / sum;
    vec3 off = abs(f0 - w0 * k);
    if (max(off.r, max(off.g, off.b)) > 0.015) return sum < 0.004 ? -2.0 : -1.0;
    // Those around it that are darkened as much: near a step in the overlay (its edge) only the ones on this side.
    float both = k * sum;
    int fits = 0;
    vec2 px = 1.0 / vec2(textureSize(final, 0));
    for (int i = 1; i < 5; i++) {
        vec2 at = uv + vec2(i < 3 ? -3.0 : 3.0, (i & 1) == 0 ? -3.0 : 3.0) * px;
        vec3 f = texture(final, at).rgb, w = texture(world, at).rgb;
        off = abs(f - w * k);
        if (max(off.r, max(off.g, off.b)) > 0.03) continue;
        fits++;
        both += dot(f, w);
        sum += dot(w, w);
    }
    if (sum < 0.004 * float(fits + 1)) return -2.0;
    k = both / sum;
    return fits > 1 && k >= 0.02 && k <= 1.0 ? k : -1.0;
}

void main() {
    fragColor = vec4(0.0);
    vec3 w = texture(World, texCoord).rgb, f = texture(Final, texCoord).rgb;
    if (w == f) return;
    float k = left(World, Final, texCoord, w, f);
    if (k < 0.0) return;
    // Something grey and solid can look like that too, but not over another piece of world as well.
    float before = left(PrevWorld, PrevFinal, texCoord, texture(PrevWorld, texCoord).rgb, texture(PrevFinal, texCoord).rgb);
    if (before > -1.5 && abs(before - k) > 0.3) return;
    fragColor = vec4(0.0, 0.0, (1.0 - k) * 0.45, 0.0);
}
