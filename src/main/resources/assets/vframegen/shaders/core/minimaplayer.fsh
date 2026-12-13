#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, copy Xaero's minimap picture (nothing of the rest of the HUD over it)
// and mark where something is drawn over it. Output texel = one screen pixel of the minimap's rectangle.
// rgb: the picture. a: 0 the picture shows as it is, 1 something is drawn over it, 0.5 not part of the picture.

uniform sampler2D Pip;   // the minimap's own texture
uniform sampler2D Final; // what was shown: world + GUI

layout(std140) uniform LayerParams {
    vec4 Rect;  // xy: the rectangle's lower left corner on screen (pixels, y up), zw: screen size (pixels)
    vec4 Rect2; // xy: its size (pixels), z: how much a pixel may differ and still be the picture
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec4 l = texture(Pip, texCoord);
    vec2 screenUv = (Rect.xy + texCoord * Rect2.xy) / Rect.zw;
    vec3 f = texture(Final, screenUv).rgb;
    vec3 d = abs(f - l.rgb);
    float flag = l.a < 0.99 ? 0.5 : (max(d.r, max(d.g, d.b)) > Rect2.z ? 1.0 : 0.0);
    fragColor = vec4(l.rgb, flag);
}
