// Reads a depth texture at uv: the pixel a nearest, clamp-to-edge sampler gives.
//
// Always use this, never texture() or textureLod(), on a depth texture: NVIDIA's Vulkan driver on RTX 50
// cards can lose the device (the game crashes) when a shader samples one. A fetch has no sampler.
//
// DEPTH_SCALE: uv to pixel, a hair less than the texture's size, so that uv 1 is still the last pixel.
// A shader that reads many spots can define it as a uniform, which is cheaper than asking for the size.
#ifndef DEPTH_SCALE
#define DEPTH_SCALE(tex) (vec2(textureSize(tex, 0)) - 0.002)
#endif
#define depthAt(tex, uv) texelFetch(tex, ivec2(clamp(uv, 0.0, 1.0) * DEPTH_SCALE(tex)), 0).r
