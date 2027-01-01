#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, copy Xaero's minimap picture (nothing of the rest of the HUD over it)
// and mark where something is drawn over it. Output texel = one screen pixel of the minimap's rectangle.
// rgb: the picture. a: 1 something is drawn over it; else 0 the picture, or 0.5 the world shows through it,
// plus half of how much a see-through dark overlay darkens it (0 to 0.43).

uniform sampler2D Pip;   // the minimap's own texture
uniform sampler2D Final; // what was shown: world + GUI
uniform sampler2D World; // without the GUI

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
    vec3 c = l.rgb;
    bool clear = l.a < 0.99;
    // Where the map is see-through (nothing explored there), the world is behind it: what is drawn over it shows by
    // being neither. (The game lays the picture down with the alpha already in its colours.)
    if (clear) {
        c += texture(World, screenUv).rgb * (1.0 - l.a);
        if (max(f.r, max(f.g, f.b)) <= 1.0) c = min(c, 1.0); // (an HDR picture goes past 1)
    }
    vec3 d = abs(f - c);
    float flag = clear ? 0.5 : 0.0;
    if (max(d.r, max(d.g, d.b)) > Rect2.z) {
        // Only darkened (a see-through dark box, a vignette): how much, so the map under it can still turn.
        float k = clamp(dot(f, c) / max(dot(c, c), 1.0e-4), 0.0, 1.0);
        d = abs(f - c * k);
        bool tint = k > 0.15 && max(c.r, max(c.g, c.b)) > 0.1 && max(d.r, max(d.g, d.b)) <= Rect2.z * 0.5;
        flag = tint ? flag + (1.0 - k) * 0.5 : 1.0;
    }
    fragColor = vec4(c, flag);
}
