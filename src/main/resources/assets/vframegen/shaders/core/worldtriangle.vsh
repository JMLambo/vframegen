#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: the whole screen, for the world of a frame whose mobs are drawn already (reproject.fsh, MOB): at a depth
// behind every mob (0.7 and up) and in front of what is not drawn yet (0), so that no pixel under a mob is worked out.

layout(location = 0) out vec2 texCoord;

void main() {
    vec2 position = vec2(gl_VertexIndex == 1 ? 3.0 : -1.0, gl_VertexIndex == 2 ? 3.0 : -1.0);
    gl_Position = vec4(position, 0.25, 1.0);
    texCoord = position * 0.5 + 0.5;
}
