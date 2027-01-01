#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: the boxes around the parts of moving mobs (head, legs, body...), where each part is in the generated frame,
// for reproject.fsh's MOB pass to fill (MOBMARKS: where it was in the source). 36 vertices a part: those of A first, those of B from part 256 on.

// (The same block as in reproject.fsh.)
layout(std140) uniform FrameGen {
    mat4 DstInvViewProjRot; // output NDC -> view direction (rotation only)
    mat4 AInvViewProj;      // A NDC -> position relative to A's camera
    mat4 ADstViewProj;      // position relative to A's camera -> output clip
    mat4 AViewProjRot;      // direction -> A clip
    mat4 BInvViewProj;
    mat4 BDstViewProj;
    mat4 BViewProjRot;
    vec4 Params;   // x: GUI diff threshold, y: debug tint, z: sharpness, w: debug view
    vec4 Params2;  // x: reversed Z, y: depth range zero-to-one, z: 1/width, w: 1/height
    vec4 AFlags;   // x: hand buffer valid, y: near-depth hand lock, z: its depth threshold, w: use depth
    vec4 BFlags;
    vec4 Mix;      // x: position between A (0) and B (1), y: mobs move with their body only (setting entityRotation),
                   // z: a shader pack's darkening towards the screen edges (0: none), w: 1: dark places more
    vec4 EntCount; // x: entities in A, y: in B, z/w: TerrainA/B valid
    // Per source, 32 x (box min (w: screen motion x), box max (w: y), motion to the output frame (w:
    // body turn, radians), screen rectangle in the output, position it turns about), relative to its camera.
    vec4 EntA[160];
    vec4 EntB[160];
    mat4 AToB;      // position relative to A's camera -> B clip (optical flow)
    mat4 BToA;      // position relative to B's camera -> A clip
    vec4 FlowParams; // x: optical flow on, y: trusted forward/backward disagreement (pixels^2), zw: texel value -> uv
    vec4 FlowLimits; // x: smallest residual used (pixels), y: largest, zw: measured image size (pixels)
    vec4 Out;        // x: output pixels per full-resolution pixel (the render scale in the LOWRES pass, else 1),
                     // y: LOWRES reads NoHand, the image the real frames are upscaled from,
                     // z: World is the temporal upscaler's image (read with Catmull-Rom),
                     // w: autoHudMotion on (any mod's world-anchored HUD is found and moved)
    // Xaero's rotating minimap, per source: centre and half size (output pixels, y up; w: on), then
    // the turn to the output frame (radians), the radius at its centre (player arrow) kept still and, in z,
    // 1 for a round map (turned inside its disc, not its square).
    vec4 MapA;
    vec4 MapA2;
    vec4 MapB;
    vec4 MapB2;
    // Where each source's minimap picture (MapA / MapB, nothing of the rest of the HUD over it) is on screen:
    // lower left corner and size (output pixels, y up); empty without one.
    vec4 LayerA;
    vec4 LayerB;
    vec4 DepthScale; // xy: size of every depth texture here (pixels), less 0.002 (depth.glsl)
};
// Per part 8 rows, see reproject.fsh.
layout(std140) uniform FrameGenPartsA0 {
    vec4 PartA0[1024];
};
layout(std140) uniform FrameGenPartsA1 {
    vec4 PartA1[1024];
};
layout(std140) uniform FrameGenPartsB0 {
    vec4 PartB0[1024];
};
layout(std140) uniform FrameGenPartsB1 {
    vec4 PartB1[1024];
};

layout(location = 0) out vec3 boxPoint;
layout(location = 1) flat out vec3 eye;
layout(location = 2) flat out int boxPart;
layout(location = 3) flat out vec3 otherEye;
// The view ray in the box's own space (from -1 to 1), worked out here once and not for every pixel: from boxEye along
// boxDir (1: this point of the box). boxSize: the box as the model has it, without the padding.
layout(location = 4) out vec3 boxDir;
layout(location = 5) flat out vec3 boxEye;
layout(location = 6) flat out vec3 boxSize;
layout(location = 7) flat out vec3 boxMiddle; // in the source
layout(location = 8) flat out vec3 boxGrow;

vec4 partRow(bool fromB, int pk, int r) {
    int i = (pk & 127) * 8 + r;
    return pk < 128 ? (fromB ? PartB0[i] : PartA0[i]) : (fromB ? PartB1[i] : PartA1[i]);
}

vec3 dotRows(bool fromB, int pk, vec4 p) {
    return vec3(dot(partRow(fromB, pk, 3), p), dot(partRow(fromB, pk, 4), p), dot(partRow(fromB, pk, 5), p));
}

