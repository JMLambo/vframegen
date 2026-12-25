#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: sets the alpha of the main picture (the pipeline writes alpha only). See splitlayers.fsh.

layout(location = 0) out vec4 fragColor;

void main() {
#ifdef OPAQUE
    fragColor = vec4(1.0);
#else
    fragColor = vec4(0.0);
#endif
}
