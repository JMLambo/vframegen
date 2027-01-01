#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: see neartiles.vsh.
layout(location = 0) flat in vec4 comesBy;

layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = comesBy;
}