void main() {
    boxPart = gl_VertexIndex / 36;
    bool fromB = boxPart >= 256;
    int pk = boxPart & 255, v = gl_VertexIndex % 36, k = v % 6;
    // Corner of side v / 6 of a cube from -1 to 1.
    vec2 c = vec2(k == 1 || k == 2 || k == 4 ? 1.0 : -1.0, k == 2 || k == 4 || k == 5 ? 1.0 : -1.0);
    float side = v / 6 % 2 == 0 ? -1.0 : 1.0;
    vec3 corner = v < 12 ? vec3(side, c) : v < 24 ? vec3(c.x, side, c.y) : vec3(c, side);
    // Out of the box's own space into the source, then to where the part is in the output.
    vec4 b0 = partRow(fromB, pk, 0), b1 = partRow(fromB, pk, 1), b2 = partRow(fromB, pk, 2);
    mat3 toBox = transpose(mat3(b0.xyz, b1.xyz, b2.xyz));
    vec4 p = vec4(inverse(toBox) * (corner - vec3(b0.w, b1.w, b2.w)), 1.0);
#ifdef MOBMARKS
    mat4 toSource = fromB ? BViewProjRot : AViewProjRot;
    // A bit bigger, by about two pixels at that distance: at a lower render scale the depth has bigger pixels than the
    // mask, and one whose middle is in the box can be drawn beside it. Which ones are in the box is asked there.
    float px = 4.0 * max(Params2.z, Params2.w) * max((toSource * p).w, 0.0);
    corner *= 1.0 + px * vec3(length(b0.xyz), length(b1.xyz), length(b2.xyz));
    p = vec4(inverse(toBox) * (corner - vec3(b0.w, b1.w, b2.w)), 1.0);
    gl_Position = toSource * p;
    gl_Position.z = 0.5 * gl_Position.w; // (never cut off by the near or far plane)
    return;
#endif
    boxGrow = vec3(0.0);
#ifdef MOBEDGE
    // Bigger by HALO (reproject.fsh) pixels of 1080, at the distance of its middle (a bit more: the field of view).
    vec4 middle = (fromB ? BDstViewProj : ADstViewProj) * vec4(dotRows(fromB, pk, vec4(inverse(toBox) * -vec3(b0.w, b1.w, b2.w), 1.0)), 1.0);
    boxGrow = 2.0 * 12.0 / 1080.0 * max(middle.w, 0.05) / length(vec3((fromB ? BDstViewProj : ADstViewProj)[0].y, (fromB ? BDstViewProj : ADstViewProj)[1].y, (fromB ? BDstViewProj : ADstViewProj)[2].y))
            * vec3(length(b0.xyz), length(b1.xyz), length(b2.xyz));
    corner *= 1.0 + boxGrow;
    p = vec4(inverse(toBox) * (corner - vec3(b0.w, b1.w, b2.w)), 1.0);
#endif
    boxPoint = vec3(dot(partRow(fromB, pk, 3), p), dot(partRow(fromB, pk, 4), p), dot(partRow(fromB, pk, 5), p));
    mat4 toClip = fromB ? BDstViewProj : ADstViewProj;
    // The camera: the one point that lands nowhere on the screen (x, y and w all 0).
    vec4 at = inverse(toClip) * vec4(0.0, 0.0, 1.0, 0.0);
    eye = at.xyz / at.w;
    at = inverse(fromB ? ADstViewProj : BDstViewProj) * vec4(0.0, 0.0, 1.0, 0.0);
    otherEye = at.xyz / at.w;
    vec3 from = eye - vec3(partRow(fromB, pk, 3).w, partRow(fromB, pk, 4).w, partRow(fromB, pk, 5).w);
    from = from.x * partRow(fromB, pk, 3).xyz + from.y * partRow(fromB, pk, 4).xyz + from.z * partRow(fromB, pk, 5).xyz;
    boxEye = toBox * from + vec3(b0.w, b1.w, b2.w);
    boxDir = corner - boxEye;
    boxMiddle = inverse(toBox) * -vec3(b0.w, b1.w, b2.w);
    boxSize = 1.0 - 0.02 * vec3(length(b0.xyz), length(b1.xyz), length(b2.xyz));
    gl_Position = toClip * vec4(boxPoint, 1.0);
#ifdef MOBEDGE
    // Only from the frame nearer in time, unless it does not have the part.
    if (fromB != (Mix.x >= 0.5) && partRow(fromB, pk, 7).z > 0.5) gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
#endif
}
