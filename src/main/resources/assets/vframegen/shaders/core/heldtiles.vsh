#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: the tiles of a real frame with the held item or its reach in them (flattiles.fsh), for HELDEDGE in reproject.fsh.

uniform sampler2D HeldTiles;
uniform sampler2D HeldDepth; // (only for its size)

layout(location = 0) out vec2 texCoord;

void main() {
    ivec2 size = textureSize(HeldDepth, 0), tiles = textureSize(HeldTiles, 0);
    int tile = max(8, (size.y + 134) / 135); // (FrameGenerator.nearTile)
    int id = gl_VertexIndex / 6, v = gl_VertexIndex % 6;
    ivec2 at = ivec2(id % tiles.x, id / tiles.x);
    ivec2 side = ivec2(v == 1 || v == 2 || v == 4 ? 1 : 0, v == 2 || v == 4 || v == 5 ? 1 : 0);
    bool held = texelFetch(HeldTiles, at, 0).w < -0.5;
    texCoord = held ? min(vec2((at + side) * tile) / vec2(size), 1.0) : vec2(0.0);
    gl_Position = vec4(held ? texCoord * 2.0 - 1.0 : vec2(2.0), 0.0, 1.0);
}
