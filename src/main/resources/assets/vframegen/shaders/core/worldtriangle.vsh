#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: the whole screen, for the world of a frame whose mobs are drawn already (reproject.fsh, MOB): at a depth
// behind every mob (0.7 and up) and in front of what is not drawn yet (0), so that no pixel under a mob is worked out.

// LABELMARKS: the whole screen of a real frame, A (vertices 0 to 2) or B (3 to 5).

layout(location = 0) out vec2 texCoord;
#ifdef LABELMARKS
layout(location = 1) flat out int markSource;
#endif

void main() {
    int corner = gl_VertexIndex;
#ifdef LABELMARKS
    markSource = corner / 3;
    corner %= 3;
#endif
    vec2 position = vec2(corner == 1 ? 3.0 : -1.0, corner == 2 ? 3.0 : -1.0);
    gl_Position = vec4(position, 0.25, 1.0);
    texCoord = position * 0.5 + 0.5;
}
