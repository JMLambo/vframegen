// Reads a depth texture at uv: the pixel a nearest, clamp-to-edge sampler gives.
//
// Always use this, never texture() or textureLod(), on a depth texture: NVIDIA's Vulkan driver on RTX 50
// cards can lose the device (the game crashes) when a shader samples one. A fetch has no sampler.
//
// The pixel must be exactly floor(uv * size), as elsewhere in the shaders: at a render scale of 67% or 80% many
// spots are right between two pixels, and a size that is a hair off reads the wrong one.
//
// DEPTH_SIZE: the texture's size. A shader that reads many spots can define it as a uniform, which is cheaper
// than asking for it.
#ifndef DEPTH_SIZE
#define DEPTH_SIZE(tex) vec2(textureSize(tex, 0))
#endif
#define depthAt(tex, uv) texelFetch(tex, ivec2(min(clamp(uv, 0.0, 1.0) * DEPTH_SIZE(tex), DEPTH_SIZE(tex) - 1.0)), 0).r
