#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: see flatmap.vsh. xy: from the generated frame to the real one (uv), z: which (see there), w: 1 for A, 2 for B.
layout(location = 0) in vec2 from;
layout(location = 1) flat in vec2 kind;
layout(location = 2) in vec3 spot;

layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = vec4(from - (spot.xy / spot.z * 0.5 + 0.5), kind.x, 1.0 + kind.y);
}
