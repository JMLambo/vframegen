#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: builds a frame for a camera pose that was never rendered, from real frames.
//
// Low-latency mode: one source, the last real frame (A), warped towards the camera of the frame
// being rendered right now.
// Interpolated mode (#define INTERPOLATE): two sources, the real frame on screen (A) and the next
// one, held back (B). Each is warped to the in-between camera and the results are merged: where
// one source did not see a spot (screen edge, behind an object) the other usually did.
//
// Warping a source: for each output pixel, find the source pixel that lands on it. That is a
// fixed-point problem (the landing spot depends on the depth at the source pixel), solved with a
// few iterations from two starting points; the sky (no depth) is a pure rotation.
//
// Works on every renderpearl backend (Vulkan, OpenGL): both use zero-to-one depth (or say they
// don't, Params2.y) and the same texture/NDC orientation.

uniform sampler2D WorldA;      // world, before the GUI
uniform sampler2D DepthA;      // world depth, before the held item
uniform sampler2D MaskA;       // held item mask: r hand buffer, g near-depth lock (grown)
uniform sampler2D NoHandA;     // world before the held item (vanilla only)
uniform sampler2D FinalA;      // what was shown: world + GUI
uniform sampler2D TerrainA;    // depth before entities were drawn (EntCount.z)
#ifdef INTERPOLATE
uniform sampler2D WorldB;
uniform sampler2D DepthB;
uniform sampler2D MaskB;
uniform sampler2D NoHandB;
uniform sampler2D FinalB;
uniform sampler2D TerrainB;
// Hardware optical flow (NVIDIA), FlowParams.x: per pixel of A, where it went in B (FlowA), and per
// pixel of B, where it was in A (FlowB). RG16 snorm; times FlowParams.zw it is a uv offset.
#ifdef FLOWTEX
uniform sampler2D FlowA;
uniform sampler2D FlowB;
#endif
// The picture is drawn twice. FIRST: from the frame nearer in time (or the only one) alone, at every pixel.
// The few that need more (the other frame, the memory, a guess) it leaves out, and marks in the depth buffer.
// Then all of this, but the depth test lets only the marked pixels through. In one draw every pixel paid for code
// that one in twenty runs.
#endif
#ifdef MEMORY
// The world behind the held item, remembered from earlier real frames, in A's camera (scenememory.fsh).
uniform sampler2D Memory;
#endif

#ifdef NEARTILES
uniform sampler2D Near; // neartiles.vsh: where things close to the camera went, for A in the left half and B in the right
#endif

#ifdef LIGHT
uniform sampler2D Light; // how the light on the world changed from A to B, a small picture (LIGHTTILES, lightspread.fsh)
#endif
#ifdef SIMPLE
uniform sampler2D Map; // flatmap.vsh: where the flat pieces of the real frames went
#endif
#ifdef DRAWN
uniform sampler2D Drawn; // LAYER: the depth that the passes before it wrote, see drawnFar
#endif
#ifdef BELOW
uniform sampler2D Below; // LAYER: the picture so far, the world behind the blocks
#endif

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
                     // w: autoHudMotion on (any mod's world-anchored HUD is found, LABELMARKS, and moved)
    // Xaero's rotating minimap, per source: centre and half size (output pixels, y up; w: on), then
    // the turn to the output frame (radians), the radius at its centre (player arrow) kept still and, in z,
    // 1 for a round map (turned inside its disc, not its square). MapA2.w, MapB2.w: how high that camera is within its block.
    vec4 MapA;
    vec4 MapA2;
    vec4 MapB;
    vec4 MapB2;
    // Where each source's minimap picture (MapA / MapB, nothing of the rest of the HUD over it) is on screen:
    // lower left corner and size (output pixels, y up); empty without one.
    vec4 LayerA;
    vec4 LayerB;
    vec4 DepthSize; // xy: size of every depth texture here (pixels), for depth.glsl
};

#define DEPTH_SIZE(tex) DepthSize.xy
#include <vframegen:depth.glsl>

// The parts of the moving entities' models (head, legs, body...), per source, 8 vec4 each: rows 0-2 map a
// point (relative to the source camera) into the part's box, scaled to -1..1; rows 3-5 move it to where that
// part is at the output frame; then the moved part's rectangle in the output (uv) and the screen motion of its
// centre (xy, uv), the same part in the other source (z, from 1; 0: none) and whether something without parts, such as
// a dropped item, is next to its mob or in front of it (w). Entities without parts come first in the list. An entity's parts: its Ent slot 4 w = first * 256 + count (0: none).
// 128 parts per block (16 KiB, the least a driver must allow for one block), two blocks per source.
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

// Row r (0-7) of part pk of a source.
vec4 partRow(bool fromB, int pk, int r) {
    int i = (pk & 127) * 8 + r;
    return pk < 128 ? (fromB ? PartB0[i] : PartA0[i]) : (fromB ? PartB1[i] : PartA1[i]);
}

#ifdef MAPLAYER
uniform sampler2D PicA; // rgb: the minimap's own picture, a: what is drawn over it (minimaplayer.fsh)
#ifdef INTERPOLATE
uniform sampler2D PicB;
#endif
#endif

#ifdef COMPOSITE
// LOWRES + COMPOSITE: generated frames drawn at the render scale. The LOWRES pass does the search
// (most of the cost) on fewer pixels; it is upscaled like the real frames; this full-resolution pass
// then puts back what must stay sharp, the GUI and the held item, and keeps the upscaled world.
uniform sampler2D Upscaled;
#endif

#ifdef LABELMARKS
layout(location = 0) in vec2 texCoord;
layout(location = 1) flat in int markSource; // 0: A, 1: B (worldtriangle.vsh)
#elif defined(MOBMARKS)
layout(location = 2) flat in int boxPart;
#elif defined(BITS) || defined(BITMARKS)
layout(location = 0) in vec4 spotA; // the point of the particle in A's clip space, and in B's (particles.vsh)
layout(location = 1) in vec4 spotB;
layout(location = 2) flat in vec2 known; // above 0: A, B has it
layout(location = 3) flat in int bitSource;
#elif defined(MOB)
layout(location = 0) in vec3 boxPoint;     // on the box of a mob's part, where it is in the output (mobparts.vsh)
layout(location = 1) flat in vec3 eye;     // the output camera; both relative to the source's camera
layout(location = 2) flat in int boxPart;  // the part, 256 and up: of B
layout(location = 3) flat in vec3 otherEye; // the output camera, relative to the other source's
layout(location = 4) in vec3 boxDir;       // the view ray in the box's own space, see mobparts.vsh
layout(location = 5) flat in vec3 boxEye;
layout(location = 6) flat in vec3 boxSize;
layout(location = 7) flat in vec3 boxMiddle; // in the source
layout(location = 8) flat in vec3 boxGrow; // MOBEDGE: how much the box was made bigger, for HALO
#else
layout(location = 0) in vec2 texCoord;
#endif
layout(location = 0) out vec4 fragColor;

const int R_GUI = 1, R_HAND = 2, R_LOCKED = 3, R_HIT = 4, R_FILL = 5, R_PAST_HAND = 6, R_ROTATION = 7, R_OFFSCREEN = 8;

const int R_FLOW = 9, R_MEMORY = 10;
const float RIM_SKY = 9.0, RIM = 4.0; // how far a blurred rim reaches in front of the sky and of anything else, in pixels of 1080 down the screen
const float HALO = 12.0; // the same in mobparts.vsh

struct Warp {
    float err;      // without a match: how far off, in pixels, what stands in for it lands (0: not known)
    bool rim;     // near a mob, where its smoothed edge can have added to the colour
    vec3 color;
    float near;    // bigger = nearer, comparable between A and B
    int reason;
    bool hit;      // a real match for this pixel (not a fill, not off screen)
    vec3 still;    // this source's world at the output pixel, not warped
    float smear;   // tainted: how much that shows (0 to 1), from how far it moved
    float rest;    // how much of still to show instead (0 to 1): next to the held item, hardly moved
    bool entity;   // the match is on a moving entity
    bool part;     // ...and on one of its model parts: moved with that part, in the pose of this frame
    bool flowed;   // optical flow moved the match (motion depth could not see)
    vec2 uv;       // where in the source it was found, before stepping past the held item (may be off screen)
    bool tainted;  // read from next to the held item, moved: a shader pack's blur of the item came along
    bool hasBg;    // hidden behind a near surface that moved over it: the background where that surface ends...
    bool bgOff;    // ...or that is off the screen
#ifndef INTERPOLATE
    vec2 bgAt;     // where that background is
#endif
    vec3 bg;       // ...and its colour (main() uses it when the other frame has nothing better)
};

bool isSky(float d) {
    return Params2.x > 0.5 ? d <= 1.0e-7 : d >= 1.0 - 1.0e-7;
}

float nearness(float d) {
    return Params2.x > 0.5 ? d : 1.0 - d;
}

// The view ray through an output pixel, mapped into a source frame. Two points on the ray, not
// one: view bobbing puts a small translation into the projection matrix.
// z is 0 when the direction is behind the source camera: not in that frame at all.
vec3 projectDirection(vec2 uvDst, mat4 srcViewProjRot) {
    vec2 ndc = uvDst * 2.0 - 1.0;
    vec4 a = DstInvViewProjRot * vec4(ndc, 1.0, 1.0);
    vec4 b = DstInvViewProjRot * vec4(ndc, 0.5, 1.0);
    vec3 dir = b.xyz / b.w - a.xyz / a.w;
    if (Params2.x < 0.5) dir = -dir; // without reversed Z, NDC z = 1 is the far end
    vec4 clip = srcViewProjRot * vec4(dir, 0.0);
    if (clip.w <= 1.0e-6) return vec3(-1.0, -1.0, 0.0);
    return vec3((clip.xy / clip.w) * 0.5 + 0.5, 1.0);
}

// A point (relative to the source camera) inside a moving entity's box moves with it as well:
// its root motion, and with entityRotation its body turning about its position (w of the motion,
// radians; 0 otherwise). With entityRotation, a point on one of its model's parts (a leg, the head)
// moves with that part instead: the game's own pose of it in both real frames.
// Set by entityMotion: the last point it moved was on a model part.
bool onPart = false;
// Whether a point is on the sides of a part's box as the model has it, without the padding (rows 0 to 2 of the part).
bool onSide(vec3 p, vec4 b0, vec4 b1, vec4 b2) {
    const float PAD = 0.02; // FrameGenerator.putParts, blocks
    vec4 p1 = vec4(p, 1.0);
    vec3 off = (abs(vec3(dot(b0, p1), dot(b1, p1), dot(b2, p1))) - 1.0) / vec3(length(b0.xyz), length(b1.xyz), length(b2.xyz)) + PAD;
    return abs(max(max(off.x, off.y), off.z)) < 0.003 + 0.0008 * length(p);
}

// Whether a point is in the box of something without parts (a dropped item; they come first in the list). things: only of
// what is no mob (0.25 there), and not one whose parts are not known.
bool inItemBox(vec3 p, bool fromB, bool things) {
    int n = int(fromB ? EntCount.y : EntCount.x);
    for (int i = 0; i < n; i++) {
        float parts = fromB ? EntB[i * 5 + 4].w : EntA[i * 5 + 4].w;
        if (parts > 0.5) return false;
        if (things && parts < 0.1) continue;
        if ((fromB ? EntB[i * 5 + 2].w : EntA[i * 5 + 2].w) > 3.0) continue; // a mob that stands still, a lyric line
        if (all(greaterThanEqual(p, fromB ? EntB[i * 5].xyz : EntA[i * 5].xyz)) && all(lessThanEqual(p, fromB ? EntB[i * 5 + 1].xyz : EntA[i * 5 + 1].xyz))) return true;
    }
    return false;
}

// Set by entityMotion: the point is in the box of a mob known to stand still, and on nothing that moves.
bool atRest = false;

// Set by a search for the spot it looks at: the held item is there, which is no mob. (Its depth is not the scenery's either, and
// it takes up so much of the screen that asking all mobs about it took longer than everything else here.)
bool onHeld = false;

vec3 entityMotion(vec3 p, bool fromB, float k) {
    onPart = atRest = false;
    if (onHeld) return vec3(0.0);
    int n = int(fromB ? EntCount.y : EntCount.x);
    int body = -1, whole = -1, best = -1;
    bool resting = false;
    float bestDepth = 1.0;
    vec4 p1 = vec4(p, 1.0);
    for (int i = 0; i < n; i++) {
        float kind = fromB ? EntB[i * 5 + 2].w : EntA[i * 5 + 2].w;
        if (kind > 5.0) continue; // a lyric line: GUI, see lyricAt
        vec3 lo = fromB ? EntB[i * 5].xyz : EntA[i * 5].xyz;
        vec3 hi = fromB ? EntB[i * 5 + 1].xyz : EntA[i * 5 + 1].xyz;
        if (any(lessThan(p, lo)) || any(greaterThan(p, hi))) continue;
        if (kind > 3.0) {
            resting = true;
            continue;
        }
        // The model part this point is on (a leg, the head...): it moves with that part, which swings
        // about its own joint. Where padded parts overlap (a leg at the hip, two mobs side by side), the one the
        // point is deepest in. Not on any part (between them, or a model drawn some other way): the whole
        // body's motion below.
        float pw = fromB ? EntB[i * 5 + 4].w : EntA[i * 5 + 4].w;
        if (pw < 0.5) {
            if (whole < 0) whole = i;
            continue;
        }
        if (body < 0) body = i;
#if !defined(MOBS) || defined(MOBMARKS)
        // (With the mobs' pixels marked, nobody asks this about one that is on a part.)
        int first = int(pw) / 256, count = int(pw) - first * 256;
        for (int pk = first; pk < first + count; pk++) {
            vec3 q = vec3(dot(partRow(fromB, pk, 0), p1), dot(partRow(fromB, pk, 1), p1), dot(partRow(fromB, pk, 2), p1));
            float depth = max(max(abs(q.x), abs(q.y)), abs(q.z));
            if (depth <= bestDepth) {
                best = pk;
                bestDepth = depth;
            }
        }
        if (bestDepth < 0.97) break; // well inside this mob: no need to ask the others
#endif
    }
    // Something without parts (a dropped item) that touches a leg is within the leg's padded box. What the leg itself drew
    // is on the leg's own sides, without that padding.
    if (best >= 0 && whole >= 0) {
        if (!onSide(p, partRow(fromB, best, 0), partRow(fromB, best, 1), partRow(fromB, best, 2))) best = -1;
    }
    if (best >= 0) {
        vec3 moved = vec3(dot(partRow(fromB, best, 3), p1), dot(partRow(fromB, best, 4), p1), dot(partRow(fromB, best, 5), p1));
        onPart = true;
        // k scales the step linearly here (only the flow check uses k != 1).
        return (moved - p) * k;
    }
    // On none of a mob's parts, but in the box of something without any (a dropped item next to it): that.
    if (whole >= 0) body = whole;
    if (body < 0) {
        atRest = resting;
        return vec3(0.0);
    }
    vec4 m = fromB ? EntB[body * 5 + 2] : EntA[body * 5 + 2];
    vec3 pivot = fromB ? EntB[body * 5 + 4].xyz : EntA[body * 5 + 4].xyz;
    vec2 r = p.xz - pivot.xz;
    // k scales the step (1: to the output frame; 1 / frac: the whole step to the other
    // frame), the angle as well as the translation (a turn is not linear in its angle).
    float c = cos(m.w * k), s = sin(m.w * k);
    vec2 turned = vec2(r.x * c - r.y * s, r.x * s + r.y * c);
    return m.xyz * k + vec3(turned.x - r.x, 0.0, turned.y - r.y);
}

// Whether an entity drew this source pixel: the depth there changed when entities were drawn
// (blocks next to an entity, inside its padded box, did not). Without that depth: the box only.
bool drawnByEntity(vec2 uv, float d, bool fromB) {
#ifdef INTERPOLATE
    if (fromB) {
        if (EntCount.w < 0.5) return true;
        return abs(depthAt(TerrainB, uv) - d) > 1.0e-7;
    }
#endif
    if (EntCount.z < 0.5) return true;
    return abs(depthAt(TerrainA, uv) - d) > 1.0e-7;
}

bool offscreen(vec2 uv);

#ifdef INTERPOLATE
// Motion the depth warp cannot see (limbs, particles, water, animated textures), from the hardware
// optical flow: where the flow says this source pixel is in the other frame, minus where depth
// (camera and entity root motion) puts it, as a uv offset over the whole step to the other frame.
// Zero where the forward and backward flows disagree (edges inside a 4x4 block, sky, smoke).
// Whether the flow block around uvSrc straddles a depth edge (a near object against what is behind
// it). The flow is one vector per 4x4 block, matched on the image: there it mixes the two motions and
// drags the edge. Depth already moves the edge right for terrain (only the camera moved it).
bool flowBlockOnDepthEdge(sampler2D depthTex, vec2 uvSrc) {
    vec2 o = 1.5 * 4.0 / FlowLimits.zw; // a block and a half of the measured image, in uv
    float c = nearness(depthAt(depthTex, uvSrc));
    float lo = c, hi = c;
    for (int i = 0; i < 4; i++) {
        vec2 dir = i == 0 ? vec2(o.x, 0.0) : i == 1 ? vec2(-o.x, 0.0) : i == 2 ? vec2(0.0, o.y) : vec2(0.0, -o.y);
        float n = nearness(depthAt(depthTex, clamp(uvSrc + dir, 0.0, 1.0)));
        lo = min(lo, n); hi = max(hi, n);
    }
    // nearness is about 1/distance: more than 1.25x apart in distance (sky: 0, always an edge).
    return hi > lo * 1.25;
}

vec2 flowResidual(sampler2D depthTex, vec2 uvSrc, vec3 pos, bool byEntity, bool fromB) {
#ifndef FLOWTEX
    // Without the flow textures (a draw reads at most 12 on the game's own OpenGL renderer).
    return vec2(0.0);
#else
    if (FlowParams.x < 0.5) return vec2(0.0);
    vec2 f = (fromB ? texture(FlowB, uvSrc).rg : texture(FlowA, uvSrc).rg) * FlowParams.zw;
    // Off the image the reverse lookup would read an edge texel instead: not verifiable.
    if (offscreen(uvSrc + f)) return vec2(0.0);
    vec2 back = (fromB ? texture(FlowA, uvSrc + f).rg : texture(FlowB, uvSrc + f).rg) * FlowParams.zw;
    // Disagreement in pixels of the measured image (FlowLimits.zw: its size).
    vec2 errPx = (f + back) * FlowLimits.zw;
    if (dot(errPx, errPx) > FlowParams.y) return vec2(0.0);
    // Entity root motion to the output frame covers a fraction of the step; over the whole step:
    float frac = fromB ? 1.0 - Mix.x : Mix.x;
    vec3 moved = byEntity ? pos + entityMotion(pos, fromB, 1.0 / max(frac, 1.0e-3)) : pos;
    vec4 clip = (fromB ? BToA : AToB) * vec4(moved, 1.0);
    if (clip.w <= 1.0e-6) return vec2(0.0);
    vec2 predicted = (clip.xy / clip.w) * 0.5 + 0.5;
    vec2 r = uvSrc + f - predicted;
    // Small residuals are measurement noise; very large ones, a wrong match.
    float px = length(r / Params2.zw);
    if (px < FlowLimits.x || px > FlowLimits.y) return vec2(0.0);
    // The other frame has the same surface right where the camera's move puts it, or something in front of that: it did not
    // move, only the light on it did. (The edge of the player's own shadow on a wall pulled the wall along.)
    if (!byEntity && !offscreen(predicted)) {
        float there = nearness(fromB ? depthAt(DepthA, predicted) : depthAt(DepthB, predicted)), should = clip.z / clip.w;
        if (there >= 0.98 * nearness(Params2.y > 0.5 ? should : should * 0.5 + 0.5)) return vec2(0.0);
    }
    // Last, as the dearest test (5 depth reads). Entities keep it at their edges: their limbs are
    // what the flow is for.
    if (!byEntity && flowBlockOnDepthEdge(depthTex, uvSrc)) return vec2(0.0);
    // The flow is one vector per 4x4 block, and a swinging leg or head is a few pixels wide: only some of
    // its pixels got a usable vector, so the limb came apart in generated frames (pieces at the old pose,
    // pieces moved, background pulled in). With "Follow mobs turning" on, the pixels a moving mob drew
    // move with its body only (not what is around it in its padded box: water, particles keep their flow):
    // the limb keeps its pose from the nearer real frame, in one piece. Nor those of a mob that stands still: the
    // small errors of its flow left holes in it, with the sky or the ground showing through.
    if (Mix.y > 0.5 && byEntity && (any(notEqual(entityMotion(pos, fromB, 1.0), vec3(0.0))) || atRest || onPart)) return vec2(0.0);
    return r;
#endif
}
#endif

// Set by landingSpot: what moved the pixel, besides the camera.
bool byMotion = false, byPart = false, byFlow = false; // an entity's own motion, one of its parts, optical flow

// Whether an entity drew the pixel a search would start from.
bool seedOn(sampler2D depthTex, vec2 uv, bool fromB) {
    uv = clamp(uv, 0.0, 1.0);
    return drawnByEntity(uv, depthAt(depthTex, uv), fromB);
}

// Where a source pixel lands in the output. z is 0 when it lands behind the output camera (or the
// depth unprojects to nothing): never a match.
vec3 landingSpot(sampler2D depthTex, vec2 uvSrc, float depth, bool byEntity, mat4 invViewProj, mat4 dstViewProj, bool fromB) {
    float ndcZ = Params2.y > 0.5 ? depth : depth * 2.0 - 1.0;
    vec4 p = invViewProj * vec4(uvSrc * 2.0 - 1.0, ndcZ, 1.0);
    if (abs(p.w) < 1.0e-12) return vec3(-1.0, -1.0, 0.0);
    vec3 pos = p.xyz / p.w;
    byMotion = byPart = byFlow = false;
#ifdef INTERPOLATE
    vec2 residual = flowResidual(depthTex, uvSrc, pos, byEntity, fromB);
    byFlow = residual != vec2(0.0);
#endif
    if (byEntity) {
        vec3 motion = entityMotion(pos, fromB, 1.0);
        byMotion = any(notEqual(motion, vec3(0.0)));
        byPart = byMotion && onPart;
        pos += motion;
    }
    vec4 clip = dstViewProj * vec4(pos, 1.0);
    if (clip.w <= 1.0e-6) return vec3(-1.0, -1.0, 0.0);
    vec2 landed = (clip.xy / clip.w) * 0.5 + 0.5;
#ifdef INTERPOLATE
    landed += residual * (fromB ? 1.0 - Mix.x : Mix.x);
#endif
    return vec3(landed, 1.0);
}

#ifdef MOBS
float terrainDepth(vec2 uv, bool fromB) {
#ifdef INTERPOLATE
    if (fromB) return depthAt(TerrainB, uv);
#endif
    return depthAt(TerrainA, uv);
}

#endif

#if defined(MOBS) || defined(DRAWN)
// Which part of a mob drew a source pixel, as MOBMARKS found it: counted from 1, around at 120. 0: none.
int partAt(vec2 uv, bool fromB) {
    // (The mask can have more pixels than the depth it was made from: the one in the middle of this depth's.)
#ifdef INTERPOLATE
    vec2 size = vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    uv = (floor(uv * size) + 0.5) / size;
    float m = fromB ? textureLod(MaskB, uv, 0.0).r : textureLod(MaskA, uv, 0.0).r;
#else
    vec2 size = vec2(textureSize(DepthA, 0));
    float m = textureLod(MaskA, (floor(uv * size) + 0.5) / size, 0.0).r;
#endif
    int n = int(m * 255.0 + 0.5);
    return n == 255 ? 0 : n > 128 ? n - 128 : n;
}

#endif

#ifdef MOBS
bool mobAt(vec2 uv, bool fromB) {
    // (Marks are 1 to 120, and 129 to 248 on the held item: 0 and 255 are the mask's own.)
#ifdef INTERPOLATE
    vec2 size = vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    uv = (floor(uv * size) + 0.5) / size;
    float m = fromB ? textureLod(MaskB, uv, 0.0).r : textureLod(MaskA, uv, 0.0).r;
#else
    vec2 size = vec2(textureSize(DepthA, 0));
    float m = textureLod(MaskA, (floor(uv * size) + 0.5) / size, 0.0).r;
#endif
    return m > 0.002 && m < 0.998;
}

// Whether this source pixel is on a mob that is drawn anew (MOB): the rest of the picture is built without it, from
// what is behind it.
bool onMob(vec2 uv, float d, bool fromB) {
    return !isSky(d) && drawnByEntity(uv, d, fromB) && mobAt(uv, fromB);
}
#endif

#ifdef KNOWNBITS
// Whether a particle that is drawn by itself (BITS) is there in the source, or its smoothed edge.
bool bitAt(vec2 uv, bool fromB) {
    vec2 size = vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    uv = (floor(uv * size) + 0.5) / size;
    int n = int((fromB ? textureLod(MaskB, uv, 0.0).r : textureLod(MaskA, uv, 0.0).r) * 255.0 + 0.5);
#ifndef LAYER
    if (n == 123 || n == 251) return true; // (under the blocks: those are whole there)
#endif
    return n == 124 || n == 252;
}
#endif

// Held item, from the mask built once per real frame (lockmask.fsh).
// Whether the held item itself is at that spot of a source.
bool heldAt(sampler2D mask, vec2 uv, vec4 flags) {
    vec4 m = texture(mask, uv);
    return (flags.x > 0.5 && m.r > 0.5) || (flags.y > 0.5 && m.a > 0.5);
}

bool nearLocked(sampler2D mask, vec2 uv, vec4 flags) {
    return flags.y > 0.5 && texture(mask, uv).g > 0.5;
}

// Whether reading uv for output pixel uvDst would carry a shader pack's smear of the held item (mask b)
// somewhere else. Unmoved, it shows as in the real frame.
bool taintedAt(sampler2D mask, vec2 uv, vec2 uvDst, vec4 flags) {
    return flags.y > 0.5 && texture(mask, uv).b > 0.5 && length((uv - uvDst) / Params2.zw) > 1.5;
}

// A shader pack's darkening towards the screen edges (measured: EdgeDarkening) stays where it is on the screen
// when a pixel moves: taken off for where it was read, put back for where it is shown.
vec3 moveDarkening(vec3 c, vec2 from, vec2 to) {
    if (Mix.z <= 0.0 || from == to) return c;
    vec2 a = from - 0.5, b = to - 0.5;
    float qa = min(Mix.z * dot(a, a), 0.95), qb = min(Mix.z * dot(b, b), 0.95);
    if (Mix.w < 0.5) return c * ((1.0 - qb) / (1.0 - qa));
    // It darkens by 1 - q * (1 - x), x: the brightness before it (EdgeDarkening.undarkened).
    float l = dot(c, vec3(0.299, 0.587, 0.114));
    if (l <= 1.0e-5 || l >= 1.0) return c;
    float x = qa < 1.0e-4 ? l : (qa - 1.0 + sqrt((1.0 - qa) * (1.0 - qa) + 4.0 * qa * l)) / (2.0 * qa);
    return c * ((1.0 - qb * (1.0 - x)) / (1.0 - qa * (1.0 - x)));
}

bool offscreen(vec2 uv) {
    return any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)));
}

#ifndef FIRST
float sourceDepth(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return depthAt(DepthB, uv);
#endif
    return depthAt(DepthA, uv);
}

vec3 flatSlope; // the surface that meetFlat last came by: 1 / depth by x, by y, and in the middle of the screen. None: 0

// Where the line of sight of an output pixel meets a surface of a source, taken as flat, from a spot on that surface.
// A surface close to the camera moves by a lot more or less from one pixel to the next, and stepping by how far off it landed
// went back and forth past the right spot, or ended behind the camera: holes in a post right beside it, and strips and patches
// of the wrong place in a wall. 1 / depth changes evenly across the picture on a flat surface, so this is right in one step.
bool meetFlat(vec2 uvDst, vec2 start, bool fromB, out vec2 at, out float near) {
    flatSlope = vec3(0.0);
#ifdef INTERPOLATE
    mat4 invViewProj = fromB ? BInvViewProj : AInvViewProj, viewProjRot = fromB ? BViewProjRot : AViewProjRot;
    vec4 moved = fromB ? BDstViewProj[3] : ADstViewProj[3];
#else
    mat4 invViewProj = AInvViewProj, viewProjRot = AViewProjRot;
    vec4 moved = ADstViewProj[3];
#endif
    vec2 px = 1.0 / vec2(textureSize(DepthA, 0)), uv = start, ndc = uvDst * 2.0 - 1.0;
    at = start;
    near = -1.0;
    // The line of sight in the source: at distance 1 / q it is at c1 + c0 * q (clip space).
    vec4 a = DstInvViewProjRot * vec4(ndc, 1.0, 1.0), b = DstInvViewProjRot * vec4(ndc, 0.5, 1.0), eye = DstInvViewProjRot * moved;
    vec3 front = Params2.x > 0.5 ? a.xyz / a.w : b.xyz / b.w, back = Params2.x > 0.5 ? b.xyz / b.w : a.xyz / a.w;
    vec4 c0 = viewProjRot * vec4(front - eye.xyz / eye.w, 1.0), c1 = viewProjRot * vec4(normalize(back - front), 0.0);
    for (int i = 0; i < 5; i++) {
        if (offscreen(uv)) return false;
        uv = (floor(uv / px) + 0.5) * px;
        float d = sourceDepth(fromB, uv);
        if (isSky(d) || drawnByEntity(uv, d, fromB)) return false;
        near = nearness(d);
        float here = (invViewProj * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w; // 1 / depth
        vec3 slope = vec3(0.0); // by x, by y, and in the middle of the screen
        for (int k = 0; k < 2; k++) {
            vec2 by = k == 0 ? vec2(4.0 * px.x, 0.0) : vec2(0.0, 4.0 * px.y);
            bool flatThere = false;
            for (int side = 0; side < 2 && !flatThere; side++) {
                if (side == 1) by = -by;
                if (offscreen(uv + by)) continue;
                float e = sourceDepth(fromB, uv + by);
                if (isSky(e) || abs(nearness(e) - near) > 0.1 * near) continue;
                slope[k] = ((invViewProj * vec4((uv + by) * 2.0 - 1.0, Params2.y > 0.5 ? e : e * 2.0 - 1.0, 1.0)).w - here) / (2.0 * (by.x + by.y));
                flatThere = true;
            }
            if (!flatThere) return false;
        }
        slope.z = here - dot(slope.xy, uv * 2.0 - 1.0);
        flatSlope = slope;
        float q = dot(slope, c1.xyw) / (1.0 - dot(slope, c0.xyw));
        vec4 c = c1 + c0 * q;
        if (!(q > 1.0e-5) || !(c.w > 1.0e-5)) return false; // behind the camera, or along the surface
        at = (c.xy / c.w) * 0.5 + 0.5;
        // (Within the pixel: this is it.)
        vec2 go = abs(at - uv) / px;
        if (max(go.x, go.y) < 1.0) {
            float e = sourceDepth(fromB, clamp(at, 0.0, 1.0));
            return !offscreen(at) && !isSky(e) && abs(nearness(e) - near) <= 0.1 * near;
        }
        uv = at;
    }
    return false;
}
#endif

// The world at uv, without the held item. World and NoHand differ only where the hand was, so
// NoHand is read only there: with render scale it is the low-resolution image from before the
// upscaler, and reading it everywhere made generated frames soft next to the upscaled real frames
// (fine textures such as water flickered between sharp and soft: shaking).
// Catmull-Rom (5 bilinear reads). Reading between the pixels of the small image with bilinear
// filtering blurred it, and the upscaler then enlarged that blur: generated frames came out softer
// than the real ones, and distant detail flickered between sharp and soft.
vec3 catmullRom(sampler2D tex, vec2 uv) {
    vec2 size = vec2(textureSize(tex, 0));
    vec2 pos = uv * size;
    vec2 c = floor(pos - 0.5) + 0.5;
    vec2 f = pos - c;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 t0 = (c - 1.0) / size, t3 = (c + 2.0) / size, t12 = (c + w2 / w12) / size;
    vec3 r = texture(tex, vec2(t12.x, t0.y)).rgb * w12.x * w0.y
           + texture(tex, vec2(t0.x, t12.y)).rgb * w0.x * w12.y
           + texture(tex, t12).rgb * w12.x * w12.y
           + texture(tex, vec2(t3.x, t12.y)).rgb * w3.x * w12.y
           + texture(tex, vec2(t12.x, t3.y)).rgb * w12.x * w3.y;
    float n = w12.x * w0.y + w0.x * w12.y + w12.x * w12.y + w3.x * w12.y + w12.x * w3.y;
    return max(r / n, vec3(0.0));
}

// The world at a clean spot, plainly filtered: it is only averaged.
vec3 plainWorld(bool fromB, vec2 uv) {
#if defined(LAYERS) && (defined(MOBEDGE) || defined(BITS))
    return fromB ? textureLod(WorldB, uv, 0.0).rgb : textureLod(WorldA, uv, 0.0).rgb; // (drawn after the blocks)
#endif
#ifndef INTERPOLATE
#ifdef LAYERS
    return textureLod(NoHandA, uv, 0.0).rgb;
#endif
#ifdef LOWRES
    if (Out.y > 0.5) return textureLod(NoHandA, uv, 0.0).rgb;
#endif
    return textureLod(WorldA, uv, 0.0).rgb;
#else
#ifdef LAYERS
    return fromB ? textureLod(NoHandB, uv, 0.0).rgb : textureLod(NoHandA, uv, 0.0).rgb;
#endif
#ifdef LOWRES
    if (Out.y > 0.5) return fromB ? textureLod(NoHandB, uv, 0.0).rgb : textureLod(NoHandA, uv, 0.0).rgb;
#endif
    return fromB ? textureLod(WorldB, uv, 0.0).rgb : textureLod(WorldA, uv, 0.0).rgb;
#endif
}

vec3 sceneColor(sampler2D world, sampler2D noHand, sampler2D mask, vec2 uv, vec4 flags) {
#if defined(LAYERS) && (defined(MOBEDGE) || defined(BITS))
    return texture(world, uv).rgb; // (drawn after the blocks)
#endif
#ifdef LOWRES
    // At the render scale: the image the real frame was upscaled from (NoHand, before the upscaler
    // and without the held item, which the full-resolution pass puts back), so the generated frame
    // goes through the same upscale. Sampling the upscaled World here and upscaling it again made
    // distant detail differ from the real frames: flicker. (Not with Temporal, Out.y = 0: its
    // low-resolution image is jittered.)
    if (Out.y > 0.5) return catmullRom(noHand, uv);
#endif
#ifdef LAYERS
    // The world behind translucent blocks, already without the held item (splitlayers.fsh). The blocks are
    // laid over it afterwards (LAYER).
    return texture(noHand, uv).rgb;
#endif
    bool behindHand = false;
    if (flags.x > 0.5 && texture(mask, uv).g > 0.1) { // (0.25 and up within 2 px of the hand, see lockmask.fsh)
        // Within a pixel of the hand too (the whole 3x3 around uv): a filtered World read there
        // would pick up its edge. Two pixels with the Catmull-Rom read below (Out.z), which
        // reaches that far.
        vec2 px = Params2.zw;
        int reach = Out.z > 0.5 ? 2 : 1;
        for (int y = -reach; y <= reach && !behindHand; y++) {
            for (int x = -reach; x <= reach; x++) {
                if (texture(mask, uv + vec2(x, y) * px).r > 0.5) {
                    behindHand = true;
                    break;
                }
            }
        }
    }
    if (behindHand) return texture(noHand, uv).rgb;
    // The temporal upscaler's image (Out.z): sharp to the pixel, so a bilinear read between its
    // pixels came out softer than the real frames around it, and fine textures such as grass shook
    // between sharp and soft while moving.
    return Out.z > 0.5 ? catmullRom(world, uv) : texture(world, uv).rgb;
}

// How much of the world's colour a dark see-through part of the GUI leaves at the pixel being drawn (guidim.fsh); 1: all,
// there is none. The world moves under it like anywhere else, and is darkened at the end.
float dim = 1.0;

// A label or a line of lyrics is drawn at the pixel: it brings what lies under it along.
bool undimmed = false;

// How much of the world's colour the mask's pixel says is taken away. (0.52 of its blue: near the held item. The mask
// has 8 bits: that is stored as 133 of 255, and the rest of 0.52 looked like a faint darkening, so the GUI was left out there.)
float takenBy(vec4 m) {
    return (m.b > 0.5 ? m.b - 133.0 / 255.0 : m.b) / 0.45;
}

// Whether the GUI at the pixel only darkens the world, in this source (m: its mask there) and in the other: what
// only one of them has (a label passing, a box that comes or goes) stays part of that source's GUI. Between the two
// the darkening changes evenly, such as that of a vignette that pulses.
bool dims(vec4 m, vec2 uv, bool fromB) {
    float taken = takenBy(m);
    if (taken < 0.002) return false;
#ifdef INTERPOLATE
    vec4 n = fromB ? textureLod(MaskA, uv, 0.0) : textureLod(MaskB, uv, 0.0);
    float other = takenBy(n);
    // (Where a pulsing one begins, it can be too faint to see in one of the two.)
    if ((other < 0.002 && taken > 0.12) || abs(other - taken) > 0.3 || abs(m.a - 0.5) < 0.4 || abs(n.a - 0.5) < 0.4) return false;
    taken = mix(taken, max(other, 0.0), fromB ? 1.0 - Mix.x : Mix.x);
#endif
    if (!undimmed) dim = 1.0 - taken;
    return true;
}

#ifdef LINES
// Whether all the GUI does there in this source is darken the world: no text, and nothing that stays put either.
bool onlyDark(vec2 uv, bool fromB) {
#ifdef INTERPOLATE
    return takenBy(fromB ? textureLod(MaskB, uv, 0.0) : textureLod(MaskA, uv, 0.0)) > 0.002;
#else
    return takenBy(textureLod(MaskA, uv, 0.0)) > 0.002;
#endif
}
#endif

// Kangetsu Lyrics draws its lyrics in the world as GUI (over the finished frame, at the place in the
// world each line is). A generated frame takes the GUI from its source as it was, so the lines would
// only move on real frames. They are handled as a layer of their own instead: inside a line's
// rectangle in the output, where the source shows GUI at the line's old spot, the lyric is laid over
// the warped world (lyricFrom: where to read it). Inside the line's rectangle in the source and not
// taken by a line (vacated), the source's GUI is the old text: the warped world is shown there.
// Lines (Ent slot 2 w > 5): slot 3 the output rectangle, slot 4 the source rectangle, slot 0/1 w the
// screen motion.
bool guiIn(sampler2D finalTex, sampler2D world, vec2 uv) {
    vec3 diff = abs(texture(finalTex, uv).rgb - texture(world, uv).rgb);
    return max(diff.r, max(diff.g, diff.b)) > Params.x;
}

// HUD that stays put (hotbar, minimap, Kangetsu's own lyric bar): GUI at this spot in both real
// frames. Lyric lines move, so they are never moved over it, it is never cleared as an old line, and
// it is never moved as a line.
// The crosshair's own colour changes with what is behind it: it was moved along with a text or a label at it.
bool inCrosshair(vec2 uv) {
    vec2 mid = abs(uv - 0.5) / Params2.zw * Params2.w * 1080.0;
    return min(mid.x, mid.y) < 3.0 && max(mid.x, mid.y) < 36.0;
}

bool staticHud(vec2 uv, bool strict) {
#ifdef INTERPOLATE
    if (!guiIn(FinalA, WorldA, uv) || !guiIn(FinalB, WorldB, uv)) return false;
    if (inCrosshair(uv)) return true;
    // strict: GUI in both is enough (a label that moved farther than its own size never covers its own
    // old spot, and a translucent HUD panel changes colour with the world behind it).
    if (strict) return true;
#ifdef LINES
    // (Under a vignette everything is GUI in both, and over the sky the same colour: text there was left out.)
    if (onlyDark(uv, false) && onlyDark(uv, true)) return false;
#endif
    // ...and the same there: a lyric that hardly moved also covers this spot in both, in another colour.
    vec3 d = abs(texture(FinalA, uv).rgb - texture(FinalB, uv).rgb);
    return max(d.r, max(d.g, d.b)) < 0.02;
#else
    return true; // (no lines without a next frame)
#endif
}

#if defined(INTERPOLATE) && (defined(AUTOHUD) || defined(LABELMARKS))
vec2 snapPx(vec2 uv) {
    vec2 size = 1.0 / Params2.zw;
    return (floor(uv * size) + 0.5) / size;
}
#endif

#ifdef LABELMARKS
// EXPERIMENT (autoHudMotion): world-anchored HUD from any mod, found from the two real GUI layers alone.
// The GUI layer of a frame is what the final image adds to the world (final - world). A label fixed to a
// place in the world moves on screen like the far world does (a rotation: no depth needed), so the same
// view direction is looked up in A and in B: where the GUI there matches, and does not match at the same
// screen spot (static HUD), it moves with the camera.
// This only depends on the two real frames, and is a lot of code: it is done once for the two, in a pass of its
// own that marks the label pixels of each (LABELMARKS), not in every pass of every generated frame (it doubled their
// cost, for every pixel, even where it was never reached).
vec3 guiLayerA(vec2 uv) { return texture(FinalA, uv).rgb - texture(WorldA, uv).rgb; }
vec3 guiLayerB(vec2 uv) { return texture(FinalB, uv).rgb - texture(WorldB, uv).rgb; }

// Mean absolute difference between the GUI layer of A around uvA and of B around uvB, and how much GUI
// there is around uvA (e: its mean strength).
float guiPatchDiff(vec2 uvA, vec2 uvB, out float e) {
    float sum = 0.0;
    e = 0.0;
    for (int y = -2; y <= 2; y++) {
        for (int x = -2; x <= 2; x++) {
            vec2 o = vec2(x, y) * 2.0 * Params2.zw;
            vec3 ga = guiLayerA(uvA + o);
            vec3 d = abs(ga - guiLayerB(uvB + o));
            sum += d.r + d.g + d.b;
            e += abs(ga.r) + abs(ga.g) + abs(ga.b);
        }
    }
    e /= 75.0;
    return sum / 75.0;
}

// How far B - A at the same spot is from a share of the world's change there (0 = HUD that stays put).
float staticResidual(vec2 uv) {
    // (Two passes over the patch rather than arrays of its samples: local arrays this size made the
    // whole shader slow on some OpenGL drivers, for every pixel, whether this ran or not.)
    float sfw = 0.0, sww = 0.0;
    for (int y = -2; y <= 2; y++) {
        for (int x = -2; x <= 2; x++) {
            vec2 o = vec2(x, y) * 2.0 * Params2.zw;
            vec3 dF = texture(FinalB, uv + o).rgb - texture(FinalA, uv + o).rgb;
            vec3 dW = texture(WorldB, uv + o).rgb - texture(WorldA, uv + o).rgb;
            sfw += dot(dF, dW);
            sww += dot(dW, dW);
        }
    }
    float k = sww > 1.0e-6 ? clamp(sfw / sww, 0.0, 1.0) : 0.0;
    float r = 0.0;
    for (int y = -2; y <= 2; y++) {
        for (int x = -2; x <= 2; x++) {
            vec2 o = vec2(x, y) * 2.0 * Params2.zw;
            vec3 dF = texture(FinalB, uv + o).rgb - texture(FinalA, uv + o).rgb;
            vec3 dW = texture(WorldB, uv + o).rgb - texture(WorldA, uv + o).rgb;
            vec3 d = abs(dF - k * dW);
            r += d.r + d.g + d.b;
        }
    }
    return r / 75.0;
}

// HUD that stays put but fades or changes strength between the two frames (a message fading in or out,
// a hovered slot): B's GUI layer is a share of A's at the same spot. Moved text leaves nothing (share 0).
bool fadingHud(vec2 uv) {
    float sab = 0.0, saa = 0.0;
    for (int y = -2; y <= 2; y++) {
        for (int x = -2; x <= 2; x++) {
            vec2 o = vec2(x, y) * 2.0 * Params2.zw;
            vec3 gA = guiLayerA(uv + o);
            vec3 gB = guiLayerB(uv + o);
            sab += dot(gA, gB);
            saa += dot(gA, gA);
        }
    }
    float c = saa > 1.0e-6 ? clamp(sab / saa, 0.0, 2.0) : 0.0;
    if (c < 0.25) return false;
    float r = 0.0;
    for (int y = -2; y <= 2; y++) {
        for (int x = -2; x <= 2; x++) {
            vec2 o = vec2(x, y) * 2.0 * Params2.zw;
            vec3 d = abs(guiLayerB(uv + o) - c * guiLayerA(uv + o));
            r += d.r + d.g + d.b;
        }
    }
    return r / 75.0 < 0.05;
}

// The cheap first look at HUD that stays put (one pixel): the same in both frames, or B - A at this spot
// is a share (0 to 1) of what the world changed there (a translucent panel). Most HUD ends here.
bool quickStatic(vec2 uv) {
    vec3 dF = texture(FinalB, uv).rgb - texture(FinalA, uv).rgb;
    if (max(abs(dF.r), max(abs(dF.g), abs(dF.b))) < 0.02) return true;
    vec3 dW = texture(WorldB, uv).rgb - texture(WorldA, uv).rgb;
    float k = clamp(dot(dF, dW) / max(dot(dW, dW), 1.0e-6), 0.0, 1.0);
    vec3 r = abs(dF - k * dW);
    return max(r.r, max(r.g, r.b)) < 0.02;
}

// Text and icons, not the faint GUI that follows the screen (vignette, a tinted panel).
bool strongGui(sampler2D finalTex, sampler2D world, vec2 uv) {
    vec3 diff = abs(texture(finalTex, uv).rgb - texture(world, uv).rgb);
    return max(diff.r, max(diff.g, diff.b)) > 0.15;
}

// Does the GUI at A's uvA turn up at uvB in B, and not at uvA in B (HUD that stays put)?
bool movesWithWorld(vec2 uvA, vec2 uvB) {
    vec2 size = 1.0 / Params2.zw;
    if (any(lessThan(min(uvA, uvB), vec2(0.0))) || any(greaterThan(max(uvA, uvB), vec2(1.0)))) return false;
    if (length((uvA - uvB) * size) < 2.0) return false; // (the camera hardly moved: nothing to tell apart)
    if (!strongGui(FinalA, WorldA, uvA) || !strongGui(FinalB, WorldB, uvB)) return false;
    if (quickStatic(uvA)) return false;
    float e;
    float h = guiPatchDiff(uvA, uvB, e);
    if (e < 0.04 || h > 0.3 * e) return false; // (a poor match: other HUD, or text that changed)
    // HUD that stays put, even translucent: B minus A at the same spot is then a share (0 to 1) of what
    // the world changed there (final = world * (1 - alpha) + colour * alpha). Text that moved leaves
    // something else behind. (The GUI layer itself carries the world's texture through a translucent panel,
    // so it matches along the world's own motion: comparing it is not enough.)
    if (staticResidual(uvA) < 0.05 || fadingHud(uvA)) return false;
    float e2;
    // A sharp match: moving the patch a little in either direction must clearly make it worse. A flat
    // panel (matches anywhere along itself) or the straight edge of one (anywhere along the edge) is
    // HUD that follows the screen.
    // Both ways, and farther out too: lines of text repeat (a chat's rows, a word's letters), so a shift by
    // one row or one letter must not match as well.
    for (int k = 0; k < 6; k++) {
        float dx = k == 0 ? 6.0 : k == 1 ? -6.0 : k == 2 ? 12.0 : k == 3 ? -12.0 : 0.0;
        float dy = k == 4 ? 9.0 : k == 5 ? -9.0 : 0.0;
        if (guiPatchDiff(uvA, uvB + vec2(dx * Params2.z, dy * Params2.w), e2) < 2.0 * h) return false;
    }
    return true;
}

// Where an A / B pixel's view direction is in the other frame (rotation only, like projectDirection).
vec2 mapDir(vec2 uv, mat4 srcInvViewProj, mat4 otherViewProjRot, out bool ok) {
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 a = srcInvViewProj * vec4(ndc, 1.0, 1.0);
    vec4 b = srcInvViewProj * vec4(ndc, 0.5, 1.0);
    vec3 dir = b.xyz / b.w - a.xyz / a.w;
    if (Params2.x < 0.5) dir = -dir;
    vec4 clip = otherViewProjRot * vec4(dir, 0.0);
    ok = clip.w > 1.0e-6;
    return ok ? (clip.xy / clip.w) * 0.5 + 0.5 : vec2(-1.0);
}
#endif

#if defined(INTERPOLATE) && defined(AUTOHUD)
// Whether a source's pixel is on a label, as LABELMARKS found it: a quarter off the mask's own 0 or 1.
bool labelMarked(vec2 uv, bool fromB) {
    float a = fromB ? textureLod(MaskB, uv, 0.0).a : textureLod(MaskA, uv, 0.0).a;
    return abs(a - 0.5) < 0.4;
}

// Output pixel uvDst: the label pixel it shows (from) in this source, or the old spot of a label (vacated).
bool autoHudAt(vec2 uvDst, bool fromB, out vec2 from, out bool vacated) {
    vacated = false;
    from = uvDst;
    vec3 s = fromB ? projectDirection(uvDst, BViewProjRot) : projectDirection(uvDst, AViewProjRot);
    if (s.z > 0.5 && s.x >= 0.0 && s.y >= 0.0 && s.x <= 1.0 && s.y <= 1.0) {
        vec2 at = snapPx(s.xy);
        if (labelMarked(at, fromB)) {
            from = at;
            return true;
        }
    }
    vacated = labelMarked(snapPx(uvDst), fromB);
    return false;
}
#endif

#ifdef INTERPOLATE
// Whether an output pixel is inside the source's rotating minimap box (see minimapUv).
bool inMinimap(vec2 uvDst, bool fromB) {
    vec4 m = fromB ? MapB : MapA;
    if (m.w < 0.5) return false;
    vec2 d = uvDst / Params2.zw - m.xy;
    return abs(d.x) <= m.z && abs(d.y) <= m.z;
}
#endif

bool lyricAt(vec2 uvDst, sampler2D finalTex, sampler2D world, bool fromB, out vec2 lyricFrom, out bool vacated) {
    vacated = false;
    lyricFrom = uvDst;
#ifdef LINES
    int n = int(fromB ? EntCount.y : EntCount.x);
    // Lines come last in the list (captureEntities): none without one in the last place. The common
    // case (no Kangetsu, or no lyrics shown) ends here, before any texture read.
    bool noLines = n == 0 || (fromB ? EntB[(n - 1) * 5 + 2].w : EntA[(n - 1) * 5 + 2].w) < 5.0;
    if (noLines) {
#else
    {
#endif
#if defined(INTERPOLATE) && defined(AUTOHUD)
        // Not inside Xaero's turned minimap: that picture is turned in place by minimapUv, not moved like a label.
        return Out.w > 0.5 && !inMinimap(uvDst, fromB) && autoHudAt(uvDst, fromB, lyricFrom, vacated);
#else
        return false;
#endif
    }
#ifdef LINES
    if (inCrosshair(uvDst) && staticHud(uvDst, false)) return false;
    for (int e = 0; e < n; e++) {
        float kind = fromB ? EntB[e * 5 + 2].w : EntA[e * 5 + 2].w;
        if (kind < 5.0) continue;
        // A waypoint label is kind 11 (a lyric line 10).
        vec4 rect = fromB ? EntB[e * 5 + 3] : EntA[e * 5 + 3];
        vec4 srcRect = fromB ? EntB[e * 5 + 4] : EntA[e * 5 + 4];
        // A line right next to the camera covers much of the screen: left as it is.
        if ((rect.z - rect.x) * (rect.w - rect.y) > 0.25 || (srcRect.z - srcRect.x) * (srcRect.w - srcRect.y) > 0.25) continue;
        bool inDst = uvDst.x >= rect.x && uvDst.y >= rect.y && uvDst.x <= rect.z && uvDst.y <= rect.w;
        bool inSrc = uvDst.x >= srcRect.x && uvDst.y >= srcRect.y && uvDst.x <= srcRect.z && uvDst.y <= srcRect.w;
        if (!inDst && !inSrc) continue;
        // A label that moves farther than its own size does not cover its own old spot: any HUD there is
        // other HUD, whatever its colour.
        // A waypoint label's rectangles are exactly its own pixels (from Xaero's draw): no HUD test needed.
        bool label = kind > 10.5;
        // Texture reads only inside a line's rectangles: HUD that stays put is never touched. It only
        // skips this record, so a later one is still tried.
        if (!label && staticHud(uvDst, false)) continue;
        if (inDst) {
            // Around the line's anchor (its centre): where it is in the output and in the source (the
            // output's minus the screen motion), scaled by how much larger its box is in the source.
            // The anchor, not the box's rectangle: the box has depth, and its rectangle's middle shifts
            // differently from the text's own during a strafe.
            vec3 lo = fromB ? EntB[e * 5].xyz : EntA[e * 5].xyz;
            vec3 hi = fromB ? EntB[e * 5 + 1].xyz : EntA[e * 5 + 1].xyz;
            vec3 mv = fromB ? EntB[e * 5 + 2].xyz : EntA[e * 5 + 2].xyz;
            vec4 anchor = (fromB ? BDstViewProj : ADstViewProj) * vec4((lo + hi) * 0.5 + mv, 1.0);
            vec2 dstAnchor = anchor.w > 1.0e-4 ? anchor.xy / anchor.w * 0.5 + 0.5 : (rect.xy + rect.zw) * 0.5;
            vec2 motion = vec2(fromB ? EntB[e * 5].w : EntA[e * 5].w, fromB ? EntB[e * 5 + 1].w : EntA[e * 5 + 1].w);
            vec2 scale = (srcRect.zw - srcRect.xy) / max(rect.zw - rect.xy, vec2(1.0e-6));
            // A waypoint label that hardly changed distance keeps its pixels exactly: a scale a hair off 1
            // (the two projections differ slightly) re-samples the label on a grid and breaks it into squares.
            if (kind > 10.5 && abs(scale.x - 1.0) < 0.04 && abs(scale.y - 1.0) < 0.04) scale = vec2(1.0);
            vec2 from = dstAnchor - motion + (uvDst - dstAnchor) * scale;
            // On a pixel's centre, as the GUI test reads it: between pixels the world and the final
            // image (other resolutions, other filtering) differ on every detailed texture.
            vec2 size = 1.0 / Params2.zw;
            from = (floor(from * size) + 0.5) / size;
            // Off the source frame (a line coming in from the screen's edge): nothing was captured
            // there, and clamping would smear the edge pixels into a stripe of text.
            bool offSource = from.x < 0.0 || from.y < 0.0 || from.x > 1.0 || from.y > 1.0;
            bool own = !offSource && guiIn(finalTex, world, from)
                    && (label ? !(inCrosshair(from) && staticHud(from, false)) : !onlyDark(from, fromB) && !staticHud(from, false));
#ifdef INTERPOLATE
            // (Xaero's turning minimap is not the same in both either.)
            if (!label && inMinimap(from, fromB)) own = false;
#endif
            // A waypoint label inside the line's box (they come after the lines) moves by itself: taken along with the
            // line as well, it was drawn twice.
            for (int k = n - 1; own && !label && k > e; k--) {
                if ((fromB ? EntB[k * 5 + 2].w : EntA[k * 5 + 2].w) < 10.5) break;
                vec4 q = fromB ? EntB[k * 5 + 4] : EntA[k * 5 + 4];
                own = from.x < q.x || from.y < q.y || from.x > q.z || from.y > q.w;
            }
            if (own) {
                lyricFrom = from;
                return true;
            }
        }
#ifdef INTERPOLATE
        if (!label && inMinimap(uvDst, fromB)) continue;
#endif
        if (inSrc) vacated = true;
    }
    return false;
#endif
}

// The lyric laid over the warped world c: what the GUI added at its old spot, added to the world here
// (faint glow and backdrops tint the right background), and the source's own pixel where the text is
// solid (an added difference would carry the old background's colour into it).
// Keeps a colour result in range: 0 to 1 for a normal (SDR) target, as before; with a float (HDR)
// target only negatives are cut, so bright values above 1 survive. HDR is set from the target format.
vec3 colourClamp(vec3 x) {
#ifdef HDR
    return max(x, 0.0);
#else
    return clamp(x, 0.0, 1.0);
#endif
}

vec3 overLyric(vec3 c, vec2 from, sampler2D finalTex, sampler2D world) {
    vec3 f = texture(finalTex, from).rgb;
    vec3 d = f - texture(world, from).rgb;
    float k = smoothstep(0.15, 0.45, max(abs(d.r), max(abs(d.g), abs(d.b))));
    return mix(colourClamp(c + d), f, k);
}

// Where to read the GUI image for output pixel uvDst: inside the minimap, turned with the camera.
vec2 minimapUv(vec2 uvDst, bool fromB) {
    vec4 m = fromB ? MapB : MapA;
    if (m.w < 0.5) return uvDst;
    vec4 m2 = fromB ? MapB2 : MapA2;
    vec2 size = 1.0 / Params2.zw;
    vec2 d = uvDst * size - m.xy;
    // A round map (m2.z) is turned inside its disc only, a square one inside its square.
    bool outside = m2.z > 0.5 ? dot(d, d) > m.z * m.z : (abs(d.x) > m.z || abs(d.y) > m.z);
    if (outside || dot(d, d) < m2.y * m2.y) return uvDst;
    float c = cos(m2.x), s = sin(m2.x);
    vec2 src = m.xy + vec2(d.x * c + d.y * s, -d.x * s + d.y * c);
    // Turned past the map's edge (its corners): there is no picture there. Mirror the picture back in
    // instead of reading the frame around it (or the unturned picture, which showed as a seam).
    vec2 q = src - m.xy;
    q = sign(q) * (m.z - abs(m.z - abs(q)));
    return (m.xy + q) / size;
}

// What this source shows at output pixel uvDst in the GUI (px), and where the world behind it is read (guiUv):
// the turned minimap picture inside the minimap's box. With the map's own picture (MAPLAYER), only the picture
// turns: where something else is drawn over the map (controller hints, other mods' widgets) it stays where it
// was drawn, and the map under it comes from the clean picture, not from what the real frame shows there.
void guiPixel(vec2 uvDst, bool fromB, sampler2D finalTex, out vec2 guiUv, out vec3 px) {
    guiUv = minimapUv(uvDst, fromB);
    px = texture(finalTex, guiUv).rgb;
#ifdef MAPLAYER
    if (guiUv != uvDst) {
        vec4 r = fromB ? LayerB : LayerA;
        if (r.z > 0.5) {
            vec2 size = 1.0 / Params2.zw;
            vec2 here = (uvDst * size - r.xy) / r.zw;
            vec2 turned = (guiUv * size - r.xy) / r.zw;
            if (all(greaterThanEqual(min(here, turned), vec2(0.0))) && all(lessThan(max(here, turned), vec2(1.0)))) {
#ifdef INTERPOLATE
                vec4 over = fromB ? textureLod(PicB, here, 0.0) : textureLod(PicA, here, 0.0);
                vec4 clean = fromB ? textureLod(PicB, turned, 0.0) : textureLod(PicA, turned, 0.0);
#else
                vec4 over = textureLod(PicA, here, 0.0);
                vec4 clean = textureLod(PicA, turned, 0.0);
#endif
                if (over.a > 0.97) {
                    guiUv = uvDst;
                    px = texture(finalTex, uvDst).rgb;
                } else {
                    // A dark see-through overlay stays where it is too, over the turned map.
                    px = clean.rgb * (1.0 - 2.0 * (over.a < 0.47 ? over.a : over.a - 0.5));
                }
            }
        }
    }
#endif
}

// How much brighter the world of a real frame has to be at this output pixel, for the light between the two: a shadow moves.
vec3 lightSoFar(vec2 uvDst, bool fromB) {
#if defined(LIGHT) && defined(INTERPOLATE)
    vec4 change = textureLod(Light, uvDst, 0.0);
    float much = max(abs(change.r), max(abs(change.g), abs(change.b)));
    if (much < 0.04) return vec3(1.0);
    return 1.0 + (exp(fromB ? -change.rgb : change.rgb) - 1.0) * smoothstep(0.04, 0.12, much) * (fromB ? 1.0 - change.a : change.a);
#else
    return vec3(1.0);
#endif
}

// The same for what is at that spot of the frame: the sky has no shadows on it.
vec3 lightChange(vec2 uvDst, bool fromB, vec2 at) {
#if defined(LIGHT) && defined(INTERPOLATE)
    vec3 much = lightSoFar(uvDst, fromB);
    if (much == vec3(1.0)) return much;
    at = clamp(at, 0.0, 1.0);
    return isSky(fromB ? depthAt(DepthB, at) : depthAt(DepthA, at)) ? vec3(1.0) : much;
#else
    return vec3(1.0);
#endif
}

// Set by main(): what is hidden need not be guessed, the other frame has it.
bool noGuess = false;

#if defined(LIGHT) && defined(INTERPOLATE)
vec3 lightBetween(bool fromB, vec2 at, vec2 uvDst, vec3 c);
#endif

Warp warp(vec2 uvDst, sampler2D world, sampler2D depthTex, sampler2D mask, sampler2D noHand, sampler2D finalTex,
          mat4 invViewProj, mat4 dstViewProj, mat4 viewProjRot, vec4 flags, bool fromB) {
    Warp w;
    w.near = -1.0;
    w.err = 0.0;
    w.rim = false;
    w.hit = true;
    w.entity = false;
    w.part = false;
    w.flowed = false;
    w.tainted = false;
    w.hasBg = w.bgOff = false;
    w.bg = vec3(0.0);
    w.uv = uvDst;

    // GUI / HUD: wherever the GUI changed the image, this source shows the GUI as it was.
    vec2 guiUv;
    vec3 finalPx;
    guiPixel(uvDst, fromB, finalTex, guiUv, finalPx);
    vec3 worldPx = texture(world, uvDst).rgb;
#ifdef LAYERS
    w.still = texture(noHand, uvDst).rgb;
#else
    w.still = worldPx;
#endif
    w.rest = 0.0;
    w.smear = 0.0;
    vec4 m = texture(mask, uvDst);
    bool lyric = false;
    vec2 lyricFrom = uvDst;
#ifndef LOWRES // (the full-resolution pass after it keeps the GUI)
    bool vacated;
    lyric = lyricAt(uvDst, finalTex, world, fromB, lyricFrom, vacated);
    if (lyric) {
        undimmed = true;
        dim = 1.0;
    }
#if defined(INTERPOLATE) && defined(LINES)
    // The old spot of a text: what darkens the world there is seen in the other frame.
    else if (vacated && !undimmed) dim = 1.0 - max(takenBy(fromB ? textureLod(MaskA, uvDst, 0.0) : textureLod(MaskB, uvDst, 0.0)), 0.0);
#endif
    // The GUI against the world behind it at the same spot (the minimap's turned one).
    vec3 diff = abs(finalPx - texture(world, guiUv).rgb);
    if (!lyric && !vacated && max(diff.r, max(diff.g, diff.b)) > Params.x && (guiUv != uvDst || !dims(m, uvDst, fromB))) {
        w.color = finalPx;
        w.reason = R_GUI;
        return w;
    }
#endif
    // Held item: it moves with the camera, so it is not reprojected.
    if ((flags.x > 0.5 && m.r > 0.5) || (flags.y > 0.5 && m.a > 0.5)) {
        w.color = worldPx;
#ifndef LOWRES
        // The lyrics are drawn over the held item as well.
        if (lyric) w.color = overLyric(worldPx, lyricFrom, finalTex, world);
#endif
        w.reason = flags.x > 0.5 ? R_HAND : R_LOCKED;
        return w;
    }

    vec3 skyDir = projectDirection(uvDst, viewProjRot);
    vec2 skyUv = skyDir.xy;
    // Behind the source camera there is no rotation answer: no seed from it, no sky sample, and a
    // pixel with no match falls back to the unwarped one. (Merely off screen is still searched.)
    bool skyBehind = skyDir.z < 0.5;
    vec2 uvSrc = skyBehind ? uvDst : skyUv;
    bool contested = false;
    vec2 pastAt = vec2(-1.0); // ...and the nearest spot clear of its smoothed edge
    bool plainSky = false; // that spot is sky: smooth, so the clear one just takes its place
    vec2 besideMob = vec2(0.0); // right next to a mob in this source: the way from it
    vec2 bgUv = vec2(-1.0); // where the background behind a near surface that moved over this spot is
    w.reason = R_ROTATION;
    if (flags.w > 0.5) {
        // Two searches: from the rotation-only answer and from "nothing moved". Every step is a
        // candidate. One that lands within a pixel is a real match, and of those the nearest is
        // visible. With no match this spot was hidden in this source: fill from the background.
        vec2 screen = Out.x / Params2.zw; // output pixels
        vec2 bestHit = skyUv;
        float bestHitNear = 0.0;
        bool haveHit = false;
        float minHitNear = 2.0, maxHitNear = -2.0;
        vec2 bestMiss = skyBehind ? uvDst : skyUv;
        float bestMissNear = 0.0;
        bool haveMiss = false;
        float bestMissErr = 0.0;
        vec2 firstMiss = vec2(0.0); // the way the first near surface that missed has to move to land here
        vec2 closest = vec2(-1.0); // the miss that came nearest to landing here
        float closestErr = 1.0e9, closestNear = 0.0;
        // Extra starting points: where a moving entity whose output rectangle covers this pixel
        // came from. Without them, an entity that moved farther than its own width is never found
        // (both other searches start on the background it left).
#ifdef MOBS
        uint seeds = 0u; // a bit an entity (an array of places took a tenth of the whole pass)
        int seedOf = -1;
#else
        vec2 seeds[8];
#endif
        int seedCount = 0;
        bool nearMob = false; // where a mob is in the output, or was in this source
        int ents = int(fromB ? EntCount.y : EntCount.x);
        for (int e = 0; e < ents && seedCount < 8; e++) {
            vec4 rect = fromB ? EntB[e * 5 + 3] : EntA[e * 5 + 3];
#ifdef MOBS
            vec2 motion = vec2(fromB ? EntB[e * 5].w : EntA[e * 5].w, fromB ? EntB[e * 5 + 1].w : EntA[e * 5 + 1].w);
            if (rect.z < rect.x) {
                // A mob that reaches past the camera has no rectangle: it can be anywhere.
                if ((fromB ? EntB[e * 5 + 4].w : EntA[e * 5 + 4].w) > 0.5) nearMob = true;
                continue;
            }
            vec2 past = max(rect.xy - uvDst, uvDst - rect.zw);
            // (Up close, the sides of a mob move by more than its middle.)
            if (any(greaterThan(past, abs(motion) * 1.5 + 0.25 * (rect.zw - rect.xy) + 8.0 * Params2.zw))) continue;
            if ((fromB ? EntB[e * 5 + 2].w : EntA[e * 5 + 2].w) > 5.0) continue; // a lyric line
            nearMob = true;
            if (max(past.x, past.y) > 0.0) continue;
#else
            if (uvDst.x < rect.x || uvDst.y < rect.y || uvDst.x > rect.z || uvDst.y > rect.w) continue;
            if ((fromB ? EntB[e * 5 + 2].w : EntA[e * 5 + 2].w) > 5.0) continue; // a lyric line
            vec2 motion = vec2(fromB ? EntB[e * 5].w : EntA[e * 5].w, fromB ? EntB[e * 5 + 1].w : EntA[e * 5 + 1].w);
#endif
#ifdef MOBS
            seeds |= 1u << uint(e);
            seedCount++;
#else
            seeds[seedCount++] = uvDst - motion;
#endif
#ifndef MOBS
            // A limb that swung away from the body: also from where each part whose moved rectangle covers
            // this pixel came from, when it moved differently from the body (by more than a pixel).
            float pw = fromB ? EntB[e * 5 + 4].w : EntA[e * 5 + 4].w;
            if (pw > 0.5) {
                int first = int(pw) / 256, count = int(pw) - first * 256;
                for (int pk = first; pk < first + count && seedCount < 8; pk++) {
                    vec4 pr = partRow(fromB, pk, 6);
                    if (uvDst.x < pr.x || uvDst.y < pr.y || uvDst.x > pr.z || uvDst.y > pr.w) continue;
                    vec2 pm = partRow(fromB, pk, 7).xy;
                    if (any(greaterThan(abs((pm - motion) / Params2.zw), vec2(1.0)))) seeds[seedCount++] = uvDst - pm;
                }
            }
#endif
        }
        // The last start: from something close to the camera that comes by here now. A thin post that moved by more than its
        // own width was missed by the others.
        int chains = 2 + seedCount, nearChain = -1;
#ifdef NEARTILES
        vec4 comesBy = texelFetch(Near, ivec2(vec2((min(uvDst.x, 0.99999) + (fromB ? 1.0 : 0.0)) * 0.5, uvDst.y) * vec2(textureSize(Near, 0))), 0);
        if (comesBy.z > 0.5) nearChain = chains++;
#endif
        for (int chain = skyBehind ? 1 : 0; chain < chains; chain++) {
#ifdef MOBS
            // (An entity's seed is of use on that entity, or while nothing was found.)
            vec2 uv = chain == 0 ? skyUv : uvDst;
#ifdef NEARTILES
            if (chain == nearChain) uv = uvDst + comesBy.xy;
            else
#endif
            if (chain > 1) {
                do seedOf++; while (seedOf < 31 && (seeds & (1u << uint(seedOf))) == 0u);
                uv = uvDst - vec2(fromB ? EntB[seedOf * 5].w : EntA[seedOf * 5].w, fromB ? EntB[seedOf * 5 + 1].w : EntA[seedOf * 5 + 1].w);
                if (haveHit && !seedOn(depthTex, uv, fromB)) continue;
            }
#else
            vec2 uv = chain == 0 ? skyUv : uvDst;
#ifdef NEARTILES
            if (chain == nearChain) uv = uvDst + comesBy.xy;
            else
#endif
            if (chain > 1) uv = seeds[chain - 2];
#endif
            for (int i = 0; i < 6; i++) {
                vec2 uvc = clamp(uv, 0.0, 1.0);
                float d = depthAt(depthTex, uvc);
#ifdef MOBS
                // Behind a mob: the search goes on over the ground there, but its colour is not in this source.
                float ground = terrainDepth(uvc, fromB);
                bool drawn = abs(ground - d) > 1.0e-7;
                bool mob = drawn && !isSky(d) && mobAt(uvc, fromB);
#ifdef KNOWNBITS
                // (The smoothed edge of a particle: the ground is there, with some of the particle's colour.)
                mob = mob || bitAt(uvc, fromB);
#endif
                if (mob) {
                    d = ground;
                    drawn = false;
                }
#else
                const bool mob = false;
                bool drawn = drawnByEntity(uvc, d, fromB);
#endif
                bool sky = isSky(d);
                onHeld = drawn && heldAt(mask, uvc, flags);
                vec3 spot = sky ? vec3(uvDst + (uvc - skyUv), 1.0) : landingSpot(depthTex, uvc, d, drawn, invViewProj, dstViewProj, fromB);
                onHeld = false;
                if (spot.z < 0.5) {
                    // Behind the output camera: this chain can't go on. (The surface itself can go on to where it is in view.)
#ifndef FIRST
                    if (!sky && !mob && !drawn && closest.x < 0.0) {
                        closest = uvc;
                        closestNear = nearness(d);
                    }
#endif
                    break;
                }
                vec2 landed = spot.xy;
                float errPx = length((landed - uvDst) * screen);
                float near = sky ? -1.0 : nearness(d);
                vec2 cand = sky ? skyUv : uvc;
                if (sky && skyBehind) break; // not a usable sample
                if (mob) {
                    // (No match, and nothing to fill from.)
                } else if (errPx < (chain == nearChain && haveHit ? 0.2 : 1.0)) {
                    // (Over something already found, only what really is there: near misses made thin things a pixel wider.)
                    // Matches at different depths: an edge, whatever order they were found in.
                    minHitNear = min(minHitNear, near);
                    maxHitNear = max(maxHitNear, near);
                    if (!haveHit || near > bestHitNear) {
                        bestHit = cand;
                        bestHitNear = near;
                        haveHit = true;
                        w.flowed = !sky && byFlow;
                        w.entity = !sky && byMotion;
                        w.part = !sky && byPart;
                    }
                } else if (!haveMiss || near < bestMissNear) {
                    if (!sky && firstMiss == vec2(0.0)) firstMiss = uvDst - landed;
                    bestMiss = cand;
                    bestMissNear = near;
                    haveMiss = true;
                    bestMissErr = errPx;
                }
#ifndef FIRST
                if (!sky && !mob && !drawn && errPx < closestErr) {
                    closest = uvc;
                    closestErr = errPx;
                    closestNear = near;
                }
#endif
                if (sky) break;
                // Converged: the next step would read (almost) the same spot again.
                if (errPx < 0.05) break;
                uv += uvDst - landed;
            }
        }
#ifndef FIRST
        // What was not found: to where the line of sight meets the surface that the search came by.
        // (Also when it did find something, but came by something much nearer: that hides what it found.)
        if (closest.x >= 0.0 && (!haveHit || (closestErr < 400.0 && closestNear > 1.3 * bestHitNear))) {
            vec2 at;
            float near;
            if (meetFlat(uvDst, closest, fromB, at, near)) {
                // (Right beside something nearer it has some of that one's smoothed edge: the other frame may have it clean.)
                bool beside = false;
                for (int k = 0; k < 4 && !beside; k++) {
                    float turn = 1.5708 * float(k), n = depthAt(depthTex, clamp(at + vec2(cos(turn), sin(turn)) * 4.0 / vec2(textureSize(depthTex, 0)), 0.0, 1.0));
                    beside = !isSky(n) && nearness(n) > near * 1.25;
                }
                if (!beside) {
                    haveHit = true;
                    bestHit = at;
                    bestHitNear = minHitNear = maxHitNear = near;
                    w.flowed = w.entity = w.part = false;
                }
            }
        }
#endif
        uvSrc = haveHit ? bestHit : bestMiss;
        w.near = haveHit ? bestHitNear : bestMissNear;
        w.err = haveHit ? 0.0 : bestMissErr;
#ifdef MOBS
        // Behind a mob here, and all the search came by was that mob: from the scenery nearest to it, the farthest of
        // what is around. (Its own colour was left there.)
#ifndef FIRST
        if (!haveHit) {
            vec2 q = clamp(uvSrc, 0.0, 1.0);
            float dq = depthAt(depthTex, q);
            if (abs(dq - terrainDepth(q, fromB)) > 1.0e-7 && mobAt(q, fromB)) {
                vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
                bool found = false;
                for (float reach = 6.0; reach < 200.0 && !found; reach *= 2.0) {
                    float far = 3.0;
                    for (int k = 0; k < 8; k++) {
                        float turn = 0.7854 * float(k);
                        vec2 way = vec2(cos(turn), sin(turn)) * px, to = q + way * reach;
                        if (offscreen(to)) continue;
                        float d = depthAt(depthTex, to), e = depthAt(depthTex, q + way * (reach - 4.0));
                        // (A mob that stands still is scenery as well.)
                        if ((abs(d - terrainDepth(to, fromB)) > 1.0e-7 && mobAt(to, fromB))
                                || (abs(e - terrainDepth(q + way * (reach - 4.0), fromB)) > 1.0e-7 && mobAt(q + way * (reach - 4.0), fromB)) || nearLocked(mask, to, flags)) continue;
                        float near = isSky(d) ? -1.0 : nearness(d);
                        if (near >= far) continue;
                        far = near;
                        uvSrc = to;
                        found = true;
                    }
                }
            }
        }
#endif
#endif
#ifndef FIRST
        // Hidden behind a near surface here (a block that moved over it), and the search did not come out on the
        // other side: the background is where that surface ends, the way it has to move to land here. Its
        // colour, not the block's, is what is revealed. (Not found within as far as it moved: no edge, a slope.)
        if (!haveHit && !noGuess && firstMiss != vec2(0.0) && length(firstMiss / (1.0 / vec2(textureSize(depthTex, 0)))) < 400.0) {
            vec2 q = clamp(uvSrc, 0.0, 1.0);
            float dq = depthAt(depthTex, q);
            if (!isSky(dq)) {
                float nq = nearness(dq);
                vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
                vec2 way = normalize(firstMiss / px);
                // (As far as the surface moved over it, and no more.)
                float reach = length(firstMiss / px) + 2.0;
                float stride = max(2.0, reach / 24.0);
                for (int k = 1; k <= 24; k++) {
                    vec2 to = q + way * float(k) * stride * px;
                    if (float(k) * stride > reach + 0.5) break;
                    if (offscreen(to)) {
                        w.bgOff = true;
                        break;
                    }
                    float d = depthAt(depthTex, to);
#ifdef MOBS
                    if (abs(d - terrainDepth(to, fromB)) > 1.0e-7 && mobAt(to, fromB)) break;
#endif
                    if (isSky(d) || nearness(d) < nq * 0.5) {
                        // A few pixels out, past the blurred edge (and clear of the block's other side).
                        vec2 out2 = to + way * 6.0 * px;
                        float d2 = depthAt(depthTex, clamp(out2, 0.0, 1.0));
                        if (!offscreen(out2) && (isSky(d2) || nearness(d2) < nq * 0.5)) bgUv = out2;
                        break;
                    }
                }
                // (That may be higher or lower than what is hidden, and a horizon jumped. From where the background would be
                // here, the nearest side of the surface.)
                {
                    bool none = bgUv.x < 0.0;
                    float d = none ? 0.0 : depthAt(depthTex, bgUv);
                    vec2 from = skyUv;
                    vec3 landed = vec3(uvDst, 1.0);
                    if (!none && !isSky(d)) {
                        landed = landingSpot(depthTex, bgUv, d, false, invViewProj, dstViewProj, fromB);
                        from = bgUv + uvDst - landed.xy;
                    }
                    bool found = landed.z < 0.5 || offscreen(from);
                    // (A wide surface has no side close by: a look at how far the search would go, first.)
                    bvec4 open = bvec4(true);
                    if (none && !found) {
                        for (int j = 0; j < 4; j++) {
                            vec2 side = vec2((j & 1) == 0 ? 1.0 : -1.0, 0.0);
                            float e = depthAt(depthTex, clamp(from + (j < 2 ? side : side.yx) * 5.0 * stride * px, 0.0, 1.0));
                            open[j] = isSky(e) || nearness(e) < nq * 0.5;
                        }
                        found = !any(open);
                    }
                    for (int k = 0; k <= (none ? 5 : 16) && !found; k++) {
                        for (int j = 0; j < 4 && !found; j++) {
                            if (!open[j]) continue;
                            vec2 side = vec2((j & 1) == 0 ? 1.0 : -1.0, 0.0);
                            side = j < 2 ? side : side.yx;
                            vec2 to = from + side * float(k) * stride * px, out2 = to + side * 6.0 * px;
                            float e = depthAt(depthTex, to);
                            if ((!isSky(e) && nearness(e) >= nq * 0.5) || offscreen(out2)) continue;
                            float e2 = depthAt(depthTex, out2);
                            found = isSky(e2) || nearness(e2) < nq * 0.5;
#ifdef MOBS
                            found = found && abs(e2 - terrainDepth(out2, fromB)) <= 1.0e-7;
#endif
                            if (found) bgUv = out2;
                        }
                    }
                }
            }
        }
#endif
        contested = !haveHit || maxHitNear - minHitNear > 1.0e-4;
#ifdef MOBS
        // Next to a mob, what is behind it has some of the mob's colour (smoothed edges, and a filtered read): an outline
        // of the mob stayed on the ground where it had been. The other frame is better there, if it has the spot.
        // (Not for an entity without parts, a dropped item: next to it is itself.)
        if (haveHit && nearMob && abs(depthAt(depthTex, clamp(uvSrc, 0.0, 1.0)) - terrainDepth(clamp(uvSrc, 0.0, 1.0), fromB)) <= 1.0e-7) {
            vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
            // (The smoothed edge is a pixel or two wide, with a shader pack up to four.)
            bool touching = false;
            vec2 mobSpot = uvSrc;
            for (int k = 0; k < 8; k++) {
                vec2 way = k < 4 ? vec2((k & 1) == 0 ? -1.0 : 1.0, (k & 2) == 0 ? -1.0 : 1.0)
                                 : (k & 2) == 0 ? vec2((k & 1) == 0 ? -4.0 : 4.0, 0.0) : vec2(0.0, (k & 1) == 0 ? -4.0 : 4.0);
                vec2 at = clamp(uvSrc + way * px, 0.0, 1.0);
                // (Further off, the marks do: one read, not two.)
                if (k < 4 ? abs(depthAt(depthTex, at) - terrainDepth(at, fromB)) <= 1.0e-7 : partAt(at, fromB) == 0) continue;
                if (k < 4) touching = true;
#ifdef FIRST
                if (touching) break; // (left to the second pass)
#endif
                besideMob -= way;
                mobSpot = at + way * 0.5 * px;
            }
            // Where the mob did not shift against the scenery, that colour is where it belongs.
            if (besideMob != vec2(0.0)) {
                vec3 landed = landingSpot(depthTex, clamp(mobSpot, 0.0, 1.0), depthAt(depthTex, clamp(mobSpot, 0.0, 1.0)), true, invViewProj, dstViewProj, fromB);
                vec2 apart = (landed.xy - clamp(mobSpot, 0.0, 1.0) - uvDst + uvSrc) / px;
                if (landed.z > 0.5 && dot(apart, apart) < 0.5) {
                    besideMob = vec2(0.0);
                    touching = false;
                }
            }
            if (besideMob != vec2(0.0)
#ifdef FIRST
                && !touching
#endif
            ) {
                // (Only a mob brighter than what is next to it leaves a line of light there. On the sky a dark one shows
                // as well: there is no shadow of the mob to mistake its line for.)
                plainSky = isSky(depthAt(depthTex, clamp(uvSrc, 0.0, 1.0)));
                vec3 brighter = plainWorld(fromB, clamp(mobSpot, 0.0, 1.0)) - plainWorld(fromB, clamp(uvSrc, 0.0, 1.0));
                if (plainSky) brighter = abs(brighter);
                if (max(max(brighter.r, brighter.g), brighter.b) < 0.04) besideMob = vec2(0.0);
                for (int k = 5; k > 1 && besideMob != vec2(0.0); k--) {
                    vec2 to = uvSrc + normalize(besideMob) * float(k) * px;
                    if (offscreen(to) || partAt(to, fromB) != 0 || abs(depthAt(depthTex, to) - terrainDepth(to, fromB)) > 1.0e-7 || nearLocked(mask, to, flags)) continue;
                    pastAt = to;
                    vec3 added = plainWorld(fromB, clamp(uvSrc, 0.0, 1.0)) - plainWorld(fromB, to);
                    if (plainSky) added = abs(added);
                    if (max(max(added.r, added.g), added.b) < 0.03) besideMob = vec2(0.0);
                    // Scenery with detail of its own (a roof, a village far off) is not the mob's colour: that lies between
                    // the mob's and the scenery's, and further out it is the same scenery still. (The first is not asked for on the sky: a
                    // shader pack's coloured fringe is neither.)
                    vec2 to2 = to + normalize(besideMob + vec2(1.0e-6)) * 3.0 * px;
                    vec3 behind = plainWorld(fromB, to), here = plainWorld(fromB, clamp(uvSrc, 0.0, 1.0)) - behind;
                    vec3 mob = plainWorld(fromB, clamp(mobSpot, 0.0, 1.0)) - behind;
                    float much = dot(here, mob) / max(dot(mob, mob), 1.0e-4);
                    if ((!plainSky && length(here - mob * much) > 0.6 * length(here)) || (!offscreen(to2) && partAt(to2, fromB) == 0
                            && distance(plainWorld(fromB, to2), behind) > (plainSky ? 0.8 : 0.5) * length(here))) besideMob = vec2(0.0);
                    break;
                }
            }
            plainSky = plainSky && besideMob != vec2(0.0) && pastAt.x >= 0.0;
            w.rim = besideMob != vec2(0.0) && !touching && !plainSky;
            if (touching || w.rim) w.hit = false;
            vec2 half1 = 0.5 / vec2(textureSize(depthTex, 0));
            for (int k = 0; k < 4 && !w.hit && !contested; k++) {
                vec2 at = clamp(uvSrc + vec2((k & 1) == 0 ? -half1.x : half1.x, k < 2 ? -half1.y : half1.y), 0.0, 1.0);
                contested = abs(depthAt(depthTex, at) - terrainDepth(at, fromB)) > 1.0e-7;
            }
        }
#endif
#ifdef MOBS
        w.hit = w.hit && haveHit;
#else
        w.hit = haveHit;
#endif
        w.reason = haveHit ? R_HIT : R_FILL;
    }
    if ((offscreen(skyUv) && offscreen(uvSrc)) || (skyBehind && w.reason == R_ROTATION)) {
        w.hit = false;
        w.reason = R_OFFSCREEN;
    }

    w.uv = uvSrc;
    vec2 uv = clamp(uvSrc, vec2(0.0), vec2(1.0));
    bool matched = w.hit;
    bool besideHand = nearLocked(mask, uv, flags);
    if (besideHand) {
        // That would copy the held item into the world next to it. The world behind it is not in
        // this source, so carry on past the item along the same motion.
        w.reason = R_PAST_HAND;
        w.hit = false;
        vec2 stepUv = normalize((uv - uvDst) / Params2.zw + vec2(1.0e-4)) * 6.0 * Params2.zw;
        for (int i = 0; i < 24 && nearLocked(mask, uv, flags); i++) {
            uv = clamp(uv + stepUv, vec2(0.0), vec2(1.0));
        }
        // Still on the item (screen edge, or a wide item): the world here, unwarped, rather than a
        // copy of the item.
        if (nearLocked(mask, uv, flags)) uv = uvDst;
    }
#if !defined(INTERPOLATE) && !defined(SMOOTHEDGES)
    // No second frame to take a clean read from: carry on past the item's reach along the same motion.
    // (Not for pixels within reach themselves: there the smear belongs.)
    if (taintedAt(mask, uv, uvDst, flags) && texture(mask, uvDst).b <= 0.5) {
        vec2 stepUv = normalize((uv - uvDst) / Params2.zw) * 4.0 * Params2.zw;
        vec2 to = uv;
        for (int i = 0; i < 12 && texture(mask, to).b > 0.5; i++) to = clamp(to + stepUv, vec2(0.0), vec2(1.0));
        if (texture(mask, to).b <= 0.5) uv = to;
        besideHand = true;
    }
#endif
    w.tainted = taintedAt(mask, uv, uvDst, flags);
    // In pixels of a 1080p picture, so that a turn looks the same at any resolution. Without a match uvSrc is only
    // the best guess, often this very pixel: there at least as far as the camera's turn moves it.
    vec2 moved = (uvSrc - uvDst) / Params2.zw;
    vec2 turned = matched || skyBehind ? vec2(0.0) : (skyUv - uvDst) / Params2.zw;
    float movedPx = max(length(moved), length(turned)) * 1080.0 * Params2.w;
    bool rim = nearLocked(mask, uvDst, flags); // the 3 px around the item (the item itself returned above)
    if (rim || besideHand) {
        // Clean scenery there is right while the world moves past the item. With the camera (almost) still it
        // is not: real frames show the item's soft edge, so the rim around the item flickered between the two.
        // So the frame's own pixels stay, and give way as the motion grows. The rim is so thin that its
        // soft edge matters more than its scenery being a few pixels off.
        // (Within a shader pack's reach of the item as long as HELDEDGE counts on it: a thin line there had neither.)
        w.rest = 1.0 - (rim ? smoothstep(3.0, 9.0, movedPx) : texture(mask, uvDst).b > 0.5 ? smoothstep(3.0, 9.0, movedPx) : smoothstep(1.0, 6.0, movedPx));
        if (w.rest > 0.0) w.still = sceneColor(world, noHand, mask, uvDst, flags);
    }
    if (w.tainted) {
        // A smear a few pixels off is not seen, but other scenery in its place (softer, without the smear)
        // is: in slow turns the area around the item flickered. So it only gives way as it moves farther.
        w.smear = smoothstep(3.0, 9.0, movedPx);
        if (w.smear <= 0.0) w.tainted = false;
    }
    if (contested) {
        // At a depth edge, bilinear filtering would blend foreground into background.
        vec2 size = 1.0 / Params2.zw;
        uv = (floor(uv * size) + 0.5) / size;
    }
    // Sky next to a block edge carries some of the block's colour (a filtered or blurred edge). The sky rotates
    // with the camera, the block does not, so that colour landed in a thin line a few pixels away from where the
    // block really is. Take the sky from a little further out, where it is clean.
    if (matched && isSky(depthAt(depthTex, uv))) {
        vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
        vec2 push = vec2(0.0);
        vec2 edgeAt = uv;
        int edgeR = 9;
        // (Most of the sky is nowhere near a block: a look at the corners around it first.)
        bool open = true;
        for (int k = 0; k < 4 && open; k++)
            open = isSky(depthAt(depthTex, clamp(uv + vec2((k & 1) == 0 ? -6.0 : 6.0, k < 2 ? -6.0 : 6.0) * px, 0.0, 1.0)));
        for (int k = 0; k < 8 && !open; k++) {
            float turn = 0.7854 * float(k);
            vec2 way = vec2(cos(turn), sin(turn));
            for (int r = 1; r <= 3; r++) {
                vec2 at = clamp(uv + way * float(r * 2) * px, 0.0, 1.0);
                if (!isSky(depthAt(depthTex, at))) {
                    push -= way * (4.0 - float(r));
                    if (r < edgeR) {
                        edgeR = r;
                        edgeAt = at;
                    }
                    break;
                }
            }
        }
        // Only when the block is not next to this pixel any more (it is nearer than the sky, so it shifts differently):
        // at its own edge the block's colour is right, and without it there was a pale line around the block.
        if (push != vec2(0.0)) {
            vec2 out1 = normalize(push);
            vec3 landed = landingSpot(depthTex, edgeAt, depthAt(depthTex, edgeAt), false, invViewProj, dstViewProj, fromB);
            if (landed.z > 0.5) {
                // The spot of the block that is next to this pixel now: when that is still on it, it only slid along its edge.
                vec2 next = edgeAt - (landed.xy - uvDst - (edgeAt - uv));
                float d = depthAt(depthTex, clamp(next, 0.0, 1.0));
                if (!offscreen(next) && !isSky(d) && nearness(d) > 0.5 * nearness(depthAt(depthTex, edgeAt))) push = vec2(0.0);
                // Where this pixel was, had it moved as the block: just past the edge there, that is the block's soft edge, and it
                // goes along with the block. (Left where the sky is, it was a dashed line or stairs along a wall.)
                vec2 with = edgeAt - (landed.xy - uvDst), toEdge = out1 * 4.5 * px, slid = (with - uv) / px;
                // (A block that slid far along its edge: across the edge only, the sky there has other clouds. And not at all when
                // the block is still next to this pixel.)
                bool far = length(slid) > 8.0, still = push == vec2(0.0);
                if (far) with = uv + out1 * dot(slid, out1) * px;
                if (!(far && still) && !offscreen(with) && isSky(depthAt(depthTex, with)) && (still || !isSky(depthAt(depthTex, clamp(with - toEdge, 0.0, 1.0))))) {
                    uv = with;
                    push = vec2(0.0);
                }
            }
        }
        // (The blurred edge is up to four pixels wide: further out, a cloud's own shading was taken for it.)
        if (push != vec2(0.0) && edgeR <= 2) {
            vec2 way = normalize(push);
            for (int k = 2; k <= 7; k++) {
                vec2 to = uv + way * float(k * 2) * px;
                if (offscreen(to)) break;
                bool clean = true;
                for (int j = 0; j < 4 && clean; j++) {
                    vec2 side = vec2((j & 1) == 0 ? 1.0 : -1.0, 0.0);
                    side = j < 2 ? side : side.yx;
                    clean = isSky(depthAt(depthTex, clamp(to + side * (k < 4 ? 5.0 : 3.0) * px, 0.0, 1.0)));
                }
                clean = clean || isSky(depthAt(depthTex, to));
                if (clean) {
                    // (Only when the edge colour shows: otherwise the sky was right where it is.)
                    vec3 edgeColour = sceneColor(world, noHand, mask, uv, flags), skyColour = sceneColor(world, noHand, mask, to, flags);
                    vec3 off = abs(edgeColour - skyColour);
                    float most = max(off.r, max(off.g, off.b));
                    if (most > 0.012) {
                        // (Only if it is of the block's colour, not a cloud's or the sky's own: those were white dashes.)
                        vec3 block = sceneColor(world, noHand, mask, clamp(edgeAt - way * 2.0 * px, 0.0, 1.0), flags) - skyColour;
                        off = edgeColour - skyColour;
                        float share = dot(off, block) / max(dot(block, block), 1.0e-6);
                        // (Blur is gone halfway there, a cloud's shading is not.)
                        if (share > 0.01 && length(off - share * block) < 0.5 * length(off)
                                && length(sceneColor(world, noHand, mask, mix(uv, to, 0.6), flags) - skyColour) < 0.35 * length(off)) uv = to;
                    }
                    break;
                }
            }
        }
    }
    // The other way round: a block's last pixels next to the sky carry some of the sky's (much brighter) colour. Where the
    // other frame has a wall behind that edge instead, they were a pale line between the two. Take them from further in.
    else if (matched && !w.entity) {
        vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
        vec2 way = vec2(0.0), close = vec2(0.0);
        float mine = nearness(depthAt(depthTex, uv));
        for (int k = 0; k < 4; k++) {
            vec2 side = vec2((k & 1) == 0 ? 1.0 : -1.0, 0.0);
            side = k < 2 ? side : side.yx;
            float d = depthAt(depthTex, clamp(uv + side * 5.0 * px, 0.0, 1.0));
            if (isSky(d)) way += side;
            else if (nearness(d) > 1.3 * mine) close += side;
        }
        // (The search takes what lands nearly a pixel off. Here that drew the block's last row twice, a dark line in front of the sky:
        // to the very spot, which can be the soft edge just outside.)
        if (way != vec2(0.0)) {
            vec3 landed = landingSpot(depthTex, uv, depthAt(depthTex, uv), false, invViewProj, dstViewProj, fromB);
            vec2 exact = uv + uvDst - landed.xy;
            if (landed.z > 0.5 && !offscreen(exact) && length((exact - uv) / px) < 2.0) uv = exact;
        }
        // And the edge of a nearer block has coloured the last pixels of what is behind it, as it does with the sky: a thin
        // line of its own once the block is somewhere else. Those from a little further out.
        if (close != vec2(0.0)) {
            vec2 to = normalize(close) * px;
            for (int k = 1; k <= 3; k++) {
                vec2 at = clamp(uv + to * float(k), 0.0, 1.0);
                float d = depthAt(depthTex, at);
                if (isSky(d) || nearness(d) <= 1.3 * mine) continue;
#ifdef MOBS
                if (abs(d - terrainDepth(at, fromB)) > 1.0e-7) break; // (a mob: besideMob)
#endif
                // (Where that edge still is next to this pixel, its colour is right.)
                vec3 landed = landingSpot(depthTex, at, d, false, invViewProj, dstViewProj, fromB);
                if (landed.z < 0.5 || length((landed.xy - uvDst - (at - uv)) / px) < 3.0) break;
                vec2 out2 = uv - to * (6.0 - float(k));
                float own = depthAt(depthTex, clamp(out2, 0.0, 1.0));
                if (offscreen(out2) || isSky(own) || abs(nearness(own) / mine - 1.0) > 0.05) break;
                // (Only what lies between the two colours, on a part of the background that is even: not its own pattern.)
                vec3 clean = sceneColor(world, noHand, mask, out2, flags), off = sceneColor(world, noHand, mask, uv, flags) - clean;
                vec3 block = sceneColor(world, noHand, mask, clamp(at + to * 2.0, 0.0, 1.0), flags) - clean;
                float share = dot(off, block) / max(dot(block, block), 1.0e-6);
                if (length(off) > 0.08 && share > 0.15 && share < 0.85 && length(off - share * block) < 0.4 * length(off)
                        && length(sceneColor(world, noHand, mask, clamp(uv - to * (9.0 - float(k)), 0.0, 1.0), flags) - clean) < 0.4 * length(off)) uv = out2;
                break;
            }
        }
#ifdef INTERPOLATE
        if (way != vec2(0.0)) {
            way = normalize(way);
            float d = depthAt(depthTex, uv);
            vec2 in2 = uv - way * 7.0 * px;
            // Whether it is a wall that is just outside the edge in the output: looked for in the other frame. (When this
            // frame has the sky in that direction, it still is the sky.)
            vec2 q = uvDst + way * 7.0 * px;
            bool wall = false;
            vec3 behind = vec3(0.0);
            if (!offscreen(in2) && (skyBehind || !isSky(depthAt(depthTex, clamp(skyUv + way * 7.0 * px, 0.0, 1.0))))) {
                vec3 turned2 = projectDirection(q, fromB ? AViewProjRot : BViewProjRot);
                vec2 at = turned2.z < 0.5 ? q : turned2.xy;
                for (int k = 0; k < 4; k++) {
                    // (Past the side of that frame's picture: what it has at its side goes on.)
                    bool ends = offscreen(at);
                    at = clamp(at, 0.0, 1.0);
                    float there = fromB ? depthAt(DepthA, at) : depthAt(DepthB, at);
                    if (isSky(there)) break;
                    vec4 clip = (fromB ? AInvViewProj : BInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? there : there * 2.0 - 1.0, 1.0);
                    clip = (fromB ? ADstViewProj : BDstViewProj) * vec4(clip.xyz / clip.w, 1.0);
                    if (clip.w <= 1.0e-6) break;
                    vec2 landed = (clip.xy / clip.w) * 0.5 + 0.5;
                    vec2 miss = (landed - q) / px;
                    wall = (ends ? abs(dot(miss, way)) : length(miss)) < 1.5 && nearness(there) < 0.7 * nearness(d);
                    if (wall) {
                        behind = plainWorld(!fromB, at);
                        break;
                    }
                    at += q - landed;
                }
            }
            if (wall) {
                float own = depthAt(depthTex, in2);
                if (!isSky(own) && abs(nearness(own) / nearness(d) - 1.0) < 0.2) {
                    vec3 edge = sceneColor(world, noHand, mask, uv, flags);
                    vec3 off = abs(edge - sceneColor(world, noHand, mask, in2, flags)), beside = abs(edge - behind);
                    // (Not when it is much like that wall.)
                    if (max(off.r, max(off.g, off.b)) > 0.1 && max(beside.r, max(beside.g, beside.b)) > 0.06) uv = in2;
                }
            }
        }
#endif
    }
    vec3 c = sceneColor(world, noHand, mask, uv, flags);
    if (Params.z > 0.0) {
        vec2 px = Params2.zw;
        vec3 blur = sceneColor(world, noHand, mask, uv + vec2(px.x, 0.0), flags)
                  + sceneColor(world, noHand, mask, uv - vec2(px.x, 0.0), flags)
                  + sceneColor(world, noHand, mask, uv + vec2(0.0, px.y), flags)
                  + sceneColor(world, noHand, mask, uv - vec2(0.0, px.y), flags);
        c = colourClamp(c + (c - blur * 0.25) * Params.z);
    }
    c = moveDarkening(c, uv, uvDst);
#ifdef MOBS
    if (besideMob != vec2(0.0)) {
        vec3 past = pastAt.x < 0.0 ? c : moveDarkening(plainWorld(fromB, pastAt), pastAt, uvDst);
        vec3 added = c - past;
        if (plainSky) c = past;
        else if (max(max(added.r, added.g), added.b) > 0.1) c = min(c, past);
    }
#endif
#if !defined(INTERPOLATE) && !defined(SMOOTHEDGES)
    c = mix(c, w.still, w.rest); // (otherwise main(), after the repairs)
#endif
#ifndef LOWRES
    if (lyric) {
        c = overLyric(c, lyricFrom, finalTex, world);
        // The lyric is as good as GUI: a miss of the world warp behind it must not replace the text
        // with another frame's world (main()).
        w.reason = R_GUI;
    }
    // debugTint: lyric moved here blue, old lyric cleared green.
    if (Params.y > 0.5 && lyric) c = mix(c, vec3(0.0, 0.3, 1.0), 0.5);
    if (Params.y > 0.5 && vacated && !lyric) c = mix(c, vec3(0.0, 1.0, 0.2), 0.35);
#endif
#if defined(LIGHT) && defined(INTERPOLATE)
    if (w.reason != R_GUI && !w.entity && !isSky(depthAt(depthTex, clamp(uv, 0.0, 1.0))))
        c = w.hit && !offscreen(uv) ? lightBetween(fromB, uv, uvDst, c) : c * lightChange(uvDst, fromB, uv);
#endif
    w.color = c;
    if (bgUv.x >= 0.0 && !taintedAt(mask, bgUv, uvDst, flags)) {
        w.hasBg = true;
#ifndef INTERPOLATE
        w.bgAt = bgUv;
#endif
        w.bg = moveDarkening(sceneColor(world, noHand, mask, bgUv, flags), bgUv, uvDst);
    }
    return w;
}

vec3 debugColor(vec3 color, int reason) {
    vec3 tint = reason == R_GUI ? vec3(0.2, 1.0, 0.2)        // green: GUI kept
              : reason == R_HAND ? vec3(0.2, 0.4, 1.0)       // blue: hand buffer
              : reason == R_LOCKED ? vec3(1.0, 0.1, 0.1)     // red: near-depth hand lock
              : reason == R_FILL ? vec3(1.0, 0.0, 1.0)       // magenta: hidden in source, filled
              : reason == R_PAST_HAND ? vec3(1.0, 0.6, 0.0)  // orange: stepped past the hand
              : reason == R_ROTATION ? vec3(0.0, 0.8, 0.8)   // cyan: rotation only
              : reason == R_OFFSCREEN ? vec3(1.0, 1.0, 0.0)  // yellow: off screen in source
              : reason == R_MEMORY ? vec3(0.5, 0.3, 1.0)     // violet: remembered from an earlier real frame
              : reason == R_FLOW ? vec3(1.0, 1.0, 1.0)       // white: moved by optical flow
              : vec3(0.5);                                   // grey: depth match
    float lum = dot(color, vec3(0.299, 0.587, 0.114));
    return mix(vec3(lum * 0.6), tint, reason == R_HIT ? 0.0 : reason == R_FLOW ? 0.7 : 0.55);
}

bool isFixed(int reason) {
    return reason == R_GUI || reason == R_HAND || reason == R_LOCKED;
}

// Whether a source keeps this pixel as it is (GUI or held item): warp()'s first checks, without
// its search.
bool textGone = false; // a text of the GUI was there in one of the frames asked, and is moved somewhere else
bool fixedAt(vec2 uvDst, sampler2D world, sampler2D mask, sampler2D finalTex, vec4 flags, bool fromB) {
    vec4 m = texture(mask, uvDst);
#ifndef LOWRES
    // The GUI where warp() reads it (the minimap turned with the camera).
    // A lyric line here: warp() lays it over the world (at full resolution, after a render scale).
    bool vacated;
    vec2 lyricFrom;
    if (lyricAt(uvDst, finalTex, world, fromB, lyricFrom, vacated)) return true;
    textGone = textGone || vacated;
    vec2 guiUv;
    vec3 guiPx;
    guiPixel(uvDst, fromB, finalTex, guiUv, guiPx);
    vec3 diff = abs(guiPx - texture(world, guiUv).rgb);
    if (!vacated && max(diff.r, max(diff.g, diff.b)) > Params.x && (guiUv != uvDst || !dims(m, uvDst, fromB))) return true;
#endif
    return (flags.x > 0.5 && m.r > 0.5) || (flags.y > 0.5 && m.a > 0.5);
}

Warp warpA(vec2 uvDst) {
    return warp(uvDst, WorldA, DepthA, MaskA, NoHandA, FinalA, AInvViewProj, ADstViewProj, AViewProjRot, AFlags, false);
}

#ifdef INTERPOLATE
Warp warpB(vec2 uvDst) {
    return warp(uvDst, WorldB, DepthB, MaskB, NoHandB, FinalB, BInvViewProj, BDstViewProj, BViewProjRot, BFlags, true);
}
#endif

#if defined(SMOOTHEDGES) || defined(MEMORY)
#ifdef MEMORY
// Filtered, but not across the border of what is remembered (a = -1 there): the nearest texel alone. A
// filtered a >= 0 can still have a black, empty texel mixed in, so each of the four is looked at.
vec4 memoryTexel(vec2 uv, vec2 size) {
    ivec2 last = ivec2(size) - 1;
    ivec2 at = ivec2(floor(uv * size - 0.5));
    for (int k = 0; k < 4; k++) {
        if (texelFetch(Memory, clamp(at + ivec2(k & 1, k >> 1), ivec2(0), last), 0).a < 0.0) {
            return texelFetch(Memory, clamp(ivec2(uv * size), ivec2(0), last), 0);
        }
    }
    return textureLod(Memory, uv, 0.0);
}

// The remembered colour between its pixels, as sharp as it was (Catmull-Rom, kept within the four nearest). The
// memory is moved again with every real frame, and a plain filtered read each time blurred it more and more:
// next to the held item, generated frames were soft where real ones are sharp, a flicker in slow turns.
vec3 sharpMemory(vec2 uv, vec2 size) {
    vec2 pos = uv * size - 0.5;
    ivec2 at = ivec2(floor(pos)), last = ivec2(size) - 1;
    vec2 f = pos - vec2(at);
    vec4 wx = vec4(f.x * (-0.5 + f.x * (1.0 - 0.5 * f.x)), 1.0 + f.x * f.x * (-2.5 + 1.5 * f.x),
                   f.x * (0.5 + f.x * (2.0 - 1.5 * f.x)), f.x * f.x * (-0.5 + 0.5 * f.x));
    vec4 wy = vec4(f.y * (-0.5 + f.y * (1.0 - 0.5 * f.y)), 1.0 + f.y * f.y * (-2.5 + 1.5 * f.y),
                   f.y * (0.5 + f.y * (2.0 - 1.5 * f.y)), f.y * f.y * (-0.5 + 0.5 * f.y));
    vec3 sum = vec3(0.0), lo = vec3(1.0e9), hi = vec3(-1.0e9);
    float total = 0.0;
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            vec4 c = texelFetch(Memory, clamp(at + ivec2(x - 1, y - 1), ivec2(0), last), 0);
            if (c.a < 0.0) continue; // nothing remembered there
            float w = wx[x] * wy[y];
            sum += c.rgb * w;
            total += w;
            if ((x == 1 || x == 2) && (y == 1 || y == 2)) {
                lo = min(lo, c.rgb);
                hi = max(hi, c.rgb);
            }
        }
    }
    if (total < 0.5 || hi.x < lo.x) return texelFetch(Memory, clamp(ivec2(uv * size), ivec2(0), last), 0).rgb;
    return clamp(sum / total, lo, hi);
}
#endif

#ifdef MEMORY
// How many pixels the line of sight goes at first, from the sky in, by what is added to 1 / distance.
float moves(vec4 c0, vec4 c1, vec2 size) {
    vec4 c = c1 + c0 * 0.01;
    return c.w > 1.0e-4 && c1.w > 1.0e-4 ? clamp(length((c.xy / c.w - c1.xy / c1.w) * 0.5 * size) * 100.0, 1.0, 1.0e5) : 400.0;
}
#endif

// The remembered world at this output pixel. False: nothing remembered there.
bool memoryAt(vec2 uvDst, out vec3 color) {
    color = vec3(0.0);
#ifdef MEMORY
    vec2 size = vec2(textureSize(Memory, 0)), ndc = uvDst * 2.0 - 1.0, bestUv = uvDst;
    float best = -1.0;
    vec4 a = DstInvViewProjRot * vec4(ndc, 1.0, 1.0), b = DstInvViewProjRot * vec4(ndc, 0.5, 1.0);
    // (From a point on the line of sight, not from the camera's own spot: view bobbing moves it a little besides that.)
    vec3 near = Params2.x > 0.5 ? a.xyz / a.w : b.xyz / b.w, dir = Params2.x > 0.5 ? b.xyz / b.w - near : a.xyz / a.w - near;
    vec4 eye = DstInvViewProjRot * ADstViewProj[3];
    // At distance 1 / q the line of sight is at c1 + c0 * q (A's clip space).
    vec4 c0 = AViewProjRot * vec4(near - eye.xyz / eye.w, 1.0), c1 = AViewProjRot * vec4(normalize(dir), 0.0);
    // From the camera out to where the line of sight first goes behind something that was there. (Two searches from this very spot and from
    // the sky's came first: behind the item they started at a spot with nothing remembered, so walking along a wall it
    // was never found, and what had been far behind it before showed through.)
    float perQ = moves(c0, c1, size), q = 6.0, low = 0.5 / perQ, shrink = pow(low / q, 1.0 / 19.0), lo = 0.0, hi = 0.0, offLo = 0.0, offHi = 0.0, off = 0.0;
    int halving = 0;
    bool before = true, edge = false, enter = false; // (known, one step nearer; halving towards the border of what is known, or from it)
    float last = 0.0; // the step before
    for (int i = 0; i < 20 + 3 * 10; i++) {
        float now = q;
        if (halving > 0) {
            // (By the line between the two, and every third time the middle: an edge in there is no line.)
            float part = clamp(offHi / max(offHi - offLo, 1.0e-9), 0.02, 0.98);
            now = halving % 3 == 0 ? 0.5 * (lo + hi) : mix(hi, lo, part);
        }
        vec4 c = c1 + c0 * now, m = vec4(0.0, 0.0, 0.0, -1.0);
        vec2 uv = c.w > 1.0e-4 ? c.xy / c.w * 0.5 + 0.5 : vec2(-1.0);
        bool inside = all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0)));
        if (inside) m = halving > 0 ? memoryTexel(uv, size) : texelFetch(Memory, clamp(ivec2(uv * size), ivec2(0), ivec2(size) - 1), 0);
        bool known = m.a >= 0.0;
        off = now;
        if (known && m.a > 1.0e-7) {
            float d = Params2.x > 0.5 ? m.a : 1.0 - m.a;
            off = now - c.w * (AInvViewProj * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w;
        }
        if (halving > 0) {
            bool close = known && abs(off) * perQ < (halving < 9 ? 0.03 : 0.7);
            if (close) {
                best = m.a;
                bestUv = uv;
                break;
            }
            if (!known && enter && halving <= 9) {
                hi = now;
                offHi = -offLo;
                halving++;
                continue;
            }
            if (!known && edge && halving <= 9) {
                // (Past the border of what is remembered: nearer to the known side.)
                lo = now;
                offLo = -offHi;
                halving++;
                continue;
            }
            if (!known || halving > 9) {
                // (Behind the edge of something: what is there was not seen from there. Maybe further out.)
                halving = 0;
                q = lo * shrink;
                before = !edge;
                if (enter || (edge ? q < low : !known || q < low)) break;
                edge = false;
                continue;
            }
            if (off < 0.0) {
                lo = now;
                offLo = off;
                edge = false;
            } else {
                hi = now;
                offHi = off;
                enter = false;
            }
            halving++;
            continue;
        }
        if (known && off < 0.0) {
            // (Out of a part that nothing is known of, and already behind something: that is where it went.)
            if (!before) {
                if (last <= 0.0) break;
                // (Or in between: something right inside the side of the picture, when the camera goes up a step.)
                lo = now;
                offLo = off;
                hi = last;
                offHi = -off;
                halving = 1;
                edge = false;
                enter = true;
                continue;
            }
            if (hi > 0.0) {
                lo = now;
                offLo = off;
                halving = 1;
                edge = false;
                continue;
            }
        } else if (known) {
            hi = now;
            offHi = off;
            // The sky, or too far off to have moved.
            if (q <= low * 1.001) {
                best = m.a;
                bestUv = uv;
                break;
            }
        }
        if (!known && inside && before && hi > 0.0) {
            // (From in front of something into a part that nothing is known of. It can have gone behind it right before that: along a
            // wall beside the camera one step is wider than what came into view since.)
            lo = now;
            offLo = -offHi;
            halving = 1;
            edge = true;
            continue;
        }
        before = known;
        last = q;
        q = max(q * shrink, low);
        if (i >= 20 && halving == 0 && q <= low) break;
    }
    if (best >= 0.0) color = moveDarkening(sharpMemory(bestUv, size), bestUv, uvDst);
#if defined(LIGHT) && defined(INTERPOLATE)
    // (The sky has no shadows on it.)
    if (best > 1.0e-7) color *= lightSoFar(uvDst, false);
#endif
    return best >= 0.0;
#else
    return false;
#endif
}
#endif

#if defined(INTERPOLATE) && defined(SMOOTHEDGES)
// What a shader pack blurs (depth of field, with its coloured fringe) lies past the edge of a block close by as a soft rim, in
// pixels of what is behind it. It goes where the block goes: left with the background, it came off the block in pieces.
bool clean(bool fromB, vec2 uv);

float rimDepth(vec2 at, bool fromB) {
    return fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
}

float rimNear(float d) {
    return isSky(d) ? 0.0 : nearness(d);
}

// Whether that is a block at least so near. (Not the held item, or the player's own body: with a shader pack they are in the
// depth as well, but they stay where they are on the screen. Taken for a block, their outline was left behind in the scenery.)
bool rimBlock(vec2 at, bool fromB, float least) {
    if (rimNear(rimDepth(at, fromB)) <= least) return false;
    return fromB ? !heldAt(MaskB, at, BFlags) && !nearLocked(MaskB, at, BFlags) : !heldAt(MaskA, at, AFlags) && !nearLocked(MaskA, at, AFlags);
}

// From how near a block counts: farther off it hardly moves against what is behind it.
float rimLeast(float mine) {
    return max(1.3 * mine + 1.0e-4, 0.02);
}

// Whether there can be any within reach of at: an edge of one takes in a corner around it.
bool rimAround(bool fromB, vec2 at, float mine, float reach) {
    vec2 off = reach / vec2(textureSize(DepthA, 0));
    for (int k = 0; k < 4; k++) {
        vec2 to = clamp(at + vec2((k & 1) == 0 ? -off.x : off.x, k < 2 ? -off.y : off.y), 0.0, 1.0);
        if (rimBlock(to, fromB, rimLeast(mine))) return true;
    }
    return false;
}

float rimReach(float d) {
    return (isSky(d) ? RIM_SKY : RIM) / 1080.0 * float(textureSize(DepthA, 0).y);
}

#ifndef FIRST
vec3 rimBy(bool fromB, vec2 uvDst) {
#ifdef NEARTILES
    return texelFetch(Near, ivec2(vec2((min(uvDst.x, 0.99999) + (fromB ? 1.0 : 0.0)) * 0.5, uvDst.y) * vec2(textureSize(Near, 0))), 0).xyz;
#else
    return vec3(0.0);
#endif
}

// The nearest spot of something much nearer than mine within reach of at.
bool rimEdge(bool fromB, vec2 at, float mine, float reach, out vec2 edge) {
    edge = at;
    if (!rimAround(fromB, at, mine, reach)) return false;
    vec2 px = 1.0 / vec2(textureSize(DepthA, 0));
    for (int k = 0; k < 24; k++) {
        float turn = 0.7854 * float(k & 7) + 0.3927 * float((k >> 3) & 1);
        edge = at + vec2(cos(turn), sin(turn)) * reach * (0.2 + 0.4 * float(k >> 3)) * px;
        if (!offscreen(edge) && rimBlock(edge, fromB, rimLeast(mine))) return true;
    }
    return false;
}

// Where a spot of one real frame is in the other one.
bool rimOther(bool fromB, vec2 at, float d, out vec2 to) {
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w < 0.0) p = -p;
    vec4 clip = (fromB ? BToA : AToB) * (isSky(d) ? vec4(p.xyz, 0.0) : p);
    to = clip.xy / max(clip.w, 1.0e-9) * 0.5 + 0.5;
    return clip.w > 1.0e-9 && !offscreen(to);
}

// The same spot of the background in the other frame, if that has it with nothing close by next to it: without any rim, then.
bool rimless(bool fromB, vec2 at, float reach, out vec3 color) {
    vec2 to, edge;
    float d = rimDepth(at, fromB), mine = rimNear(d);
    color = vec3(0.0);
    if (!rimOther(fromB, at, d, to)) return false;
    float there = rimNear(rimDepth(to, !fromB));
    if (abs(there - mine) > 0.15 * mine) return false;
    if (rimEdge(!fromB, to, mine, reach, edge)) return false;
    if (fromB ? nearLocked(MaskA, to, AFlags) || texture(MaskA, to).b > 0.5 : nearLocked(MaskB, to, BFlags) || texture(MaskB, to).b > 0.5) return false;
    color = plainWorld(!fromB, to);
    return true;
}

// Where this pixel was in a real frame, had it moved as a spot there did.
bool rimWith(bool fromB, vec2 uvDst, vec2 spot, out vec2 with) {
    float d = rimDepth(spot, fromB);
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(spot * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    vec4 clip = (fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0);
    with = uvDst + spot - (clip.xy / max(clip.w, 1.0e-4) * 0.5 + 0.5);
    return !isSky(d) && clip.w > 1.0e-4 && !offscreen(with);
}

// What the rim of a block that is next to this pixel now adds to it. with: about where the pixel was, had it moved as that block.
bool rimHere(bool fromB, vec2 uvDst, vec2 with, float mine, float reach, out vec3 add) {
    vec2 edge;
    vec3 bare;
    add = vec3(0.0);
    if (offscreen(with) || !rimEdge(fromB, with, mine, reach, edge) || !rimWith(fromB, uvDst, edge, with)) return false;
    // (Nor what the held item adds there.)
    if (!clean(fromB, with)) return false;
    if (rimNear(rimDepth(with, fromB)) > 1.3 * mine + 1.0e-4 || !rimEdge(fromB, with, mine, reach, edge) || !rimless(fromB, with, reach, bare)) return false;
    add = plainWorld(fromB, with) - bare;
    return true;
}

// Puts that right for a pixel of the background, found at uv in one of the two frames.
vec3 rimMoved(bool fromB, vec2 uvDst, vec2 uv, vec3 c) {
    float own = rimDepth(uv, fromB), mine = rimNear(own), reach = rimReach(own);
    vec2 edge, with = uv;
    vec3 add = vec3(0.0);
    bool beside = rimEdge(fromB, uv, mine, reach, edge), based = beside && rimless(fromB, uv, reach, add);
    if (based) c = moveDarkening(add, uv, uvDst);
    bool seen = beside && rimWith(fromB, uvDst, edge, with);
    if (beside && !based) {
        // (Only this frame has the spot, or both have a rim there: all of it goes along with the block.)
        if (seen && clean(fromB, with) && abs(rimNear(rimDepth(with, fromB)) - mine) <= 0.15 * mine + 1.0e-5) c = moveDarkening(plainWorld(fromB, with), with, uvDst);
        return c;
    }
    // (In one of the two frames the block hides that piece of background: then it is the other's to say.)
    for (int k = 0; k < 2; k++) {
        bool useB = (k == 0) == fromB;
        if (k == 1) seen = false;
        if (!seen) {
            vec3 by = rimBy(useB, uvDst);
            seen = by.z > 0.1;
            with = uvDst + by.xy;
        }
        if (!seen) {
            vec2 to = uv;
            seen = (k == 0 || rimOther(fromB, uv, own, to)) && rimEdge(useB, to, mine, 2.0 * reach, edge) && rimWith(useB, uvDst, edge, with);
        }
        if (seen && rimHere(useB, uvDst, with, mine, reach, add)) return colourClamp(c + add);
    }
    return c;
}
#endif
#endif

#ifdef SMOOTHEDGES
vec2 turnedTo(vec2 uvDst, bool useB) {
#ifdef INTERPOLATE
    vec3 s = useB ? projectDirection(uvDst, BViewProjRot) : projectDirection(uvDst, AViewProjRot);
#else
    vec3 s = projectDirection(uvDst, AViewProjRot);
#endif
    return s.z < 0.5 ? uvDst : s.xy;
}

#ifdef INTERPOLATE
// How far from the output's camera a spot of a source is.
float farHere(vec2 uv, float d, bool fromB) {
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    return ((fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0)).w;
}
#endif

#if defined(INTERPOLATE) && defined(SMOOTHEDGES)
// The same around the held item, for a surface so close by that the two frames show it very differently (edgeBand): its outline
// was there as a ragged line in the wall. (A shader pack's shadow around the item, and how much the wall is stretched.)
float itemBand(vec2 uv, vec2 uvDst, bool fromB) {
    vec2 moved = (uv - uvDst) / Params2.zw;
    if (dot(moved, moved) < 576.0 || offscreen(uv)) return 0.0;
    float d = fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv);
    if (isSky(d)) return 0.0;
    float closer = ((fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w * farHere(uv, d, fromB);
    float much = smoothstep(1.02, 1.12, closer);
    if (much <= 0.0) return 0.0;
    closer = min(closer, 2.5);
    vec2 reach = 0.028 * vec2(closer * closer * Params2.z / Params2.w, closer);
    float on = 0.0;
    for (int k = 0; k < 32; k++) {
        float turn = 2.3999632 * float(k), r = sqrt((float(k) + 0.5) / 32.0);
        vec2 to = uv + vec2(cos(turn), sin(turn)) * r * reach;
        if (!offscreen(to) && !clean(fromB, to)) on += 1.0;
    }
    return much * smoothstep(0.0, 0.4, on / 32.0);
}
#endif

// How much of the other frame to show here (0 to 1), next to where this one runs out of picture. While the
// camera turns, a real frame moved to the in-between camera ends before the side of the screen. Changing to
// the other frame at once showed that end as a straight line, a wall as far in as the turn was fast: the
// two differ there (a shader pack's own darkening and colour fringes at the screen edges). So the change is
// spread over a band as wide as half the distance moved. Nothing moved: no band, and no second search.
// turned: where the camera's turn alone puts this pixel in the frame. A mob's own walking is no reason to fade.
// (A wall right beside a camera that moves along it is squeezed together at the side of that frame: the band was a few pixels
// wide in the output, a hard line along the wall. So wider by as much.)
float edgeBand(vec2 uv, vec2 uvDst, vec2 turned, bool fromB) {
    vec2 size = 1.0 / Params2.zw;
    vec2 moved = (turned - uvDst) * size;
    // Only towards the side the picture is read nearer to: that is where it ends.
    vec2 left = vec2(moved.x > 0.0 ? 1.0 - uv.x : uv.x, moved.y > 0.0 ? 1.0 - uv.y : uv.y) * size;
    vec2 halfMoved = abs(moved) * 0.5, band = min(halfMoved, vec2(0.06 * size.y));
#ifdef INTERPOLATE
    if ((halfMoved.x > band.x && left.x < halfMoved.x) || (halfMoved.y > band.y && left.y < halfMoved.y)) {
        vec2 at = clamp(uv, 0.0, 1.0);
        float d = fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
        if (!isSky(d)) {
            float closer = ((fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w * farHere(at, d, fromB);
            band = min(halfMoved, band * clamp(closer * closer, 1.0, 8.0));
        }
    }
#endif
    vec2 e = vec2(0.0);
    if (band.x > 1.0) e.x = 1.0 - smoothstep(0.0, band.x, left.x);
    if (band.y > 1.0) e.y = 1.0 - smoothstep(0.0, band.y, left.y);
    return max(e.x, e.y);
}

// Whether real frame A or B, read here, is the world and nothing of the held item. (These take which frame instead
// of its textures, so that their code is in the shader once: every copy slowed all pixels, used or not.)
bool clean(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    vec4 m = fromB ? textureLod(MaskB, uv, 0.0) : textureLod(MaskA, uv, 0.0);
    vec2 on = fromB ? BFlags.xy : AFlags.xy;
#else
    vec4 m = textureLod(MaskA, uv, 0.0);
    vec2 on = AFlags.xy;
#endif
    return !(on.x > 0.5 && m.r > 0.5) && !(on.y > 0.5 && max(m.g, m.b) > 0.5);
}

// Hidden behind the held item in this source and never seen: made up from the scenery around the item, the
// nearest most. From a little past the item's edge, as deep as the spot is behind it but never far: scenery from
// farther away showed as patches (snow in a gap with water all around). uv: the hidden spot. False: no clean
// scenery near, or the item does not hide it (a spot behind a block's edge: the usual fill is better).
bool besideItem(bool fromB, vec2 uv, vec2 uvDst, out vec3 color) {
    color = vec3(0.0);
    if (offscreen(uv) || clean(fromB, uv)) return false;
    float total = 0.0;
    for (int k = 0; k < 12; k++) {
        float angle = float(k) * 0.52359878;
        vec2 dir = vec2(cos(angle) * Params2.z / Params2.w, sin(angle)); // one screen height long
        float hidden = 0.0, d = 0.004;
        for (int i = 0; i < 12; i++) {
            if (offscreen(uv + dir * d)) break;
            if (!clean(fromB, uv + dir * d)) {
                hidden = d;
                d *= 1.5;
                continue;
            }
            // Where the item's edge is, closer than the steps: they would show as bands.
            for (int j = 0; j < 5; j++) {
                float mid = (hidden + d) * 0.5;
                if (clean(fromB, uv + dir * mid)) d = mid; else hidden = mid;
            }
            // Spread out more the farther away: one spot each drew streaks across the gap.
            vec2 side = vec2(-sin(angle) * Params2.z / Params2.w, cos(angle)) * d * 0.35;
            float weight = 1.0 / (d * d);
            for (int j = 0; j < 4; j++) {
                float s = float(j) * 0.6666667 - 1.0;
                vec2 from = uv + dir * (d + min(d, 0.015) * (1.0 + 1.5 * abs(s))) + side * s;
                if (offscreen(from) || !clean(fromB, from)) continue;
                color += moveDarkening(plainWorld(fromB, from), from, uvDst) * weight;
                total += weight;
            }
            break;
        }
    }
    if (total <= 0.0) return false;
    color /= total;
    return true;
}

#ifndef FIRST
// The depth of the scenery, without the mobs in front of it (where the game's frame had it apart).
float behindMobs(vec2 uv, bool fromB) {
#ifdef INTERPOLATE
    if (fromB) return EntCount.w > 0.5 ? depthAt(TerrainB, uv) : depthAt(DepthB, uv);
#endif
    return EntCount.z > 0.5 ? depthAt(TerrainA, uv) : depthAt(DepthA, uv);
}

#ifdef INTERPOLATE
// Whether that frame has a mob at the border there: then what the search ends at is the scenery beside it, in stripes.
bool mobAtBorder(bool fromB, vec2 uv) {
    vec2 at = clamp(uv, 0.0, 1.0);
    return abs(behindMobs(at, fromB) - (fromB ? depthAt(DepthB, at) : depthAt(DepthA, at))) > 1.0e-7;
}
#endif

#ifdef INTERPOLATE
// A guess for the scenery at a spot of a real frame that has some of the held item blurred over it (seen: what it shows
// there): no further from that than the item can have changed it. That is towards the item's own colours, and less and less
// of them farther out. So the scenery's own details stay, and only the glow goes.
vec3 withoutItem(bool fromB, vec2 uv, vec3 seen, vec3 guess) {
    if (offscreen(uv)) return guess;
    vec3 apart = abs(guess - seen);
    if (max(apart.r, max(apart.g, apart.b)) < 0.02) return guess; // (the same anyway)
    float unit = 1.0 / (1080.0 * Params2.w);
    vec3 low = vec3(1.0e3), high = vec3(-1.0e3), glow = vec3(0.0);
    float away = -1.0;
    for (int i = 0; i < 7 && away < 0.0; i++) {
        float far = 1.5 + 2.0 * float(i) + 0.2 * float(i * i); // 1.5 to 21 pixels (at 1080p)
        for (int k = 0; k < 12; k++) {
            float turn = 0.5236 * (float(k) + 0.5 * float(i & 1));
            vec2 way = vec2(cos(turn), sin(turn)) * Params2.zw;
            vec2 at = uv + way * max(far * unit, 1.0);
            if (fromB ? texture(MaskB, at).a <= 0.5 : texture(MaskA, at).a <= 0.5) continue;
            // (Further in as well: its edge is often a line of another colour.)
            for (int j = 0; j < 2; j++) {
                vec2 to = uv + way * max((far + 2.0 + 8.0 * float(j)) * unit, 1.0);
                if (offscreen(to) || (fromB ? texture(MaskB, to).a <= 0.5 : texture(MaskA, to).a <= 0.5)) to = at;
                vec3 c = plainWorld(fromB, to);
                low = min(low, c);
                high = max(high, c);
            }
            vec2 beside = uv + way * max((far - 2.5) * unit, 0.0);
            if (fromB ? texture(MaskB, beside).a <= 0.5 : texture(MaskA, beside).a <= 0.5) glow = max(glow, plainWorld(fromB, beside) / 0.86);
            away = max(far - 3.0, 0.0);
        }
    }
    if (away < 0.0) return seen;
    // (A bright item's light is more than the item itself shows: as much as there is right beside it. Beside any other that is the scenery.)
    high = max(high, glow * smoothstep(0.7, 0.9, max(high.r, max(high.g, high.b))));
    // (Measured in Euphoria Patches: most of it close by, a third at 13 pixels, none from about 20.)
    float most = 0.86 * max(1.0 - away * away / 400.0, 0.0);
    vec3 one = (seen - most * high) / (1.0 - most), two = (seen - most * low) / (1.0 - most);
    return clamp(guess, min(seen, one), max(seen, two));
}
#endif

#ifdef INTERPOLATE
// The first spot one real frame has in the generated frame from here on, going along dir (one pixel). far: how many pixels away.
bool sideOf(bool fromB, vec2 uvDst, vec2 dir, out float far, out vec3 color) {
    color = vec3(0.0);
    far = 0.0;
    vec2 off = turnedTo(uvDst, fromB) - uvDst, at = uvDst;
    // (Twice: how far the scenery moved there is only known once it is found.)
    for (int pass = 0; pass < 2; pass++) {
        float before = 0.0;
        bool found = false;
        for (int i = 0; i < 18 && !found; i++) {
            far = float(i * (i + 5)) * 0.5;
            at = uvDst + off + dir * far;
            found = !offscreen(at) && clean(fromB, at);
            if (!found) before = far;
        }
        if (!found) return false;
        for (int i = 0; i < 4 && far - before > 1.0; i++) {
            float mid = (before + far) * 0.5;
            at = uvDst + off + dir * mid;
            if (!offscreen(at) && clean(fromB, at)) far = mid; else before = mid;
        }
        at = uvDst + off + dir * far;
        float d = behindMobs(at, fromB);
        if (pass == 1 || isSky(d)) break;
        vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        vec4 clip = (fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0);
        if (clip.w <= 1.0e-6) return false;
        off = at - (clip.xy / clip.w * 0.5 + 0.5);
    }
    color = moveDarkening(plainWorld(fromB, at), at, uvDst) * lightChange(uvDst, fromB, at);
    return true;
}

#if defined(SMOOTHEDGES) && !defined(FIRST)
void sightLine(vec2 uvDst, bool fromB, out vec4 c0, out vec4 c1);

// Where an output pixel is in a source, on a flat surface there (flatSlope). False: not in front of the camera.
bool onFlat(vec3 slope, vec2 uvDst, bool fromB, out vec2 at, out float depth1) {
    vec4 c0, c1;
    sightLine(uvDst, fromB, c0, c1);
    float q = dot(slope, c1.xyw) / (1.0 - dot(slope, c0.xyw));
    vec4 c = c1 + c0 * q;
    at = (c.xy / c.w) * 0.5 + 0.5;
    depth1 = q / c.w;
    return q > 1.0e-5 && c.w > 1.0e-5;
}

// A small gap in a flat surface that neither frame has (the held item hides it in one, and it is past the side of the other):
// from what is on one side of it over to what is on the other, each from the frame that has it, along the surface.
bool bridge(vec2 uvDst, out vec3 color) {
    color = vec3(0.0);
    vec3 slope[2];
    for (int k = 0; k < 2; k++) {
        vec2 at;
        float near;
        slope[k] = vec3(0.0);
        if (!clean(k == 1, uvDst)) continue;
        meetFlat(uvDst, uvDst, k == 1, at, near);
        slope[k] = flatSlope;
    }
    float least = 40.0;
    bool found = false;
    for (int axis = 0; axis < 2; axis++) {
        vec3 side[2];
        float far[2];
        far[0] = far[1] = 1.0e3;
        for (int k = 0; k < 4; k++) {
            bool fromB = (k & 1) == 1;
            int way = k >> 1;
            if (slope[k & 1] == vec3(0.0)) continue;
            vec2 dir = (axis == 0 ? vec2(1.0, 0.0) : vec2(0.0, 1.0)) * Params2.zw * (way == 0 ? 1.0 : -1.0);
            float low = 0.0, high = 0.0;
            vec2 best = uvDst;
            // (Out in growing steps, then back to where it starts.)
            for (int i = 0; i < 11; i++) {
                float mid = high > 0.0 ? 0.5 * (low + high) : 1.0 + low * 1.6;
                if (mid >= far[way] || (high > 0.0 && high - low < 1.0)) break;
                vec2 at;
                float depth1;
                bool ok = onFlat(slope[k & 1], uvDst + dir * mid, fromB, at, depth1) && !offscreen(at) && clean(fromB, at);
                if (ok) {
                    float d = fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
                    ok = !isSky(d) && abs(((fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w / depth1 - 1.0) < 0.05;
                }
                if (ok) {
                    high = mid;
                    best = at;
                } else low = mid;
            }
            if (high <= 0.0 || high >= far[way]) continue;
            far[way] = high;
            side[way] = moveDarkening(plainWorld(fromB, best), best, uvDst);
        }
        if (far[0] + far[1] >= least) continue;
        least = far[0] + far[1];
        color = mix(side[0], side[1], far[0] / least);
        found = true;
    }
    return found;
}
#endif

// A spot neither frame has, between what one of them has on one side of it and the other on the other side: from the one over
// to the other, the way the scenery moves, so that what lies in rows goes on and there is no seam.
bool between(vec2 uvDst, out vec3 color) {
    color = vec3(0.0);
    vec2 px = Params2.zw, way = (turnedTo(uvDst, true) - turnedTo(uvDst, false)) / px;
    way = length(way) > 2.0 ? normalize(way) : vec2(1.0, 0.0);
    float least = 0.16 / px.y;
    bool found = false;
    for (int k = 0; k < 2; k++) {
        vec2 dir = (k == 0 ? way : -way) * px;
        float one, two;
        vec3 a, b;
        if (!sideOf(false, uvDst, dir, one, a) || one >= least || !sideOf(true, uvDst, -dir, two, b) || one + two >= least) continue;
        least = one + two;
        color = mix(a, b, smoothstep(0.0, 1.0, one / max(one + two, 1.0)));
        found = true;
    }
    return found;
}
#endif

// Past the side of a real frame: its border, softer the farther out. The last pixels alone, stretched,
// were hard stripes. uv: the spot, outside the picture. False: nothing but the held item at the border there.
bool pastBorder(bool fromB, vec2 uv, vec2 uvDst, out vec3 color) {
    color = vec3(0.0);
    vec2 border = clamp(uv, vec2(0.0), vec2(1.0));
    vec2 aspect = vec2(Params2.w / Params2.z, 1.0); // uv to screen heights
    vec2 beyond = (uv - border) * aspect;
    float far = length(beyond);
    if (far < 1.0e-6) return false;
    vec2 inward = -beyond / far, along = vec2(-inward.y, inward.x);
    // How near the scenery along that line is (the one in the middle of five): a post or a chain is a lot nearer.
    float along5[5];
    for (int k = 0; k < 5; k++) {
        vec2 to = clamp(border + inward * (0.03 + 0.08 * float(k)) / aspect, 0.0, 1.0);
        float d = behindMobs(to, fromB), n = isSky(d) ? 0.0 : nearness(d);
        int at = k;
        for (; at > 0 && along5[at - 1] > n; at--) along5[at] = along5[at - 1];
        along5[at] = n;
    }
    // (Nor nearer than what is right at the border: a log behind that is not the end of the wall.)
    float atBorder = behindMobs(border, fromB), nearest = min(along5[2], isSky(atBorder) ? 0.0 : nearness(atBorder));
    // As in a mirror at the border: grass, walls and the horizon go on. Not mobs and what stands in front, they would be
    // there twice: the scenery beside those.
    for (int k = 0; k < 6; k++) {
        vec2 from = border + inward * (far + 0.06 * float(k)) / aspect;
        if (offscreen(from)) break;
#ifdef INTERPOLATE
        float d = fromB ? depthAt(DepthB, from) : depthAt(DepthA, from);
#else
        float d = depthAt(DepthA, from);
#endif
        if (!clean(fromB, from) || abs(d - behindMobs(from, fromB)) > 1.0e-7 || (!isSky(d) && nearness(d) > 1.15 * nearest + 1.0e-6)) continue;
        color = moveDarkening(plainWorld(fromB, from), from, uvDst);
        return true;
    }
    float wide = min(far, 0.12), total = 0.0;
    for (int i = 0; i < 4; i++) {
        for (int j = -4; j <= 4; j++) {
            float s = (float(j) + float(i) * 0.25 - 0.375) * 0.25; // staggered: in line, they showed as stripes
            vec2 from = border + (inward * (0.003 + wide * (float(i) + 0.5) * 0.2) + along * wide * s * 0.7) / aspect;
            if (offscreen(from) || !clean(fromB, from)) continue;
            float weight = (1.15 - abs(s)) * (1.0 - float(i) * 0.1);
            color += moveDarkening(plainWorld(fromB, from), from, uvDst) * weight;
            total += weight;
        }
    }
    if (total <= 0.0) return false;
    color /= total;
    return true;
}
#endif
#endif

#ifdef LABELMARKS
// Once for every two real frames: marks a source's pixels on labels that move with the world, in a copy of its mask, in
// a (0 or 1 there, compared with 0.5): 0.25 or 0.75.
void main() {
    bool fromB = markSource > 0;
    vec2 here = snapPx(texCoord);
    if (!(fromB ? strongGui(FinalB, WorldB, here) : strongGui(FinalA, WorldA, here))) discard;
    bool ok;
    vec2 other = snapPx(fromB ? mapDir(here, BInvViewProj, AViewProjRot, ok) : mapDir(here, AInvViewProj, BViewProjRot, ok));
    if (!ok || !(fromB ? movesWithWorld(other, here) : movesWithWorld(here, other))) discard;
    float a = fromB ? textureLod(MaskB, here, 0.0).a : textureLod(MaskA, here, 0.0).a;
    fragColor = vec4(0.0, 0.0, 0.0, a > 0.5 ? 0.75 : 0.25);
}
#elif defined(MOBMARKS)
// Once for every two real frames: marks the pixels of a source that are on a part of a mob, and with which part (partAt).
// That goes through all the mobs and their parts, and the other passes ask it many times a pixel. The box of a part where
// it was in the source (mobparts.vsh); drawn into a copy of the mask, into r, where the held item is (0 or 1): the part,
// from 1 up to 120 and then around, and 128 more on the held item, still above the 0.5 it is compared with.
void main() {
    bool fromB = boxPart >= 256;
    int pk = boxPart & 255;
    vec2 size = vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    vec2 uv = gl_FragCoord.xy / vec2(fromB ? textureSize(MaskB, 0) : textureSize(MaskA, 0));
    uv = (floor(uv * size) + 0.5) / size;
    float d = fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv);
    if (isSky(d) || !drawnByEntity(uv, d, fromB)) discard;
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (abs(p.w) < 1.0e-12) discard;
    p /= p.w;
    if (max(max(abs(dot(partRow(fromB, pk, 0), p)), abs(dot(partRow(fromB, pk, 1), p))), abs(dot(partRow(fromB, pk, 2), p))) > 1.0) discard;
    if (partRow(fromB, pk, 7).w > 0.5) {
        // Next to a dropped item: which of the two it is.
        entityMotion(p.xyz, fromB, 1.0);
        if (!onPart) discard;
    }
    // In the boxes of several parts (two legs that cross): the one on whose own side the pixel is, without the padding.
    vec4 b0 = partRow(fromB, pk, 0), b1 = partRow(fromB, pk, 1), b2 = partRow(fromB, pk, 2);
    vec3 off = (abs(vec3(dot(b0, p), dot(b1, p), dot(b2, p))) - 1.0) / vec3(length(b0.xyz), length(b1.xyz), length(b2.xyz)) + 0.02;
    // On the sides of both (they lie in one plane, a leg's outer side and the body's): the one drawn later is seen.
    gl_FragDepth = 0.5 / (1.0 + 20.0 * abs(max(max(off.x, off.y), off.z))) + 5.0e-4 * float(pk);
    float hand = fromB ? textureLod(MaskB, gl_FragCoord.xy / vec2(textureSize(MaskB, 0)), 0.0).r : textureLod(MaskA, gl_FragCoord.xy / vec2(textureSize(MaskA, 0)), 0.0).r;
    fragColor = vec4(float(pk % 120 + 1 + (hand > 0.5 ? 128 : 0)) / 255.0, 0.0, 0.0, 0.0);
}
#elif defined(BITS) || defined(BITMARKS)
// The game's opaque particles (particles.vsh): flat, and where each one is in both real frames is known.
// What a source shows at a point of one: 0 that it is see-through there, 1 the particle, 2 nothing (hidden, off the screen).
int bitSeen(bool fromB, vec4 at, out vec2 uv) {
    uv = vec2(0.0);
    if (at.w <= 1.0e-4) return 2;
    uv = (at.xy / at.w) * 0.5 + 0.5;
    if (offscreen(uv)) return 2;
#ifndef BITMARKS
    if (fromB ? nearLocked(MaskB, uv, BFlags) : nearLocked(MaskA, uv, AFlags)) return 2;
#endif
    float d = fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv);
    if (isSky(d)) return 0;
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w <= 1.0e-9) return 0;
    float off = 1.0 / p.w - at.w, near = 0.003 + 0.002 * at.w;
    return off < -near ? 2 : off > near ? 0 : 1;
}

#ifdef LAYERS
#ifdef BITMARKS
#define BLOCKSA NoHandA
#define BLOCKSB NoHandB
#else
#define BLOCKSA TerrainA
#define BLOCKSB TerrainB
#endif
// Whether water, ice or glass is in front of the particle there (BLOCKS: the depth with them in it, in the place of a
// texture that is not needed here). It is drawn below that one then. Taken along with it, its spot of the water had the
// reflection of somewhere else: loose squares on the water.
bool underBlock(bool fromB, vec4 at, vec2 uv) {
    float d = fromB ? depthAt(BLOCKSB, uv) : depthAt(BLOCKSA, uv);
    if (isSky(d)) return false;
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    return p.w > 1.0e-9 && 1.0 / p.w < at.w * 0.99 - 0.006;
}
#endif

// Whether a see-through spot is right next to the particle (there): smoothed edges put some of its colour there.
bool besideBit(bool fromB, vec4 at, vec2 uv, out vec2 there) {
    vec2 px = 1.0 / vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    for (int k = 0; k < 9; k++) {
        if (k == 4) continue;
        vec4 to = at;
        to.xy = ((uv + vec2(float(k % 3 - 1), float(k / 3 - 1)) * px) * 2.0 - 1.0) * at.w;
        if (bitSeen(fromB, to, there) == 1) return true;
    }
    return false;
}

#ifdef BITMARKS
// Marks the source's pixels on them, as MOBMARKS does those of mobs, with a number that no part has: 124.
void main() {
    vec2 uv;
    bool fromB = bitSource > 0;
    vec4 at = fromB ? spotB : spotA;
    vec2 there;
    int seen = bitSeen(fromB, at, uv);
    // (Its smoothed edge too, but not that on a mob: the mob's own mark is there.)
    if (seen == 2 || (seen == 0 && (drawnByEntity(uv, fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv), fromB) || !besideBit(fromB, at, uv, there)))) discard;
    vec2 here = gl_FragCoord.xy / vec2(textureSize(MaskA, 0));
    float hand = fromB ? textureLod(MaskB, here, 0.0).r : textureLod(MaskA, here, 0.0).r;
    float number = hand > 0.5 ? 252.0 : 124.0;
#ifdef LAYERS
    if (underBlock(fromB, at, uv)) number -= 1.0;
#endif
    fragColor = vec4(number / 255.0, 0.0, 0.0, 0.0);
}
#else
void main() {
    // From the frame nearer in time. Only where that one had something in front of it, from the other.
    bool fromB = Mix.x >= 0.5;
    vec2 uv;
    int seen = bitSeen(fromB, fromB ? spotB : spotA, uv);
    if (seen == 2 && (fromB ? known.x : known.y) > 0.0) {
        fromB = !fromB;
        seen = bitSeen(fromB, fromB ? spotB : spotA, uv);
    }
#ifdef BITRING
    // Its smoothed edge, over the finished picture: as much of the particle's own colour as was mixed in there.
    vec2 there;
    if (seen != 0 || !besideBit(fromB, fromB ? spotB : spotA, uv, there)) discard;
    vec3 own = plainWorld(fromB, there), past = plainWorld(fromB, 2.0 * uv - there), between = own - past;
    float amount = clamp(dot(plainWorld(fromB, uv) - past, between) / max(dot(between, between), 1.0e-4), 0.0, 1.0);
    if (amount < 0.05) discard;
#else
    const float amount = 1.0;
    if (seen != 1) discard;
#endif
    bool below = false;
#ifdef LAYERS
    below = underBlock(fromB, fromB ? spotB : spotA, uv);
#ifdef BITRING
    if (below) discard; // (the blocks are laid over it already)
#endif
#endif
    vec2 uvDst = gl_FragCoord.xy * Params2.zw / Out.x;
    if (Mix.x >= 0.5 ? fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true) : fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false)) discard;
#ifdef LAYERS
    // (The finished picture: some of the ice behind it is in its edge. LAYER lays nothing over it, see drawnFar.)
#endif
    vec3 color = fromB ? sceneColor(WorldB, NoHandB, MaskB, uv, BFlags) : sceneColor(WorldA, NoHandA, MaskA, uv, AFlags);
#ifdef LAYERS
    if (below) color = fromB ? textureLod(NoHandB, uv, 0.0).rgb : textureLod(NoHandA, uv, 0.0).rgb;
#endif
#ifdef BITRING
    color = own;
#endif
    color = moveDarkening(color, uv, uvDst);
    if (Params.w > 0.5) color = debugColor(color, R_FLOW);
    else if (Params.y > 0.5) color = mix(color, vec3(1.0, 0.0, 1.0), 0.15);
    fragColor = vec4(color * dim, 1.0) * amount;
    // (As for the parts of mobs: the nearest shows.)
    // The last bit says that it is a particle with nothing to be laid over it, see drawnFar.
    gl_FragDepth = uintBitsToFloat(floatBitsToUint(0.7 + 0.3 / (1.0 + 1.0 / gl_FragCoord.w)) & ~1u | (below ? 0u : 1u));
}
#endif
#elif defined(MOB)
// A mob's part, drawn anew: its box where the part is in the output (mobparts.vsh). The view ray through the box, taken
// back to where the part was in the source, meets the mob's own surface there, found in the source's depth: that pixel is
// the one to show. Light, armour and shader packs come along, and a leg is whole however it swings.
//
bool withBlocks = false; // the colour that mobFrom found has the translucent blocks in it

// The point a source pixel shows. False: sky, or off the screen.
bool surfaceAt(vec2 uv, sampler2D depthTex, mat4 invViewProj, out vec3 point) {
    point = vec3(0.0);
    if (offscreen(uv)) return false;
    float d = depthAt(depthTex, uv);
    if (isSky(d)) return false;
    vec2 size = vec2(textureSize(depthTex, 0));
    vec4 p = invViewProj * vec4((floor(uv * size) + 0.5) / size * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w <= 1.0e-9) return false;
    point = p.xyz / p.w;
    return true;
}

// How far a point is behind (above 0) or in front of what the source shows there.
bool behind(vec3 q, sampler2D depthTex, mat4 invViewProj, mat4 viewProj, out vec2 uv, out float diff, out vec3 surface) {
    vec4 c = viewProj * vec4(q, 1.0);
    if (c.w <= 1.0e-4) return false;
    uv = (c.xy / c.w) * 0.5 + 0.5;
    if (offscreen(uv)) return false;
    float d = depthAt(depthTex, uv);
    diff = -1.0e6;
    surface = vec3(1.0e6);
    if (isSky(d)) return true;
    vec2 size = vec2(textureSize(depthTex, 0));
    vec4 p = invViewProj * vec4((floor(uv * size) + 0.5) / size * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w <= 1.0e-9) return true;
    surface = p.xyz / p.w;
    diff = c.w - 1.0 / p.w;
    return true;
}

// (Which source is an argument from here on, not its textures: the code is in the shader once. Several copies of
// these loops took the driver half a minute to build.)
float sceneDepth(vec2 uv, bool fromB) {
    return fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv);
}

// How far away what is not a mob is at output pixel uvDst, as far as this source knows (a post the mob walks behind).
// uv: where to start looking, the place in the source of a still point as far away as the mob.
float sceneryFrom(vec2 uvDst, vec2 uv, bool fromB) {
    float nearest = 1.0e6;
    for (int i = 0; i < 3; i++) {
        vec2 uvc = clamp(uv, 0.0, 1.0);
        float d = sceneDepth(uvc, fromB);
        if (onMob(uvc, d, fromB)) d = terrainDepth(uvc, fromB);
        if (isSky(d)) break;
        vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(uvc * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        if (p.w <= 1.0e-9) break;
        vec3 pos = p.xyz / p.w;
        if (drawnByEntity(uvc, d, fromB)) pos += entityMotion(pos, fromB, 1.0);
        vec4 clip = (fromB ? BDstViewProj : ADstViewProj) * vec4(pos, 1.0);
        if (clip.w <= 1.0e-4) break;
        vec2 landed = (clip.xy / clip.w) * 0.5 + 0.5;
        float err = length((landed - uvDst) * Out.x / Params2.zw);
        if (err < 1.0) nearest = min(nearest, clip.w);
        if (err < 0.5) break;
        uv += uvDst - landed;
    }
    return nearest;
}

// Whether a point is behind something that is not a mob in this source, and how far. Not known off its screen: false.
bool behindScenery(vec4 clip, bool fromB, out float deep) {
    deep = 0.0;
    if (clip.w <= 1.0e-4) return false;
    vec2 uv = (clip.xy / clip.w) * 0.5 + 0.5;
    if (offscreen(uv)) return false;
    mat4 invViewProj = fromB ? BInvViewProj : AInvViewProj;
    float d = sceneDepth(uv, fromB);
    if (isSky(d)) return false;
    vec4 p = invViewProj * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w > 1.0e-9) deep = clip.w - 1.0 / p.w;
    if (deep <= 0.0) return false;
    // (Only now whether that is a mob: this looks through all of them. What is behind the mob is even farther away.)
    // Anything else that moves (a dropped item) is not there any more in the output: sceneryFrom follows it.
    bool gone = false;
    if (mobAt(uv, fromB)) gone = drawnByEntity(uv, d, fromB);
    else if (drawnByEntity(uv, d, fromB)) {
        vec2 size = vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
        p = invViewProj * vec4((floor(uv * size) + 0.5) / size * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        vec3 moved = entityMotion(p.xyz / p.w, fromB, 1.0);
        gone = dot(moved, moved) > 1.0e-8;
    }
    if (gone) {
        d = terrainDepth(uv, fromB);
        if (isSky(d)) return false;
        p = invViewProj * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        deep = p.w > 1.0e-9 ? clip.w - 1.0 / p.w : 0.0;
    }
    return deep > 0.0;
}

// Whether something that is not a mob is in front of the mob at this output pixel. from + along * how far away is the ray
// through the pixel in this source, the mob at far on it.
// items: something without parts (a dropped item) is next to the mob or in front of it. A thin one is easily stepped over
// from the mob's place: looked for from its own place as well.
bool sceneryInFront(vec2 uvDst, vec3 from, vec3 along, float far, bool items, bool fromB) {
    mat4 viewProjRot = fromB ? BViewProjRot : AViewProjRot;
    vec4 a = viewProjRot * vec4(from, 1.0), b = viewProjRot * vec4(along, 0.0);
    float nearBy = min(0.7, far);
    vec4 still = a + b * far, close = a + b * nearBy;
    vec2 uv = (still.xy / still.w) * 0.5 + 0.5;
    int n = items ? int(fromB ? EntCount.y : EntCount.x) : 0;
    bool ahead = still.w > 1.0e-4 && close.w > 1.0e-4;
    // A post close to the camera is somewhere else in the source than a still point as far away as the mob, when the camera
    // moves sideways or up. So along the ray, from the camera away, in even steps on the screen: where does it go behind
    // something that it was in front of?
    int steps = ahead ? int(clamp(length(((close.xy / close.w) * 0.5 + 0.5 - uv) / Params2.zw) / 20.0, 0.0, 24.0)) : 0;
    bool unsure = steps == 0; // (hardly moved: from the mob's place is near enough)
    float before = -1.0, lo = 0.0, hi = 0.0, deep = 0.0;
    int k = 0, halving = 0;
    for (int i = 0; i < 48 && steps > 0 && (k <= steps || halving > 0); i++) {
        float at = 1.0 / (halving > 0 ? (1.0 / lo + 1.0 / hi) * 0.5 : mix(1.0 / nearBy, 1.0 / far, float(k) / float(steps)));
        float d;
        bool hidden = behindScenery(a + b * at, fromB, d);
        if (halving > 0) {
            if (hidden) {
                hi = at;
                deep = d;
            } else lo = at;
            if (++halving > 5) {
                // (Going behind something's edge is not going through its surface.)
                if (deep < 0.05 + 0.05 * hi) {
                    if (hi < far - 0.02) return true;
                    unsure = false;
                    break;
                }
                halving = 0;
            }
            continue;
        }
        k++;
        unsure = unsure || hidden;
        // (Coming in from off the screen, what is at the edge of it can be what the ray goes behind.)
        if (!hidden) before = at;
        else if (before >= 0.0) {
            lo = before;
            hi = at;
            deep = d;
            halving = 1;
            before = -1.0;
        }
    }
    // Hidden there, but not seen by what: looked for from the mob's place. That costs more, so only then.
    for (int i = unsure ? -1 : 0; i < n; i++) {
        vec2 start = uv;
        if (i < 0) {
            if (still.w <= 1.0e-4) continue;
        } else {
            if ((fromB ? EntB[i * 5 + 4].w : EntA[i * 5 + 4].w) > 0.5) break;
            vec4 rect = fromB ? EntB[i * 5 + 3] : EntA[i * 5 + 3];
            if (any(lessThan(uvDst, rect.xy)) || any(greaterThan(uvDst, rect.zw))) continue;
            start = uvDst - (fromB ? vec2(EntB[i * 5].w, EntB[i * 5 + 1].w) : vec2(EntA[i * 5].w, EntA[i * 5 + 1].w));
        }
        if (sceneryFrom(uvDst, start, fromB) < far - 0.02) return true;
    }
    return false;
}

// Whether a point of a part (where it is in the output, relative to the camera of the source with that part) was hidden in
// this source, or off its screen. Where it was in plain sight, this source knows better whether the part is there: both
// frames' outlines together made mobs a pixel wider.
bool hiddenIn(vec3 q, float margin, int pk, sampler2D depthTex, sampler2D mask, mat4 invViewProj, mat4 viewProj, vec4 flags, bool fromB) {
    vec4 m0 = partRow(fromB, pk, 3), m1 = partRow(fromB, pk, 4), m2 = partRow(fromB, pk, 5);
    q -= vec3(m0.w, m1.w, m2.w);
    vec2 uv;
    float diff;
    vec3 surface;
    if (!behind(q.x * m0.xyz + q.y * m1.xyz + q.z * m2.xyz, depthTex, invViewProj, viewProj, uv, diff, surface)) return true;
    if (diff > margin || nearLocked(mask, uv, flags)) return true;
    // Right at the edge of what hid it, or of the screen, neither frame was sure, and a thin gap stayed open: hidden there as well.
    vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
    if (offscreen(uv - px) || offscreen(uv + px)) return true;
    for (int k = 0; k < 4; k++) {
        vec2 at = clamp(uv + vec2((k & 1) == 0 ? -px.x : px.x, k < 2 ? -px.y : px.y), 0.0, 1.0);
        float d = depthAt(depthTex, at);
        if (isSky(d)) continue;
        vec4 p = invViewProj * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        vec4 here = viewProj * vec4(q.x * m0.xyz + q.y * m1.xyz + q.z * m2.xyz, 1.0);
        if (p.w > 1.0e-9 && here.w - 1.0 / p.w > max(margin, 0.0) + 0.1) return true;
    }
    return false;
}

// The ray through this pixel in the source, the part's motion (a turn and a step) undone: from e along v (1: this point of
// the box), in the box from t0 to t1. False: not to be drawn from this side of the box.
bool boxRay(bool fromB, int pk, out vec3 e, out vec3 v, out float t0, out float t1) {
    vec4 m0 = partRow(fromB, pk, 3), m1 = partRow(fromB, pk, 4), m2 = partRow(fromB, pk, 5);
    e = eye - vec3(m0.w, m1.w, m2.w);
    v = boxPoint - eye;
    e = e.x * m0.xyz + e.y * m1.xyz + e.z * m2.xyz;
    v = v.x * m0.xyz + v.y * m1.xyz + v.z * m2.xyz;
    vec3 o = boxEye, s = boxDir;
    s = mix(s, vec3(1.0e-7), lessThan(abs(s), vec3(1.0e-7)));
    vec3 ta = (-1.0 - o) / s, tb = (1.0 - o) / s;
    vec3 lo = min(ta, tb), hi = max(ta, tb);
    t0 = max(max(max(lo.x, lo.y), lo.z), 1.0e-3);
    t1 = min(min(hi.x, hi.y), hi.z);
    // Each pixel once: from the far side of the box (the near one is missing with the camera inside it).
    return t1 > t0 && t0 + t1 <= 2.0;
}

bool hiddenInMain(bool useB, int twin, vec3 q, float margin) {
    return useB ? hiddenIn(q, margin, twin, DepthB, MaskB, BInvViewProj, BViewProjRot, BFlags, true)
                : hiddenIn(q, margin, twin, DepthA, MaskA, AInvViewProj, AViewProjRot, AFlags, false);
}

// How much of this pixel the part covers, of 8 spots in it, by its box as the model has it, and the middle of the ones it
// covers (pixels from this one's own). sx, sy: how the ray changes to a pixel to the right and up (boxDir).
int covered(vec3 sx, vec3 sy, out vec2 middle) {
    vec3 o = boxEye, s = boxDir, size = boxSize;
    const vec2 SPOTS[8] = vec2[8](vec2(1.0, -3.0), vec2(-1.0, 3.0), vec2(5.0, 1.0), vec2(-3.0, -5.0), vec2(-5.0, 5.0), vec2(-7.0, -1.0), vec2(3.0, 7.0), vec2(7.0, -7.0));
    int n = 0;
    middle = vec2(0.0);
    // How far the ray's way into and out of the box can shift within the pixel: for most, that settles it.
    vec3 mid = mix(s, vec3(1.0e-7), lessThan(abs(s), vec3(1.0e-7)));
    vec3 a0 = (-size - o) / mid, b0m = (size - o) / mid;
    vec3 part = 0.5 * (abs(sx) + abs(sy)) / abs(mid);
    if (max(max(part.x, part.y), part.z) < 0.5) {
        vec3 lo = min(a0, b0m), hi = max(a0, b0m), give = part / (1.0 - part);
        vec3 dLo = abs(lo) * give, dHi = abs(hi) * give;
        vec3 l = lo + dLo, h = hi - dHi;
        if (max(max(l.x, l.y), l.z) < min(min(h.x, h.y), h.z) && max(max(lo.x, lo.y), lo.z) > 0.0) return 8;
        l = lo - dLo;
        h = hi + dHi;
        if (max(max(l.x, l.y), l.z) > min(min(h.x, h.y), h.z)) return 0;
    }
    for (int i = 0; i < 8; i++) {
        vec2 at = SPOTS[i] / 16.0;
        vec3 k = s + sx * at.x + sy * at.y;
        k = mix(k, vec3(1.0e-7), lessThan(abs(k), vec3(1.0e-7)));
        vec3 a = (-size - o) / k, b = (size - o) / k;
        vec3 lo = min(a, b), hi = max(a, b);
        float into = max(max(lo.x, lo.y), lo.z);
        if (into <= 0.0 || into > min(min(hi.x, hi.y), hi.z)) continue;
        n++;
        middle += at;
    }
    if (n > 0) middle /= float(n);
    return n;
}

// Whether what partAt found is of the same mob as part pk.
bool sameMob(int pk, int is, bool fromB) {
    int n = int(fromB ? EntCount.y : EntCount.x);
    for (int i = 0; i < n; i++) {
        int parts = int(fromB ? EntB[i * 5 + 4].w : EntA[i * 5 + 4].w), first = parts / 256, count = parts % 256;
        if (parts > 0 && pk >= first && pk < first + count) return (is - 1 - first % 120 + 120) % 120 < count;
    }
    return true;
}

// Whether another part of the same mob is behind this one here: along the line of sight, further than t.
bool partBehind(bool fromB, int pk, float t) {
    int n = int(fromB ? EntCount.y : EntCount.x);
    for (int i = 0; i < n; i++) {
        int parts = int(fromB ? EntB[i * 5 + 4].w : EntA[i * 5 + 4].w), first = parts / 256, count = parts % 256;
        if (parts <= 0 || pk < first || pk >= first + count) continue;
        for (int k = first; k < first + count; k++) {
            if (k == pk) continue;
            vec4 m0 = partRow(fromB, k, 3), m1 = partRow(fromB, k, 4), m2 = partRow(fromB, k, 5);
            vec3 e = eye - vec3(m0.w, m1.w, m2.w), v = boxPoint - eye;
            e = e.x * m0.xyz + e.y * m1.xyz + e.z * m2.xyz;
            v = v.x * m0.xyz + v.y * m1.xyz + v.z * m2.xyz;
            vec4 b0 = partRow(fromB, k, 0), b1 = partRow(fromB, k, 1), b2 = partRow(fromB, k, 2);
            vec3 o = vec3(dot(b0, vec4(e, 1.0)), dot(b1, vec4(e, 1.0)), dot(b2, vec4(e, 1.0)));
            vec3 s = vec3(dot(b0.xyz, v), dot(b1.xyz, v), dot(b2.xyz, v));
            s = mix(s, vec3(1.0e-7), lessThan(abs(s), vec3(1.0e-7)));
            // (The boxes are a little larger than the parts.)
            vec3 lo = min((-0.9 - o) / s, (0.9 - o) / s), hi = max((-0.9 - o) / s, (0.9 - o) / s);
            float t1 = min(min(hi.x, hi.y), hi.z);
            if (t1 > t && t1 > max(max(lo.x, lo.y), lo.z)) return true;
        }
        return false;
    }
    return false;
}

// Whether a source pixel is of part id, on side axis of its box as the model has it (size: without the padding).
bool onFace(vec2 uv, int id, int axis, vec3 size, vec4 b0, vec4 b1, vec4 b2, sampler2D depthTex, mat4 invViewProj, bool fromB, out vec3 point) {
    if (partAt(uv, fromB) != id || !surfaceAt(uv, depthTex, invViewProj, point)) return false;
    vec4 at = vec4(point, 1.0);
    vec3 q = vec3(dot(b0, at), dot(b1, at), dot(b2, at));
    return abs(abs(q[axis]) - size[axis]) < 0.75 * (1.0 - size[axis]);
}

// The part at this output pixel, from the source it was recorded in. far: its distance. False: not seen there.
bool mobFrom(int pk, vec2 uvDst, float boxFar, sampler2D world, sampler2D depthTex, sampler2D mask, sampler2D noHand,
             mat4 invViewProj, mat4 dstViewProj, mat4 viewProjRot, vec4 flags, bool fromB, int cover, vec3 toward, out vec3 color, out float far, out bool own, out int edge) {
    bool byItem = partRow(fromB, pk, 7).w > 0.5; // a dropped item next to it
    color = vec3(0.0);
    own = false;
    far = 0.0;
    vec4 b0 = partRow(fromB, pk, 0), b1 = partRow(fromB, pk, 1), b2 = partRow(fromB, pk, 2);
    vec4 m0 = partRow(fromB, pk, 3), m1 = partRow(fromB, pk, 4), m2 = partRow(fromB, pk, 5);
    vec3 e, v;
    float t0, t1;
    edge = 0;
    if (!boxRay(fromB, pk, e, v, t0, t1)) return false;
    const int STEPS = 3;
    bool before = false;
    float last = t0, t = t0;
    vec2 uv = vec2(0.0);
    vec3 surface = vec3(0.0);
    bool found = false, steep = false;
    // Where the ray meets the box as the model has it: when the source shows that side there, that is it, exactly, and
    // no search is needed.
    vec2 px = 1.0 / vec2(textureSize(depthTex, 0));
    int id = pk % 120 + 1;
    bool exact = false;
    // (An edge pixel's own middle can be just beside the part: the middle of what it covers.)
    vec3 o = boxEye, s = boxDir + toward, size = boxSize;
    s = mix(s, vec3(1.0e-7), lessThan(abs(s), vec3(1.0e-7)));
    vec3 lo = min((-size - o) / s, (size - o) / s), hi = max((-size - o) / s, (size - o) / s);
    float into = max(max(lo.x, lo.y), lo.z);
    bool meets = into > 0.0 && into <= min(min(hi.x, hi.y), hi.z);
    int axis = lo.x == into ? 0 : lo.y == into ? 1 : 2;
    // Whether the middle of this pixel is on the part, and where that is in the source.
    vec2 centre = vec2(-1.0);
    if (meets) {
        vec3 s0 = mix(boxDir, vec3(1.0e-7), lessThan(abs(boxDir), vec3(1.0e-7)));
        vec3 a = min((-size - o) / s0, (size - o) / s0), b = max((-size - o) / s0, (size - o) / s0);
        float at = max(max(a.x, a.y), a.z);
        if (cover == 8 || at <= min(min(b.x, b.y), b.z)) {
            vec4 c = viewProjRot * vec4(e + v * at, 1.0);
            if (c.w > 1.0e-4) centre = (c.xy / c.w) * 0.5 + 0.5;
        }
    }
    if (meets) {
        vec3 aim = v;
        if (cover < 8) aim += inverse(transpose(mat3(b0.xyz, b1.xyz, b2.xyz))) * toward;
        vec4 c = viewProjRot * vec4(e + aim * into, 1.0);
        vec2 at = (c.xy / c.w) * 0.5 + 0.5;
        if (c.w > 1.0e-4 && !offscreen(at) && !nearLocked(mask, at, flags)) {
            for (int k = 0; k < (cover < 8 ? 5 : 1) && !exact; k++) {
                vec2 beside = at + (k == 0 ? vec2(0.0) : k < 3 ? vec2(k == 1 ? -px.x : px.x, 0.0) : vec2(0.0, k == 3 ? -px.y : px.y));
                if (!onFace(beside, id, axis, size, b0, b1, b2, depthTex, invViewProj, fromB, surface)) continue;
                exact = true;
                uv = beside;
                t = into;
            }
        }
    }
    if (meets && !exact && cover == 8) {
        // Hidden behind another part or mob, clearly in front of this box: no surface to search for, but the part is there.
        // The nearest of it that is seen. (Drawn only where neither frame has the spot itself.)
        vec4 c = viewProjRot * vec4(e + v * into, 1.0);
        vec2 at = (c.xy / c.w) * 0.5 + 0.5;
        int front = c.w > 1.0e-4 && !offscreen(at) ? partAt(at, fromB) : 0;
        bool seen = front != id && (front != 0 || byItem) && c.w > 1.0e-4 && surfaceAt(at, depthTex, invViewProj, surface) && length(surface) < length(e + v * into);
        bool item = seen && front == 0 && inItemBox(surface, fromB, false) && !onSide(surface, b0, b1, b2);
        if (seen && (front != 0 || item)) {
            vec3 q = vec3(dot(b0, vec4(surface, 1.0)), dot(b1, vec4(surface, 1.0)), dot(b2, vec4(surface, 1.0)));
            if (max(max(abs(q.x), abs(q.y)), abs(q.z)) > 1.0 || item || front == 124 || front == 123) { // (124: a particle, however close to the part)
                // (The frame nearer in time did this already, for a part it has.)
                if (fromB != (Mix.x >= 0.5) && partRow(fromB, pk, 7).z > 0.5) return false;
                // Towards its middle first. That can be hidden as well: then towards its two ends.
                vec3 slim = vec3(dot(b0.xyz, b0.xyz), dot(b1.xyz, b1.xyz), dot(b2.xyz, b2.xyz));
                vec3 along = 0.9 * (slim.y <= min(slim.x, slim.z) ? b1.xyz / slim.y : slim.x < slim.z ? b0.xyz / slim.x : b2.xyz / slim.z);
                for (int k = 0; k < (item ? 24 : 8); k++) {
                    c = viewProjRot * vec4(boxMiddle + along * (k < 8 ? 0.0 : k < 16 ? -1.0 : 1.0), 1.0);
                    if (c.w <= 1.0e-4) continue;
                    vec2 way = (c.xy / c.w) * 0.5 + 0.5 - at, in2 = normalize(way / px + 1.0e-4) * 2.0 * px;
                    float n = float((k & 7) + 1);
                    vec2 to = at + way * n * n / 64.0 + in2;
                    if (partAt(to, fromB) != id || partAt(to - in2, fromB) != id || nearLocked(mask, to, flags)) continue;
                    color = plainWorld(fromB, (floor(to / px) + 0.5) * px);
                    far = boxFar * into;
                    edge = 3;
                    return true;
                }
                return false;
            }
        }
    }
    for (int i = 0; i <= STEPS && !found && !exact; i++) {
        t = mix(t0, t1, float(i) / float(STEPS));
        float diff;
        if (!behind(e + v * t, depthTex, invViewProj, viewProjRot, uv, diff, surface)) {
            before = false;
            continue;
        }
        if (diff < 0.0) {
            before = true;
            last = t;
            continue;
        }
        if (!before) continue; // still behind something nearer
        before = false;
        float a = last, b = t;
        for (int j = 0; j < 4; j++) {
            float mid = (a + b) * 0.5;
            if (behind(e + v * mid, depthTex, invViewProj, viewProjRot, uv, diff, surface) && diff >= 0.0) b = mid;
            else a = mid;
        }
        if (!behind(e + v * b, depthTex, invViewProj, viewProjRot, uv, diff, surface)) continue;
        // What is there has to be this part (in its box), and to come out at this pixel. (Passing behind the edge of a
        // nearer leg is a crossing as well, but not of a surface.)
        vec4 at = vec4(surface, 1.0);
        vec3 q = vec3(dot(b0, at), dot(b1, at), dot(b2, at));
        if (max(max(abs(q.x), abs(q.y)), abs(q.z)) > 1.0) continue;
        vec4 clip = dstViewProj * vec4(dot(m0, at), dot(m1, at), dot(m2, at), 1.0);
        if (clip.w <= 1.0e-4) continue;
        vec2 landed = (clip.xy / clip.w) * 0.5 + 0.5;
        float err = length((landed - uvDst) * Out.x / Params2.zw);
        // (Coming closer, that much farther off is still it.)
        if (err > clamp((viewProjRot * at).w / clip.w, 1.0, 4.0)) {
            if (err > 12.0) continue;
            steep = true;
        } else steep = false;
        if (!drawnByEntity(uv, depthAt(depthTex, uv), fromB) || nearLocked(mask, uv, flags)) continue;
        if (byItem && !onSide(surface, b0, b1, b2) && inItemBox(surface, fromB, false)) continue; // an item next to it
        found = true;
        t = b;
    }
    if (!found && !exact) return false;
    if (steep) {
        // Coming closer, or turning towards the camera, a pixel of the source covers more than one here. It is still
        // this one, when the ray meets the flat side it is on within that pixel.
        vec3 sx = vec3(0.0), sy = vec3(0.0);
        float bestX = 1.0e9, bestY = 1.0e9;
        for (int k = 0; k < 4; k++) {
            float way = (k & 1) == 0 ? 1.0 : -1.0;
            vec3 there;
            if (!surfaceAt(uv + (k < 2 ? vec2(way * px.x, 0.0) : vec2(0.0, way * px.y)), depthTex, invViewProj, there)) continue;
            vec4 a1 = vec4(there, 1.0);
            if (max(max(abs(dot(b0, a1)), abs(dot(b1, a1))), abs(dot(b2, a1))) > 1.0) continue;
            vec3 to = (there - surface) * way;
            float size = dot(to, to);
            if (k < 2 && size < bestX) { bestX = size; sx = to; }
            if (k >= 2 && size < bestY) { bestY = size; sy = to; }
        }
        vec3 n = cross(sx, sy);
        float slope = dot(n, v);
        if (bestX > 1.0e8 || bestY > 1.0e8 || abs(slope) < 1.0e-12) return false;
        float hit = dot(n, surface - e) / slope;
        vec4 there = viewProjRot * vec4(e + v * hit, 1.0);
        if (there.w <= 1.0e-4) return false;
        vec2 from = ((there.xy / there.w) * 0.5 + 0.5 - uv) / px;
        if (max(abs(from.x), abs(from.y)) > 1.6) return false;
    }
    far = boxFar * t;
    own = exact || partAt(uv, fromB) == id;
    // On a side of the part, but the ray passes beside it: past its edge. (The search is up to a pixel off.)
    if (own && !exact && !meets && onSide(surface, b0, b1, b2)) return false;
    // At the edge of the part, its colour has some of what is next to it (smoothed edges), and that showed as dots and as
    // a second line: from a pixel further in.
    int here = partAt(uv, fromB);
    vec2 inward = vec2(0.0);
    // (Two pixels off, all around, still this part: nowhere near an edge. That is most of them.)
    bool alone = here > 0 && partAt(uv - vec2(2.0 * px.x, 0.0), fromB) == here && partAt(uv + vec2(2.0 * px.x, 0.0), fromB) == here
              && partAt(uv - vec2(0.0, 2.0 * px.y), fromB) == here && partAt(uv + vec2(0.0, 2.0 * px.y), fromB) == here;
    int next = 0; // what is past the edge: another part (from 1), or none
    for (int k = 0; k < 4 && !alone; k++) {
        vec2 way = k < 2 ? vec2(k == 0 ? -1.0 : 1.0, 0.0) : vec2(0.0, k == 2 ? -1.0 : 1.0);
        for (int n = 1; n < 3; n++) {
            vec3 there;
            vec2 at = uv + way * float(n) * px;
            int is = partAt(at, fromB);
            // (Wool right on a leg moves with it, and stays as it was drawn.)
            if (is == here || (is > 0 && surfaceAt(at, depthTex, invViewProj, there)
                    && distance(there, surface) < 0.04 + 0.003 * float(n) * length(surface) && sameMob(pk, is, fromB))) continue;
            // (A dropped item against it: some of the item's colour is in the edge, and must not come along.)
            if (is == 0 && byItem && surfaceAt(at, depthTex, invViewProj, there) && inItemBox(there, fromB, false)
                    && drawnByEntity(at, depthAt(depthTex, at), fromB)) is = 128;
            inward -= way * float(3 - n);
            next = max(next, is);
            break;
        }
    }
    // (Found by the search as well: from further in, those pixels were a row of dark dots along the soft edge.)
    // (Not with another leg behind it now: the bright rim that it has in front of the scenery was a line between the two.)
    bool outline = inward != vec2(0.0) && next == 0 && (exact || (own && centre.x >= 0.0)) && !partBehind(fromB, pk, t);
    if (outline) {
        // Next to scenery: just as the source has it, smooth or blurred. What it is mixed with next to the mob comes along
        // (MOBEDGE), and so do the pixels whose middle is beside the part.
        if (centre.x < 0.0) return false;
        uv = centre;
    } else if (inward != vec2(0.0)) {
        if (exact && cover < 8) edge = 2;
        for (int k = 0; k < 2; k++) {
            vec3 there;
            vec2 to = uv + (k == 0 ? inward : sign(inward)) * px;
            if (partAt(to, fromB) != here || !surfaceAt(to, depthTex, invViewProj, there) || distance(there, surface) > 0.15) continue;
            uv = to;
            break;
        }
    }

    // Filtered only where all of it is this part: at its edge, what is behind it would come along.
    for (int k = 0; k < 4 && !alone && !outline; k++) {
        vec2 near = uv + vec2((k & 1) == 0 ? -0.5 : 0.5, k < 2 ? -0.5 : 0.5) * px;
        float d = depthAt(depthTex, clamp(near, 0.0, 1.0));
        vec4 p = invViewProj * vec4(near * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        if (isSky(d) || p.w <= 1.0e-9 || distance(p.xyz / p.w, surface) > 0.15 || !drawnByEntity(near, d, fromB)) {
            uv = (floor(uv / px) + 0.5) * px;
            break;
        }
    }
    color = sceneColor(world, noHand, mask, uv, flags);
#ifdef LAYERS
    // The scenery right beside the mob, up to a pixel of it: with the ice or glass that is there. (Without, dark dots of what
    // is below the ice, along the mob.)
    withBlocks = !drawnByEntity(uv, depthAt(depthTex, uv), fromB);
    if (withBlocks) color = texture(world, uv).rgb;
    else
#endif
    if (Params.z > 0.0) {
        vec3 blur = sceneColor(world, noHand, mask, uv + vec2(px.x, 0.0), flags)
                  + sceneColor(world, noHand, mask, uv - vec2(px.x, 0.0), flags)
                  + sceneColor(world, noHand, mask, uv + vec2(0.0, px.y), flags)
                  + sceneColor(world, noHand, mask, uv - vec2(0.0, px.y), flags);
        color = colourClamp(color + (color - blur * 0.25) * Params.z);
    }
    color = moveDarkening(color, uv, uvDst);
    return true;
}

#ifdef MOBEDGE
// Right next to a mob, after the world: a real frame has some of the mob there, by its smoothed edge, or as far as a shader
// pack's blur reaches (depth of field: what is out of focus behind the mob takes in some of it). Warped with the scenery that
// stayed behind when the mob moved, and came off it. Here it moves with the mob: from the source, where the mob's nearest
// part was.
void main() {
    bool fromB = boxPart >= 256;
    int pk = boxPart & 255, id = pk % 120 + 1;
    bool useB = Mix.x >= 0.5;
    // Only from the frame nearer in time, unless it does not have the part.
    if (fromB != useB && partRow(fromB, pk, 7).z > 0.5) discard;
    vec3 o = boxEye, s = mix(boxDir, vec3(1.0e-7), lessThan(abs(boxDir), vec3(1.0e-7)));
    vec3 big = 1.0 + boxGrow;
    vec3 lo = min((-big - o) / s, (big - o) / s), hi = max((-big - o) / s, (big - o) / s);
    float t0 = max(max(lo.x, lo.y), lo.z), t1 = min(min(hi.x, hi.y), hi.z);
    // Once a pixel: from the front of the box, or its back with the camera in it.
    if (t0 > 0.0 ? abs(t0 - 1.0) > abs(t1 - 1.0) : abs(t0 - 1.0) < abs(t1 - 1.0)) discard;
    lo = min((-boxSize - o) / s, (boxSize - o) / s);
    hi = max((-boxSize - o) / s, (boxSize - o) / s);
    float into = max(max(lo.x, lo.y), lo.z), out1 = min(min(hi.x, hi.y), hi.z);
    if (into <= out1) discard; // on the part itself
    // How far beside it: by how much the box has to grow for the ray to meet it.
    float a = 0.0, b = 1.0, t = 0.5 * (into + out1);
    for (int i = 0; i < 5; i++) {
        float m = 0.5 * (a + b);
        vec3 size = mix(boxSize, big, m);
        vec3 l = min((-size - o) / s, (size - o) / s), h = max((-size - o) / s, (size - o) / s);
        float x = max(max(l.x, l.y), l.z), y = min(min(h.x, h.y), h.z);
        if (x <= y) {
            b = m;
            t = 0.5 * (x + y);
        } else a = m;
    }
    if (t <= 0.0) discard;
    float beside = b * HALO; // pixels, of 1080 down the screen
    // There in the source, and the spot of the part nearest to it.
    vec4 b0 = partRow(fromB, pk, 0), b1 = partRow(fromB, pk, 1), b2 = partRow(fromB, pk, 2);
    vec4 m0 = partRow(fromB, pk, 3), m1 = partRow(fromB, pk, 4), m2 = partRow(fromB, pk, 5);
    vec3 e = eye - vec3(m0.w, m1.w, m2.w), v = boxPoint - eye;
    e = e.x * m0.xyz + e.y * m1.xyz + e.z * m2.xyz;
    v = v.x * m0.xyz + v.y * m1.xyz + v.z * m2.xyz;
    mat3 fromBox = inverse(transpose(mat3(b0.xyz, b1.xyz, b2.xyz)));
    vec3 q = o + s * t, off = vec3(b0.w, b1.w, b2.w);
    mat4 toSource = fromB ? BViewProjRot : AViewProjRot;
    vec4 c = toSource * vec4(e + v * t, 1.0), n = toSource * vec4(fromBox * (clamp(q, -boxSize, boxSize) - off), 1.0);
    if (c.w <= 1.0e-4 || n.w <= 1.0e-4) discard;
    vec2 uv = (c.xy / c.w) * 0.5 + 0.5, edgeUv = (n.xy / n.w) * 0.5 + 0.5;
    vec2 px = 1.0 / vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    vec2 way = (uv - edgeUv) / px;
    if (offscreen(uv) || dot(way, way) < 1.0e-4) discard;
    way = normalize(way) * px;
    // Not next to another part, or where the part's edge was hidden.
    // (Right at the edge its marked pixels reach a bit over it: they are drawn here, the part itself left them out.)
    int there = partAt(uv, fromB);
    bool rim = there == id && beside < 1.5;
    if (!rim && (there != 0 || (partAt(edgeUv - way, fromB) != id && partAt(edgeUv - way * 2.0, fromB) != id))) discard;
    vec4 flags = fromB ? BFlags : AFlags;
    if (fromB ? nearLocked(MaskB, uv, flags) : nearLocked(MaskA, uv, flags)) discard;
    vec3 color = fromB ? sceneColor(WorldB, NoHandB, MaskB, uv, flags) : sceneColor(WorldA, NoHandA, MaskA, uv, flags);
    // How much of the mob is in it: between the mob's own colour and the scenery's further out.
    float reach = HALO / (1080.0 * px.y);
    vec2 past = edgeUv + way * (reach + 2.0);
    float amount = 1.0 - smoothstep(1.2, 2.6, beside);
    if (!offscreen(past) && partAt(past, fromB) == 0) {
        vec3 mob = plainWorld(fromB, edgeUv - way * 2.0), scenery = plainWorld(fromB, past);
        vec3 between = mob - scenery;
        float all = dot(between, between);
        // (Only what has some of the mob in it: the scenery right beside it, taken along, was a line around the mob in front of
        // something else.)
        if (all > 8.0e-3) amount *= smoothstep(0.2, 0.5, dot(color - scenery, between) / all);
        if (all > 8.0e-3 && beside > 1.2) {
            // It gets less and less further out. Something else there (a post, the end of a wall) does not, or it is not the
            // mob's colour, or the scenery is not the same all over.
            float here = dot(color - scenery, between) / all;
            float nearer = dot(plainWorld(fromB, mix(edgeUv, uv, 0.55)) - scenery, between) / all;
            float further = dot(plainWorld(fromB, mix(uv, past, 0.4)) - scenery, between) / all;
            vec2 past2 = past + way * reach * 0.6;
            vec3 other = offscreen(past2) || partAt(past2, fromB) != 0 ? scenery : plainWorld(fromB, past2);
            float even = 1.0 - smoothstep(0.05, 0.15, max(distance(other, scenery) / sqrt(all), abs(further) - max(here, 0.0)));
            float blur = smoothstep(0.05, 0.2, here) * smoothstep(-0.02, 0.06, nearer - here) * (1.0 - smoothstep(0.55, 0.75, here));
            amount = max(amount, blur * even);
        }
    }
    if (rim) amount = 1.0;
    amount *= 1.0 - smoothstep(0.7, 1.0, b);
    if (amount < 0.02) discard;
    vec4 clip = (fromB ? BDstViewProj : ADstViewProj) * vec4(boxPoint, 1.0);
    vec2 uvDst = (clip.xy / clip.w) * 0.5 + 0.5;
    float far = clip.w * t;
    if (sceneryInFront(uvDst, eye, (boxPoint - eye) / clip.w, far, partRow(fromB, pk, 7).w > 0.5, fromB)) discard;
    if (useB ? fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true) : fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false)) discard;
    color = moveDarkening(color, uv, uvDst);
    if (Params.w > 0.5) color = debugColor(color, fromB ? R_FLOW : R_MEMORY);
    fragColor = vec4(color * dim, 1.0) * amount;
    // In front of the world, behind every mob.
    gl_FragDepth = 0.251 + 0.008 * amount;
}
#else
void main() {
    bool fromB = boxPart >= 256;
    int pk = boxPart & 255;
    vec4 clip = (fromB ? BDstViewProj : ADstViewProj) * vec4(boxPoint, 1.0);
    vec2 uvDst = (clip.xy / clip.w) * 0.5 + 0.5;
    // The other frame only adds what the one nearer in time could not see.
    bool useB = Mix.x >= 0.5;
    // (Along the screen the ray changes evenly, by its length at one block's depth.)
    vec3 ray = boxDir / clip.w;
    vec3 rayX = dFdx(ray) * clip.w, rayY = dFdy(ray) * clip.w;
    vec2 middle = vec2(0.0);
    int twin = fromB == useB ? -1 : int(partRow(fromB, pk, 7).z) - 1; // the same part there
    if (twin >= 0) {
        // In plain sight there right from where the ray enters the box: no need to look for the surface.
        vec3 e, v;
        float t0, t1;
        if (!boxRay(fromB, pk, e, v, t0, t1) || !hiddenInMain(useB, twin, otherEye + (boxPoint - eye) * t0, -0.1)) discard;
        // Nor where the box as the model has it is met right on the part, as that frame shows it: that is most of them.
        vec3 s = mix(boxDir, vec3(1.0e-7), lessThan(abs(boxDir), vec3(1.0e-7)));
        vec3 lo = min((-boxSize - boxEye) / s, (boxSize - boxEye) / s), hi = max((-boxSize - boxEye) / s, (boxSize - boxEye) / s);
        float into = max(max(lo.x, lo.y), lo.z);
        if (into > 0.0 && into <= min(min(hi.x, hi.y), hi.z) && !hiddenInMain(useB, twin, otherEye + (boxPoint - eye) * into, 0.03)) discard;
    }
    int cover = covered(rayX, rayY, middle);
    vec3 toward = cover > 0 && cover < 8 ? rayX * middle.x + rayY * middle.y : vec3(0.0);
    vec3 color;
    float far;
    bool own;
    int edge;
    bool seen = fromB
            ? mobFrom(pk, uvDst, clip.w, WorldB, DepthB, MaskB, NoHandB, BInvViewProj, BDstViewProj, BViewProjRot, BFlags, true, cover, toward, color, far, own, edge)
            : mobFrom(pk, uvDst, clip.w, WorldA, DepthA, MaskA, NoHandA, AInvViewProj, ADstViewProj, AViewProjRot, AFlags, false, cover, toward, color, far, own, edge);
    if (!seen) discard;
    if (twin >= 0 && !hiddenInMain(useB, twin, otherEye + (boxPoint - eye) * (far / clip.w), 0.03)) discard;
    // What is in front of it, the main frame may know better than the one that had the mob there: both are asked.
    for (int k = 0; k < (fromB == useB ? 1 : 2); k++) {
        if (sceneryInFront(uvDst, k == 0 ? eye : otherEye, (boxPoint - eye) / clip.w, far, partRow(fromB, pk, 7).w > 0.5, k == 0 ? fromB : useB)) discard;
    }
    // The GUI and the held item stay, from the frame that decides those.
    if (useB ? fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true) : fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false)) discard;
    if (Params.w > 0.5) color = debugColor(color, fromB ? R_FLOW : R_MEMORY);
    else if (Params.y > 0.5) color = mix(color, vec3(1.0, 0.0, 1.0), 0.15);
    fragColor = vec4(color * dim, 1.0);
    // The nearest part shows. The same spot from both frames: the one nearer in time.
    // (0.7 and up: in front of the world, see worldtriangle.vsh.)
    // What another part drew, in the box of this one as well, only where nothing else is known.
    // (Nor the edge of a part over another one of the same mob: that is drawn over it later. Where the other turns out not to
    // be known there, it stays, and the background does not show through.)
    own = own && edge == 0;
    // (0.26 and up: still in front of the world.)
    gl_FragDepth = uintBitsToFloat(floatBitsToUint((own ? 0.7 : edge == 3 ? 0.26 : 0.4) + (edge == 3 ? 0.13 : 0.3) / (1.0 + far + (fromB == useB ? 0.0 : 0.04) - 5.0e-5 * float(pk))) & ~1u | (withBlocks ? 1u : 0u)); // (see drawnFar)
}
#endif
#elif defined(LAYER)
// The translucent blocks of a real frame (splitlayers.fsh), bound in place of the world without the held item, and
// the depth with them in it, in place of the opaque world's. Drawn over the finished generated frame.
//
#ifdef FILL
vec2 missed = vec2(-9.0); // where layerAt last found the wrong thing, and in which source
bool missedB = false;

float missedDepth() {
#ifdef INTERPOLATE
    if (missedB) return depthAt(DepthB, missed);
#endif
    return depthAt(DepthA, missed);
}

// Behind a mob or a particle in every source: the blocks right beside it. (Nothing, and the dark ground below ice showed
// there.) Beside it is what comes first that no mob or particle drew: no block there, no block here.
vec4 besideLoose() {
    ivec2 size = textureSize(NoHandA, 0);
    vec4 sum = vec4(0.0); // a: how many
    float alpha = 0.0;
    // (All around at every distance, the nearest most: one pixel alone is mostly the ice's or glass's own pattern, and by the
    // first distance that has any it changed at once from one spot to the next.)
    for (int i = 0; i < 48; i++) {
        float turn = 0.78539816 * float(i & 7), away = float(2 << (i >> 3));
        vec2 uv = missed + vec2(cos(turn), sin(turn)) * away / vec2(size);
        if (offscreen(uv)) continue;
        ivec2 p = ivec2(uv * vec2(size));
        vec4 c;
#ifdef KNOWNBITS
        if (bitAt(uv, missedB)) continue;
#endif
#ifdef INTERPOLATE
        if (missedB) {
            c = texelFetch(NoHandB, p, 0);
            if (c.a <= 0.0 && drawnByEntity(uv, texelFetch(DepthB, p, 0).r, true)) continue;
        } else
#endif
        {
            c = texelFetch(NoHandA, p, 0);
            if (c.a <= 0.0 && drawnByEntity(uv, texelFetch(DepthA, p, 0).r, false)) continue;
        }
        float w = 1.0 / away;
        sum += vec4(c.rgb, 1.0) * w;
        alpha += c.a * w;
    }
    return sum.a > 0.0 ? vec4(sum.rgb, alpha) / sum.a : vec4(0.0);
}
#endif

vec3 loosePicture(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return texelFetch(WorldB, clamp(ivec2(uv * vec2(textureSize(WorldB, 0))), ivec2(0), textureSize(WorldB, 0) - 1), 0).rgb;
#endif
    return texelFetch(WorldA, clamp(ivec2(uv * vec2(textureSize(WorldA, 0))), ivec2(0), textureSize(WorldA, 0) - 1), 0).rgb;
}

#ifdef DRAWN
// The motion of the mob part that drew a source pixel, by the mark it has: no walk through all mobs (entityMotion). False: none.
bool markedMotion(vec2 uv, vec3 pos, bool fromB, out vec3 motion) {
    motion = vec3(0.0);
    int mark = partAt(uv, fromB);
    if (mark < 1 || mark > 120) return false;
    vec4 p = vec4(pos, 1.0);
    // (The numbers start again at 120: the one of them that the point is on.)
    for (int k = mark - 1; k < 256; k += 120) {
        vec3 q = vec3(dot(partRow(fromB, k, 0), p), dot(partRow(fromB, k, 1), p), dot(partRow(fromB, k, 2), p));
        if (max(max(abs(q.x), abs(q.y)), abs(q.z)) > 1.02) continue;
        motion = vec3(dot(partRow(fromB, k, 3), p), dot(partRow(fromB, k, 4), p), dot(partRow(fromB, k, 5), p)) - pos;
        return true;
    }
    return false;
}
#endif

float blockFar = 1.0e9; // set by layerAt: how far away the block it found is in the output

#ifdef DRAWN
// How far away the mob is that is drawn at this output pixel already (MOB). -1: none. -2: a particle (BITS), or right beside a
// mob: with the ice or glass there in its colour.
float drawnFar() {
    float z = texelFetch(Drawn, ivec2(gl_FragCoord.xy), 0).r;
    if (z <= 0.2601) return -1.0;
    if ((floatBitsToUint(z) & 1u) != 0u) return -2.0;
    float part = z > 0.7 ? (z - 0.7) / 0.3 : z > 0.4 ? (z - 0.4) / 0.3 : (z - 0.26) / 0.13;
    return 1.0 / max(part, 1.0e-5) - 1.0;
}
#endif

// Which spot of the source's layer is at output pixel uvDst: the search of warp(), by the surfaces' own depth.
#ifdef KNOWNBITS
// Whether a mob or a particle is right beside that spot of a source: its smooth edge gave the block there some of its colour.
bool mobBeside(vec2 uv, bool fromB) {
    vec2 px = 1.0 / vec2(fromB ? textureSize(DepthB, 0) : textureSize(DepthA, 0));
    for (int k = 0; k < 8; k++) {
        vec2 way = k < 4 ? vec2(k < 2 ? float(k * 2 - 1) : 0.0, k < 2 ? 0.0 : float(k * 2 - 5)) : vec2(float((k & 1) * 2 - 1), float((k & 2) - 1));
        vec2 to = uv + way * px * 2.0;
        int n = int((fromB ? textureLod(MaskB, to, 0.0).r : textureLod(MaskA, to, 0.0).r) * 255.0 + 0.5);
        if (n > 0 && n != 123 && n != 128 && n != 251 && n != 255) return true;
    }
    return false;
}
#endif

vec3 pictureAt(bool fromB, vec2 uv);

// found: false where the source does not have the spot (hidden behind something nearer, or off its screen).
// under: the spot of the source that belongs here, where the held item hides it or it is off the screen (x -9: none).
// smear: how much of a shader pack's smear of the held item came along with it (as in warp(): slow, it is not seen).
vec4 layerAt(vec2 uvDst, sampler2D layer, sampler2D depthTex, sampler2D mask, mat4 invViewProj, mat4 dstViewProj,
             mat4 viewProjRot, vec4 flags, bool fromB, out bool found, out float smear, out vec2 under) {
    bool useDepth = flags.w > 0.5;
    ivec2 size = textureSize(layer, 0);
    vec2 screen = Out.x / Params2.zw;
    vec3 sky = projectDirection(uvDst, viewProjRot);
    bool skyBehind = sky.z < 0.5;
    found = false;
    under = vec2(-9.0);
    vec2 exact = uvDst, hit = uvDst, miss = skyBehind ? uvDst : sky.xy;
    float hitNear = -2.0, missNear = 2.0;
    bool hitBlock = !useDepth, hitLoose = false;
    vec2 beyond = skyBehind ? vec2(-9.0) : clamp(sky.xy, -1.0, 2.0);
    if (!useDepth) {
        found = !skyBehind;
        hit = sky.xy;
    }
    for (int chain = skyBehind ? 1 : 0; chain < 3 && useDepth; chain++) {
        vec2 uv = chain == 0 ? sky.xy : uvDst;
        if (chain == 2) {
            // No block found. The edge of a pane close by moves far, and both of those are past it (it lost its frame
            // against the sky): from the block around here that comes nearest to this pixel.
            // Or one was found, but another may be in front of it (a slime block right beside the camera, a pane behind that):
            // only what is a good deal nearer, in larger steps.
            bool second = found && hitBlock;
            // The camera's move says on which line in this source the spot is, by how far away it is: along that one, from
            // near to far. (A few spots around the pixel missed a thin frame: only pieces of it were there.)
            vec2 ndc = uvDst * 2.0 - 1.0;
            vec4 a = DstInvViewProjRot * vec4(ndc, 1.0, 1.0), b = DstInvViewProjRot * vec4(ndc, 0.5, 1.0);
            vec3 near = Params2.x > 0.5 ? a.xyz / a.w : b.xyz / b.w;
            vec3 dir = normalize(Params2.x > 0.5 ? b.xyz / b.w - near : a.xyz / a.w - near);
            vec4 eye = DstInvViewProjRot * dstViewProj[3];
            vec4 c0 = viewProjRot * vec4(near - eye.xyz / eye.w, 1.0), c1 = viewProjRot * vec4(dir, 0.0);
            if (c1.w < 1.0e-4) break;
            vec4 c = c1 + c0 * 0.01;
            float perQ = c.w > 1.0e-4 ? length((c.xy / c.w - c1.xy / c1.w) * 0.5 / Params2.zw) * 100.0 : 400.0;
            float last = min(128.0, 1.0 * perQ), pace = 4.0;
            float first = second ? 1.3 * dot(vec3(dstViewProj[0].w, dstViewProj[1].w, dstViewProj[2].w), dir) / max(blockFar, 0.01) * perQ : 0.0, least = second ? 8.0 : 4.0;
            if (last < max(1.0, first + (second ? least : 0.0))) break;
            bool on = false;
            // (In larger steps where it is close by and moves far.)
            for (float px = last; px > first && !on; px -= pace) {
                pace = max(least, px / 8.0);
                float q = px / perQ;
                c = c1 + c0 * q;
                vec2 to = (c.xy / c.w) * 0.5 + 0.5;
                if (c.w < 1.0e-4 || offscreen(to) || texelFetch(layer, ivec2(to * vec2(size)), 0).a <= 0.0) continue;
                float d = depthAt(depthTex, to);
                if (isSky(d)) continue;
                float off = q - c.w * (invViewProj * vec4(to * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w;
                if (abs(off) * perQ > pace) continue;
                on = true;
                uv = to;
            }
            if (!on) break;
        }
        bool onItem = false;
        for (int i = 0; i < 6; i++) {
            vec2 uvc = clamp(uv, 0.0, 1.0);
            float d = depthAt(depthTex, uvc);
            bool far = isSky(d);
            if (far && skyBehind) break;
            vec2 landed;
            float away = 1.0e9;
            bool block = false, loose = false;
            if (far) landed = uvDst + (uvc - sky.xy);
            else {
                vec4 p = invViewProj * vec4(uvc * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
                if (abs(p.w) < 1.0e-12) break;
                vec3 pos = p.xyz / p.w;
                // A mob in front of the blocks hides them where it is in the output. (The blocks themselves are in
                // no mob, only sometimes in the padded box around one.)
                block = texelFetch(layer, clamp(ivec2(uvc * vec2(size)), ivec2(0), size - 1), 0).a > 0.0;
                #ifdef KNOWNBITS
                // (A marked particle is never taken as it is, below: no need to look for the mob it could be on.)
                if (!block && !heldAt(mask, uvc, flags) && !bitAt(uvc, fromB) && drawnByEntity(uvc, d, fromB)) {
#else
                if (!block && !heldAt(mask, uvc, flags) && drawnByEntity(uvc, d, fromB)) {
#endif
                    vec3 motion;
#ifdef DRAWN
                    if (markedMotion(uvc, pos, fromB, motion)) onPart = true;
                    else
#endif
                    motion = entityMotion(pos, fromB, 1.0);
                    pos += motion;
                    // In no mob's box: a particle.
                    loose = !onPart && !atRest && motion == vec3(0.0) && (fromB ? EntCount.w : EntCount.z) > 0.5;
                }
                vec4 clip = dstViewProj * vec4(pos, 1.0);
                if (clip.w <= 1.0e-6) break;
                away = clip.w;
                landed = (clip.xy / clip.w) * 0.5 + 0.5;
            }
            float err = length((landed - uvDst) * screen);
            float near = far ? -1.0 : nearness(d);
            // (By one step from the border: the search itself runs off, the depth there stays the same.)
            if (offscreen(uv)) beyond = clamp(uvc + uvDst - landed, -1.0, 2.0);
            // (With a shader pack, what is behind the held item is not in this source.)
            bool gone = false;
#ifdef KNOWNBITS
            gone = bitAt(uvc, fromB); // (what is behind it is not in this source, and the blocks right beside it have some of its colour)
#endif
            if (err < 1.0 && !gone && (block || !nearLocked(mask, uvc, flags))) {
                if (near > hitNear) {
                    hitNear = near;
                    // The rest of the way too: a match is up to a pixel off, and an edge read a fraction of a pixel
                    // off here and not there came out as a second, faint line along it.
                    hit = block ? uvc + uvDst - landed : uvc;
                    exact = block ? uvc : uvc + uvDst - landed;
                    hitBlock = block;
                    blockFar = away;
                    hitLoose = loose;
                    found = true;
                }
            } else {
                if (err >= 1.0 && near < missNear) {
                    missNear = near;
                    miss = uvc;
                }
                // Where it first comes upon the item: from there on it follows the item's own depth. From straight below
                // the pixel rather than by the turn alone: that step knows how far away the ice is.
                if (!block && uvc == uv && !onItem && nearLocked(mask, uvc, flags)) {
                    under = uvc;
                    onItem = true;
                }
            }
            if (far || err < 0.05) break;
            uv += uvDst - landed;
        }
    }
    float own = -1.0; // the layer's alpha there, unfiltered
    // (On the edge of something in front of a block, a match up to a pixel off can be on the wrong one of the two.)
    if (found && useDepth && !offscreen(exact) && !offscreen(hit)) {
        own = texelFetch(layer, clamp(ivec2(hit * vec2(size)), ivec2(0), size - 1), 0).a;
        if (own <= 0.0 && (hitBlock || texelFetch(layer, clamp(ivec2(exact * vec2(size)), ivec2(0), size - 1), 0).a > 0.0)) {
            hit = exact;
            hitBlock = true;
            hitLoose = false;
            float d = depthAt(depthTex, hit);
            hitNear = nearness(d);
            own = texelFetch(layer, clamp(ivec2(hit * vec2(size)), ivec2(0), size - 1), 0).a;
#ifdef DRAWN
            // (As far away as the block is, not as what is right beside it: the ice behind a leg was laid over the leg's edge.)
            vec4 p = invViewProj * vec4(hit * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
            if (!isSky(d) && p.w > 1.0e-9) blockFar = (dstViewProj * vec4(p.xyz / p.w, 1.0)).w;
#endif
        }
    }
#ifdef DRAWN
    // (Nor is a block in front of what was found, when that is not a block: some of one is in its smoothed edge.)
    if (found && useDepth && !hitBlock) blockFar = 1.0e9;
#endif
    vec2 at = found ? hit : miss;
    if (offscreen(at)) found = false;
    at = clamp(at, 0.0, 1.0);
#ifdef FILL
    if (!found) {
        missed = at;
        missedB = fromB;
    }
#endif
    // Filtered on a block, so that its edges are smooth. What is no block has no layer, whatever is next to it.
    smear = found && taintedAt(mask, at, uvDst, flags)
            ? smoothstep(4.0, 14.0, length((at - uvDst) / Params2.zw) * 1080.0 * Params2.w) : 0.0;
    // The item's own smooth edge is in the few pixels right beside it: carried along, a dark line around the item.
    if (found && flags.y > 0.5 && textureLod(mask, at, 0.0).g > 0.2) smear = max(smear, smoothstep(0.5, 2.0, length((at - uvDst) / Params2.zw)));
    // (Not filtered right beside the held item either: the layer is empty below it, and that made a dark line.)
    bool beside = flags.y > 0.5 && textureLod(mask, at, 0.0).a > 0.0;
    vec4 c = found && hitBlock && !beside ? textureLod(layer, at, 0.0)
                                          : texelFetch(layer, clamp(ivec2(at * vec2(size)), ivec2(0), size - 1), 0);
    // Nor with what is in front of the block there (a mob, a particle): the layer is empty on it, and that left a thin dark
    // line along it. (The edge of a pane itself stays smooth: past it is nothing nearer.)
    if (hitBlock && found && !beside && own >= 0.0 && abs(own - c.a) > 0.04) {
        vec2 corner = at * vec2(size) - 0.5, part = fract(corner);
        float gone = 0.0;
        for (int k = 0; k < 4; k++) {
            ivec2 p = clamp(ivec2(floor(corner)) + ivec2(k & 1, k >> 1), ivec2(0), size - 1);
            if (texelFetch(layer, p, 0).a <= 0.0 && nearness(texelFetch(depthTex, p, 0).r) > hitNear * 1.01) {
                gone += ((k & 1) == 0 ? 1.0 - part.x : part.x) * (k < 2 ? 1.0 - part.y : part.y);
            }
        }
        if (gone > 0.0 && gone < 0.99) c /= 1.0 - gone;
    }
    if (beside && hitBlock && c.a <= 0.0) found = false;
    // Beside the edge of a block: the world behind is read smoothly there, with some of what is below the ice in it, and no ice
    // over that: dark dashes along the edge. The finished picture has it right.
    if (found && !hitBlock && !hitLoose && !beside && own == 0.0 && smear <= 0.0
            && max(textureLod(layer, at, 0.0).a, textureLod(layer, exact, 0.0).a) > 0.004) {
        c = vec4(pictureAt(fromB, exact), 1.0);
    }
    // A particle in front of the blocks: drawn here, with them. The world below them has it at its own place (moved by the
    // optical flow, or not at all), and the hole that it left in the blocks showed the dark ground there: black edges.
    if (found && hitLoose && smear <= 0.0) {
        for (int k = 0; k < 12; k++) {
            // (Further out diagonally: from the middle of a star, straight on is the star itself.)
            ivec2 way = (k & 1) == 0 ? ivec2(1 - (k & 2), 0) : ivec2(0, 1 - (k & 2));
            if (k >= 4) way = ivec2(way.x + way.y, way.y - way.x);
            if (texelFetch(layer, clamp(ivec2(at * vec2(size)) + way * (k < 4 ? 6 : k < 8 ? 20 : 60), ivec2(0), size - 1), 0).a <= 0.0) continue;
            c = vec4(loosePicture(fromB, at), 1.0);
            break;
        }
    }
    if (found) under = at;
    else if (under.x < -8.0 && beyond.x > -8.0 && offscreen(beyond)) under = beyond;
    return vec4(moveDarkening(c.rgb, at, uvDst), c.a);
}

// Whether that source has the world there, and nothing of the held item in it.
bool layerClean(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return !(BFlags.y > 0.5 && max(textureLod(MaskB, uv, 0.0).g, textureLod(MaskB, uv, 0.0).b) > 0.5);
#endif
    return !(AFlags.y > 0.5 && max(textureLod(MaskA, uv, 0.0).g, textureLod(MaskA, uv, 0.0).b) > 0.5);
}

vec3 pictureAt(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return textureLod(WorldB, uv, 0.0).rgb;
#endif
    return textureLod(WorldA, uv, 0.0).rgb;
}

vec4 blockAt(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return textureLod(NoHandB, uv, 0.0);
#endif
    return textureLod(NoHandA, uv, 0.0);
}

#ifdef INTERPOLATE
const int SOURCES = 2;
#else
const int SOURCES = 1;
#endif

#if defined(FILL) && !defined(INTERPOLATE)
// Nothing is known here, and the block comes from some other spot of it: how much brighter the block is at this place of the
// screen than there. (What water and ice mirror stays about in place: water close by came out far too bright.)
float brighterThan(vec2 from) {
    vec2 bright = vec2(0.0);
    float n = 0.0;
    for (int k = 0; k < 8; k++) {
        float turn = 2.3999632 * float(k), r = 12.0 * sqrt(float(k) + 0.5);
        vec2 by = vec2(cos(turn), sin(turn)) * r * Params2.zw, here = texCoord + by, there = from + by;
        if (offscreen(here) || offscreen(there) || !layerClean(false, here) || !layerClean(false, there)) continue;
        vec4 one = blockAt(false, here), two = blockAt(false, there);
        if (one.a <= 0.0 || two.a <= 0.0) continue;
        bright += vec2(dot(one.rgb, vec3(0.299, 0.587, 0.114)), dot(two.rgb, vec3(0.299, 0.587, 0.114)));
        n += 1.0;
    }
    return mix(1.0, clamp(bright.x / max(bright.y, 0.01), 0.25, 1.0), smoothstep(1.0, 5.0, n));
}
#endif

// Whether a mob or a particle is there, in front of the blocks: it says nothing about what is behind it.
bool looseAt(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return BFlags.w > 0.5 && drawnByEntity(uv, depthAt(DepthB, uv), true);
#endif
    return AFlags.w > 0.5 && drawnByEntity(uv, depthAt(DepthA, uv), false);
}

// Behind the held item in every source, or off its screen: the finished picture from around the item, the nearest most
// (as besideItem does for the world behind the blocks), or from this side of the border as in a mirror (pastBorder).
// The picture and not the layer alone: that one and the world below it, each made up by itself, did not fit together,
// and the dark ground below the ice showed. False: neither is why it is not there.
// Where some of what is around has a block and some has none, the spot is of the kind that is nearer, and made from what
// is around of that kind alone: the average of ice and sand is neither.
// (Where that differs much, its average is none of it: the layer alone, over the world behind.)
// change: how much the picture right beside the item differs from what the memory has right inside it (a: weight). With
// seen, the spot itself is in the memory, and only that is looked for.
bool pictureBeside(bool fromB, vec2 uvDst, vec2 under, bool seen, out vec4 made, out vec4 change) {
    change = vec4(0.0);
    vec4 with = vec4(0.0), without = vec4(0.0); // sums of the picture: where a block is, and where none is; a: weights
    made = vec4(0.0);
#ifndef INTERPOLATE
    // (Between two frames, the other one mostly has it.)
    if (under.x > -8.0 && offscreen(under)) {
        vec2 border = clamp(under, 0.0, 1.0), from = 2.0 * border - under;
        if (offscreen(from) || !layerClean(fromB, from)) return false;
        made = vec4(moveDarkening(pictureAt(fromB, from), from, uvDst), 1.0);
        return true;
    }
#endif
    vec3 sky = projectDirection(uvDst, AViewProjRot);
#ifdef INTERPOLATE
    if (fromB) sky = projectDirection(uvDst, BViewProjRot);
#endif
    bool turned = sky.z > 0.5 && !offscreen(sky.xy) && !layerClean(fromB, sky.xy);
    // Where the item hides it: by the turn alone, or where the search ended on it, or straight below the pixel.
    // (Between two frames the turn is most of it. Low latency looks further ahead: the search first.)
#ifdef INTERPOLATE
    if (turned) under = sky.xy;
    else if (under.x < -8.0 || layerClean(fromB, under)) under = uvDst;
#else
    if (under.x < -8.0 || layerClean(fromB, under)) under = turned ? sky.xy : uvDst;
#endif
    if (layerClean(fromB, under)) return false;
    vec2 squares = vec2(0.0);
    // The plane through "has a block" (1) and "has none" (-1), by weighted least squares.
    vec3 flagSum = vec3(0.0), atSum = vec3(0.0), square = vec3(0.0); // (x, y, 1) * flag; (x, y, 1); xx, xy, yy
    for (int k = 0; k < 8; k++) {
        float angle = float(k) * 0.78539816, hidden = 0.0, d = 0.004;
        vec2 dir = vec2(cos(angle) * Params2.z / Params2.w, sin(angle)); // one screen height long
        for (int i = 0; i < 12; i++) {
            if (offscreen(under + dir * d)) break;
            if (!layerClean(fromB, under + dir * d)) {
                hidden = d;
                d *= 1.5;
                continue;
            }
            for (int j = 0; j < 5; j++) {
                float mid = (hidden + d) * 0.5;
                if (layerClean(fromB, under + dir * mid)) d = mid; else hidden = mid;
            }
            vec2 side = vec2(-sin(angle) * Params2.z / Params2.w, cos(angle)) * d * 0.35;
            float weight = 1.0 / (d * d);
#if defined(MEMORY) && !defined(INTERPOLATE)
            // (Three spots wide: one pixel's difference is mostly the ground's own pattern.)
            for (int j = -1; j <= 1; j++) {
                vec2 out3 = under + dir * (d + 0.002) + side * float(j) * 1.0, in3 = under + dir * hidden * 0.98 + side * float(j) * 1.0;
                if (offscreen(out3) || offscreen(in3) || !layerClean(fromB, out3) || layerClean(fromB, in3)) continue;
                vec4 there = memoryTexel(in3, vec2(textureSize(Memory, 0)));
                if (there.a < 0.0) continue;
                change += vec4(pictureAt(fromB, out3) - there.rgb, 1.0) * weight;
            }
            if (seen) break;
#endif
            // Which kind is where, further out as well: right beside the item alone, a border has no direction.
            for (int j = 0; j < 6; j++) {
                vec2 at = dir * (d + 0.006 + 0.02 * float(j));
                if (offscreen(under + at) || !layerClean(fromB, under + at)) continue;
                float flag = blockAt(fromB, under + at).a > 0.0 ? 1.0 : -1.0;
                if (flag < 0.0 && looseAt(fromB, under + at)) continue;
                float w = 1.0 / (length(at) + 0.02) / (length(at) + 0.02);
                at.x *= Params2.w / Params2.z;
                flagSum += vec3(at, 1.0) * flag * w;
                atSum += vec3(at, 1.0) * w;
                square += vec3(at.x * at.x, at.x * at.y, at.y * at.y) * w;
            }
            for (int j = 0; j < 4; j++) {
                float s = float(j) * 0.6666667 - 1.0;
                vec2 from = under + dir * (d + min(d, 0.015) * (1.0 + 1.5 * abs(s))) + side * s;
                if (offscreen(from) || !layerClean(fromB, from)) continue;
                vec4 block = blockAt(fromB, from);
                if (block.a <= 0.0 && looseAt(fromB, from)) continue;
                vec3 c = moveDarkening(pictureAt(fromB, from), from, uvDst);
                float bright = dot(c, vec3(0.299, 0.587, 0.114));
                if (block.a <= 0.0) {
                    without += vec4(c, 1.0) * weight;
                    squares.y += bright * bright * weight;
                    continue;
                }
                with += vec4(c, 1.0) * weight;
                squares.x += bright * bright * weight;
                made += vec4(moveDarkening(block.rgb, from, uvDst), block.a) * weight;
            }
            break;
        }
    }
    if (with.a + without.a <= 0.0) return false;
    float share = with.a / (with.a + without.a), side = share * 2.0 - 1.0;
    if (share > 0.0 && share < 1.0 && atSum.z > 0.0) {
        vec2 mid = atSum.xy / atSum.z;
        float flag = flagSum.z / atSum.z;
        vec3 spread = square / atSum.z - vec3(mid.x * mid.x, mid.x * mid.y, mid.y * mid.y);
        vec2 slope = flagSum.xy / atSum.z - mid * flag;
        spread.xz += 0.1 * (spread.x + spread.z) + 1.0e-9; // samples all in a line say nothing across it
        slope = vec2(spread.z * slope.x - spread.y * slope.y, spread.x * slope.y - spread.y * slope.x) / (spread.x * spread.z - spread.y * spread.y);
        side = mix(side, flag - dot(slope, mid), 0.6);
    }
    side = smoothstep(-0.1, 0.1, side); // 1: a block here
    vec3 luma = vec3(0.299, 0.587, 0.114);
    vec2 weights = max(vec2(with.a, without.a), vec2(1.0e-9));
    with.rgb /= weights.x;
    without.rgb /= weights.y;
    vec2 mean = vec2(dot(with.rgb, luma), dot(without.rgb, luma));
    vec2 varied = max(squares / weights - mean * mean, vec2(0.0)), mixed = smoothstep(vec2(0.03), vec2(0.06), sqrt(varied));
    // (Beside a block, the world behind has the spot made up from below the block too, which is often dark.)
    mixed.y *= 1.0 - clamp(share * 8.0, 0.0, 1.0);
    made = mix(mix(vec4(without.rgb, 1.0), vec4(0.0), mixed.y), mix(vec4(with.rgb, 1.0), made / weights.x, mixed.x), side);
    return true;
}

#if defined(FILL) && defined(INTERPOLATE)
// Where the held item hides a spot in one real frame, it comes from the other. Ice shines a little differently there, and
// it was a pale patch in the shape of the item: how much the two differ right beside the item, the nearest most.
// under: where the spot is hidden in the one frame, other: where the other frame has it.
vec4 besideDiffers(bool fromB, vec2 under, vec2 other) {
    vec4 sum = vec4(0.0);
    float total = 0.0, squares = 0.0;
    for (int k = 0; k < 8; k++) {
        float angle = float(k) * 0.78539816, hidden = 0.0, d = 0.004;
        vec2 dir = vec2(cos(angle) * Params2.z / Params2.w, sin(angle)); // one screen height long
        for (int i = 0; i < 8 && !offscreen(under + dir * d); i++) {
            if (!layerClean(fromB, under + dir * d)) {
                hidden = d;
                d *= 2.0;
                continue;
            }
            for (int j = 0; j < 3; j++) {
                float mid = (hidden + d) * 0.5;
                if (layerClean(fromB, under + dir * mid)) d = mid; else hidden = mid;
            }
            // (Some way across and out: one pixel's difference is mostly the ice's own pattern.)
            vec2 across = vec2(-dir.y * Params2.z / Params2.w, dir.x * Params2.w / Params2.z);
            float weight = 1.0 / ((d + 0.004) * (d + 0.004));
            for (int j = 0; j < 6; j++) {
                vec2 to = dir * (d + (j < 3 ? 0.003 : 0.012)) + across * (float(j % 3) - 1.0) * max(d * 0.3, 0.01);
                if (offscreen(under + to) || offscreen(other + to) || !layerClean(fromB, under + to) || !layerClean(!fromB, other + to)) continue;
                vec4 here = blockAt(fromB, under + to), there = blockAt(!fromB, other + to);
                if (here.a <= 0.0 || there.a <= 0.0) continue;
                // (More than that is an edge at another spot, not the light.)
                vec4 off = abs(here - there);
                if (max(max(off.r, off.g), max(off.b, off.a)) > 0.15) continue;
                sum += (here - there) * weight;
                squares += dot(here.rgb - there.rgb, here.rgb - there.rgb) * weight;
                total += weight;
            }
            break;
        }
    }
    if (total <= 0.0) return vec4(0.0);
    // (As far as the spots agree: where they do not, it is the pattern of the ice that differs, not the light on it.)
    sum /= total;
    float same = dot(sum.rgb, sum.rgb);
    return sum * same / max(same + 0.5 * max(squares / total - same, 0.0), 1.0e-8);
}
#endif

#if defined(BELOW) && (!defined(FILL) || defined(WHOLE))
float layerNearness(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return nearness(depthAt(DepthB, uv));
#endif
    return nearness(depthAt(DepthA, uv));
}

// What a block adds, and how much of the world shows through it, was worked out from what is behind it in the source. In
// front of something else it is off (an edge behind tinted glass: a ragged strip along it, as wide as the two had moved
// apart): there it is taken from around that spot, where the same block has something like it behind.
vec4 layerOver(bool fromB, vec2 at, vec4 c) {
    if (c.a <= 0.0 || c.a >= 0.995) return c;
    vec3 behind = texelFetch(Below, ivec2(gl_FragCoord.xy), 0).rgb / max(dim, 0.01);
    float off = dot(abs((pictureAt(fromB, at) - c.rgb) / (1.0 - c.a) - behind), vec3(0.3333));
    // (And only where it would show: what is nearly solid, such as the white frame of glass, got dark specks.)
    if (off <= 0.12 || (c.a > 0.92 && off * (1.0 - c.a) <= 0.08)) return c;
    float mine = layerNearness(fromB, at), total = 0.0;
    vec4 sum = vec4(0.0);
    for (int k = 0; k < 16; k++) {
        float turn = 2.3999632 * float(k), r = 2.25 + 1.5 * float(k);
        vec2 to = at + vec2(cos(turn), sin(turn)) * r * Params2.zw;
        if (offscreen(to)) continue;
        vec4 l = blockAt(fromB, to);
        if (l.a <= 0.0 || l.a >= 0.995 || abs(layerNearness(fromB, to) / mine - 1.0) > 0.1) continue;
        float d = dot(abs((pictureAt(fromB, to) - l.rgb) / (1.0 - l.a) - behind), vec3(0.3333));
        if (d > off * 0.5) continue;
        float w = 1.0 / (d * d + 0.0005) / (r + 4.0);
        sum += l * w;
        total += w;
    }
    return total > 0.0 ? mix(c, sum / total, smoothstep(0.12, 0.22, off)) : c;
}
#endif

#if defined(FILL) && defined(INTERPOLATE)
// Off the screen in one real frame and behind the held item in the other, at the side of the screen while the camera turns:
// what is on either side goes on into it, as in a mirror, each side the more the nearer it is. (Every source made up its own
// part before: a pale or dark patch with a straight edge beside the item.)
// spot: where it is in A and in B.
bool pictureBetween(vec2 uvDst, vec2 spot[2], out vec3 color) {
    color = vec3(0.0);
    bool gone = offscreen(spot[1]); // B is the one that ends before it
    if (gone == offscreen(spot[0])) return false;
    vec2 past = gone ? spot[1] : spot[0], under = gone ? spot[0] : spot[1], border = clamp(past, 0.0, 1.0);
    if (layerClean(!gone, under)) return false;
    vec2 off = (past - border) / Params2.zw;
    float far = length(off);
    if (far > 600.0) return false;
    vec2 way = off / far * Params2.zw; // one pixel, outwards
    border -= way;
    // On this side: up to the item, if that comes first.
    float room = far;
    bool inner = layerClean(gone, border);
    if (inner && !layerClean(gone, border - way * room * 1.1)) {
        // (Back and forth in what there is, to the pixel: shortened in steps, one row took from far off the next: stripes.)
        float low = 0.0, high = room * 1.1;
        for (float d = 2.0; d < high; d *= 1.4) {
            if (!layerClean(gone, border - way * d)) high = d; else low = d;
        }
        for (int i = 0; i < 6; i++) {
            float mid = 0.5 * (low + high);
            if (layerClean(gone, border - way * mid)) low = mid; else high = mid;
        }
        low = max(low - 1.0, 1.0);
        room = low - abs(mod(far, 2.0 * low) - low);
    }
    if (inner) color = moveDarkening(pictureAt(gone, border - way * room), border - way * room, uvDst);
    // On the other: from where the item ends there.
    float clear = 0.0, hidden = 0.0;
    for (float d = 4.0; d < 600.0 && clear <= 0.0; d *= 1.35) {
        if (offscreen(under + way * d)) break;
        if (layerClean(!gone, under + way * d)) clear = d; else hidden = d;
    }
    if (clear <= 0.0) return inner;
    for (int i = 0; i < 6; i++) {
        float mid = 0.5 * (hidden + clear);
        if (layerClean(!gone, under + way * mid)) clear = mid; else hidden = mid;
    }
    clear += 1.0;
    room = clear;
    if (offscreen(under + way * (clear + room)) || !layerClean(!gone, under + way * (clear + room))) {
        float low = 0.0, high = room;
        for (int i = 0; i < 8; i++) {
            float mid = 0.5 * (low + high);
            vec2 at = under + way * (clear + mid);
            if (!offscreen(at) && layerClean(!gone, at)) low = mid; else high = mid;
        }
        room = low;
    }
    vec2 to = under + way * (clear + room);
    if (offscreen(to)) return inner;
    vec3 outer = moveDarkening(pictureAt(!gone, to), to, uvDst);
    color = inner ? mix(color, outer, smoothstep(0.0, 1.0, far / (far + clear))) : outer;
    return true;
}
#endif

vec4 layerFrom(bool fromB, vec2 uvDst, out bool found, out float smear, out vec2 under) {
#ifdef INTERPOLATE
    if (fromB) return layerAt(uvDst, NoHandB, DepthB, MaskB, BInvViewProj, BDstViewProj, BViewProjRot, BFlags, true, found, smear, under);
#endif
    return layerAt(uvDst, NoHandA, DepthA, MaskA, AInvViewProj, ADstViewProj, AViewProjRot, AFlags, false, found, smear, under);
}

// (No shader pack: the blocks and what is behind them are known below the item too, but the finished picture has the item.)
bool clearOf(bool fromB, vec2 at) {
#ifdef INTERPOLATE
    if (fromB) return !nearLocked(MaskB, at, BFlags) && !(BFlags.x > 0.5 && texture(MaskB, at).g > 0.1);
#endif
    return !nearLocked(MaskA, at, AFlags) && !(AFlags.x > 0.5 && texture(MaskA, at).g > 0.1);
}

#if defined(BELOW) && defined(INTERPOLATE)
// Where the scenery behind the blocks at an output pixel is in a source.
bool behindAt(bool fromB, vec2 uvDst, out vec2 at) {
    vec2 sky = projectDirection(uvDst, fromB ? BViewProjRot : AViewProjRot).xy;
    at = uvDst;
    for (int i = 0; i < 6; i++) {
        vec2 c = clamp(at, 0.0, 1.0), landed = uvDst + c - sky;
        float d = fromB ? depthAt(TerrainB, c) : depthAt(TerrainA, c);
        if (!isSky(d)) {
            vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(c * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
            p = (fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0);
            if (p.w < 1.0e-4) return false;
            landed = p.xy / p.w * 0.5 + 0.5;
        }
        vec2 off = uvDst - landed;
        at = c + off;
        off /= Params2.zw;
        if (dot(off, off) < 0.25) return !offscreen(at);
    }
    return false;
}

// Where the scenery at that spot of a source, or the block in front of it, is in the other source.
bool inOther(bool fromB, vec2 at, bool block, out vec2 to) {
    float d = block ? (fromB ? depthAt(DepthB, at) : depthAt(DepthA, at))
                    : (fromB ? depthAt(TerrainB, at) : depthAt(TerrainA, at));
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    // (The sky: only its direction.)
    p = (fromB ? BToA : AToB) * (isSky(d) ? vec4(p.w < 0.0 ? -p.xyz : p.xyz, 0.0) : vec4(p.xyz / p.w, 1.0));
    to = p.xy / p.w * 0.5 + 0.5;
    return p.w > 1.0e-6 && !offscreen(to);
}

float unlike(vec3 a, vec3 b) {
    return dot(abs(a - b), vec3(0.3333));
}

// Whether the block at that spot of a source is still water: level, and as high as only water is (8/9 of a block, a little less
// with a shader pack's waves).
bool waterAt(bool fromB, vec2 at) {
    vec3 p[3];
    for (int k = 0; k < 3; k++) {
        vec2 to = at + (k == 0 ? vec2(0.0) : k == 1 ? vec2(at.x > 0.5 ? -3.0 : 3.0, 0.0) : vec2(0.0, at.y > 0.5 ? -3.0 : 3.0)) * Params2.zw;
        float d = fromB ? depthAt(DepthB, to) : depthAt(DepthA, to);
        vec4 q = (fromB ? BInvViewProj : AInvViewProj) * vec4(to * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        p[k] = q.xyz / q.w;
    }
    float high = fract(p[0].y + (fromB ? MapB2.w : MapA2.w));
    vec3 up = cross(p[1] - p[0], p[2] - p[0]);
    return high > 0.79 && high < 0.91 && abs(up.y) > 0.9 * length(up);
}

#ifdef FILL
// Whether a block of that frame hides what is here, and there is no other one right past its edge.
bool openPast(bool fromB) {
    // (Only with the sky behind it: the ground behind a block is less well known, and that was a pale line along ice.)
    vec3 sky = projectDirection(texCoord, fromB ? BViewProjRot : AViewProjRot);
    vec2 at = sky.xy;
    if (sky.z < 0.5 || offscreen(at) || blockAt(fromB, at).a <= 0.0 || !isSky(fromB ? depthAt(TerrainB, at) : depthAt(TerrainA, at)) || !clearOf(fromB, at)) return false;
    float d = fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    p = (fromB ? BDstViewProj : ADstViewProj) * vec4(p.xyz / p.w, 1.0);
    if (p.w < 1.0e-4) return false;
    // (The way the block went past here, and a little more. In a few steps: a gap between two walls can be narrow.)
    vec2 gone = (texCoord - (p.xy / p.w * 0.5 + 0.5)) / Params2.zw;
    float far = length(gone);
    if (far < 1.0) return false;
    for (float i = 1.0; i < 6.0; i++) {
        vec2 to = at + gone * (i < 4.0 ? i * 0.34 : 1.0 + (i * 2.0 - 6.0) / far) * Params2.zw;
        if (!offscreen(to) && isSky(fromB ? depthAt(DepthB, to) : depthAt(DepthA, to))) return true;
    }
    return false;
}

// For what no real frame shows: whether both show the same right here on the screen, over some of the surface around (the camera
// turned along a floor, or what a block mirrors, which stays). Better than anything made up. How sure that is.
float sameHere(out vec3 shown) {
    shown = vec3(0.0);
    bool have = false, part = false; // part: no more than one frame has it
    vec4 around = vec4(0.0); // (the item's soft edge hides the spot in both: what is closest to it)
    float off = 0.0, n = 0.0;
    for (int k = 0; k < 14; k++) {
        float turn = 2.3999632 * float(k), r = k == 0 ? 0.0 : 5.0 * sqrt(float(k));
        vec2 to = texCoord + vec2(cos(turn), sin(turn)) * r * Params2.zw;
        // (The item's smear in the picture is right where it is.)
        vec4 a = textureLod(MaskA, to, 0.0), b = textureLod(MaskB, to, 0.0);
        bool out2 = offscreen(to);
        bool hideA = out2 || max(max(a.r, a.g), a.a) > 0.5, hideB = out2 || max(max(b.r, b.g), b.a) > 0.5;
        // (Not a mob or a particle: those are somewhere else by now.)
        hideA = hideA || (blockAt(false, to).a <= 0.0 && looseAt(false, to));
        hideB = hideB || (blockAt(true, to).a <= 0.0 && looseAt(true, to));
        // (The spot itself can be behind the item in one: the other shows it, and what is around says whether it is the same.)
        if (hideA && hideB) continue;
        if (k == 0 && hideA != hideB) {
            shown = pictureAt(hideA, to);
            have = part = true;
            continue;
        }
        if (hideA || hideB) continue;
        vec3 one = pictureAt(false, to), two = pictureAt(true, to);
        if (k == 0) {
            shown = mix(one, two, Mix.x);
            have = true;
        } else if (!have) around += vec4(mix(one, two, Mix.x), 1.0) / float(k * k);
        off += unlike(one, two);
        n += 1.0;
    }
    if (!have) {
        part = true;
        shown = around.rgb / max(around.a, 1.0e-6);
    }
    return n < 4.0 ? 0.0 : 1.0 - smoothstep(part ? 0.03 : 0.1, part ? 0.06 : 0.2, off / n);
}
#endif

// What a block mirrors can stay where it is on the screen while the camera turns (ice and water, towards the side of it): then
// both real frames are as bright right here, over some of the surface around, and the spot that c was taken from is not. How much
// brighter it is here than there. (Only how bright: the surface itself does move.)
float brighterHere(bool fromB, vec2 at, out float still) {
    still = 0.0; // how sure it is that all of it stays, not only how bright it is
    if (blockAt(false, texCoord).a <= 0.0 || blockAt(true, texCoord).a <= 0.0) return 1.0;
    vec3 sum = vec3(0.0);
    float n = 0.0, m = 0.0, apart = 0.0;
    for (int k = 0; k < 16; k++) {
        float turn = 2.3999632 * float(k), r = 7.0 * sqrt(float(k) + 0.5);
        vec2 by = vec2(cos(turn), sin(turn)) * r * Params2.zw, here = texCoord + by, there = at + by;
        if (offscreen(here) || offscreen(there) || !clearOf(false, here) || !clearOf(true, here) || !clearOf(fromB, there)) continue;
        if (blockAt(false, here).a <= 0.0 || blockAt(true, here).a <= 0.0 || blockAt(fromB, there).a <= 0.0) continue;
        vec3 l = vec3(0.299, 0.587, 0.114);
        vec3 one = pictureAt(false, here), two = pictureAt(true, here);
        vec3 bright = vec3(dot(one, l), dot(two, l), dot(pictureAt(fromB, there), l));
        // (Not the soft edge of something that moved on: with few spots left, each of them drew it here as a thin line.)
        float alike = 1.0 - smoothstep(0.2, 0.5, abs(bright.x - bright.y) / max(max(bright.x, bright.y), 0.02));
        sum += bright * alike;
        m += alike;
        apart += unlike(one, two);
        n += 1.0;
    }
    if (n < 5.0 || m <= 0.0) return 1.0;
    sum /= m;
    // (And at this very spot too: what had an edge here in one of them left a faint copy of it behind.)
    still = 1.0 - smoothstep(0.03, 0.07, max(apart / n, unlike(pictureAt(false, texCoord), pictureAt(true, texCoord))));
    float same = 1.0 - smoothstep(0.06, 0.15, abs(sum.x - sum.y) / max(max(sum.x, sum.y), 0.02));
    return mix(1.0, clamp(mix(sum.x, sum.y, Mix.x) / max(sum.z, 0.005), 0.6, 1.7), same * smoothstep(5.0, 13.0, m));
}

// A shader pack bends what is seen through water, and mirrors things in it. That part of the block's colour does not move with
// the water's surface but about as the scenery behind it: moved with the surface, the edge of a pool or a cloud was there
// twice, and close to the camera the water was torn. Both real frames say which of the two it is.
// at, fromB: the spot in the source that c is from. ends: how much of the other frame to show, near the side of this one.
vec4 layerMoved(bool useB, bool fromB, vec2 at, vec4 c, float ends) {
    // (The camera only turned, or was still: everything moves alike.)
    if (dot(abs(AToB[3].xyw), vec3(1.0)) < 1.0e-4) return c;
    vec2 spot[2];
    vec2 mine;
    bool settled = behindAt(useB, texCoord, mine);
    if (!settled || !clearOf(useB, mine)) {
        // (Not settled: on an edge of the scenery, where it was a thin line along that.)
        if (!settled && !offscreen(mine) && clearOf(useB, mine)) return c;
        // The held item hides it there: only the other one can say.
        if (!behindAt(!useB, texCoord, mine) || !clearOf(!useB, mine) || blockAt(!useB, mine).a <= 0.0) return c;
        vec3 shown = moveDarkening(pictureAt(!useB, mine), mine, texCoord);
        // (Only where the two differ a lot: a little is the light on it, and that was a patch in the shape of the item.)
        float off = unlike(c.rgb + texelFetch(Below, ivec2(gl_FragCoord.xy), 0).rgb / max(dim, 0.01) * (1.0 - c.a), shown);
        float much = waterAt(!useB, mine) ? smoothstep(0.1, 0.18, off) : 0.0;
        // (Past the side of the picture there is nothing to compare it with. Water: always.)
        if (!settled && waterAt(!useB, mine)) much = 1.0;
        return mix(c, vec4(shown, 1.0), max(ends, much));
    }
    // (Just inside the side of that frame, for a block it does not show itself any more: reflections are off there. A thin line.)
    if (fromB != useB && offscreen(mine + (mine - texCoord) * 0.1) && !waterAt(useB, mine)) return c;
    spot[useB ? 1 : 0] = mine;
    if (blockAt(useB, mine).a <= 0.0) return c;
    vec3 behind = texelFetch(Below, ivec2(gl_FragCoord.xy), 0).rgb / max(dim, 0.01), world = pictureAt(useB, mine);
    float apart = unlike(c.rgb + behind * (1.0 - c.a), world);
    if (apart <= 0.012 && ends <= 0.0) return c; // (the same either way)
    if (!inOther(useB, mine, false, spot[useB ? 0 : 1]) || blockAt(!useB, spot[useB ? 0 : 1]).a <= 0.0 || !clearOf(!useB, spot[useB ? 0 : 1])) {
        // The other one does not have it (past its side of the screen, or behind the held item): nothing to compare with.
        return waterAt(useB, mine) ? vec4(moveDarkening(world, mine, texCoord), 1.0) : c;
    }
    // Whether what c shows went along with the scenery, up to the other real frame. If not (the frame of a pane of glass, a
    // reflection), it stays.
    vec2 to, other;
    if (!inOther(fromB, at, false, to)) return c;
    vec3 own = pictureAt(fromB, at);
    float gone = 1.0, scenery = 0.0;
    vec3 change = vec3(0.0);
    vec2 around[5];
    for (int k = 0; k < 5; k++) {
        around[k] = (k == 0 ? vec2(0.0) : k < 3 ? vec2(float(k * 4 - 6), 0.0) : vec2(0.0, float(k * 4 - 14))) * Params2.zw;
        gone = min(gone, unlike(own, pictureAt(!fromB, to + around[k])));
        vec3 off = pictureAt(false, spot[0] + around[k]) - pictureAt(true, spot[1] + around[k]);
        scenery += 0.2 * unlike(off, vec3(0.0));
        change += 0.2 * off;
    }
    float much = 1.0 - smoothstep(0.01, 0.03, max(gone, 0.5 * scenery));
    if (much < 1.0) {
        // Not that clear: how well the two agree when it moves with the surface.
        float surface = 0.0;
        if (!inOther(fromB, at, true, other) || blockAt(!fromB, other).a <= 0.0) surface = 1.0;
        else for (int k = 0; k < 5; k++) {
            vec4 a = blockAt(fromB, at + around[k]), b = blockAt(!fromB, other + around[k]);
            surface += 0.2 * unlike(a.rgb + behind * (1.0 - a.a), b.rgb + behind * (1.0 - b.a));
        }
        much = max(much, smoothstep(0.3, 0.45, surface / (surface + max(scenery, gone) + 0.004)));
    }
    // (Where the scenery itself changed, such as light on the ground below the water: some of both.)
    world = mix(world, mix(pictureAt(false, spot[0]), pictureAt(true, spot[1]), Mix.x), smoothstep(0.02, 0.08, unlike(change, vec3(0.0))) * smoothstep(0.02, 0.1, apart));
    world = moveDarkening(world, mine, texCoord);
    if (ends > 0.0) world = mix(world, moveDarkening(pictureAt(!useB, spot[useB ? 0 : 1]), spot[useB ? 0 : 1], texCoord), ends);
    return mix(c, vec4(world, 1.0), much);
}

vec4 layerBent(bool useB, bool fromB, vec2 at, vec4 c, float ends) {
    vec4 moved = layerMoved(useB, fromB, at, c, ends);
    // (Past the side of the frame nearer in time, or close to it.)
    vec2 to;
    float alone = ends;
    if (fromB != useB) {
        // (Fading in towards the side: with a hard border it was a rectangle on the ice.)
        alone = 1.0;
        if (inOther(fromB, at, true, to)) {
            vec2 side = min(to, 1.0 - to) * vec2(Params2.w / Params2.z, 1.0);
            alone = 1.0 - smoothstep(0.0, 0.1, min(side.x, side.y));
        }
    }
    // (Water moves as what is below it, see above.)
    if (alone <= 0.0 || dot(abs(AToB[3].xyw), vec3(1.0)) < 1.0e-4 || waterAt(fromB, at)) return moved;
    float still, more = mix(1.0, brighterHere(fromB, at, still), alone);
    // (The ground below shows as bright as it does there: only what the block adds can make up for it.)
    vec3 below = texelFetch(Below, ivec2(gl_FragCoord.xy), 0).rgb / max(dim, 0.01) * (1.0 - moved.a);
    moved.rgb = colourClamp((moved.rgb + below) * more - below);
    if (still > 0.0 && clearOf(false, texCoord) && clearOf(true, texCoord)) {
        moved = mix(moved, vec4(mix(pictureAt(false, texCoord), pictureAt(true, texCoord), Mix.x), 1.0), still * alone);
    }
    return moved;
}
#endif

#ifdef SIMPLE
// A flat piece that flatmap.vsh moved needs no search. A small draw of its own (SIMPLE) does those, and marks them done in
// the depth buffer. For the rest there is only the FILL draw then (WHOLE), which can do all: the one before it, for the pixels that
// need nothing made up, writes depth and throws pixels away, and such a draw runs for every pixel, done or not.
// True: this pixel is done.
bool flatPiece() {
    vec4 map = texelFetch(Map, ivec2(gl_FragCoord.xy), 0);
    if (map.z < 0.5) return false;
#ifdef DRAWN
    float drawn = drawnFar();
    if (drawn < -1.5) return true;
    if (drawn >= 0.0) return false;
#endif
    if (map.z < 1.5) return true; // (nothing see-through here)
    vec2 at = texCoord + map.xy;
#ifdef INTERPOLATE
    bool useB = Mix.x >= 0.5, fromB = map.w > 1.5;
    if (offscreen(at) || !clearOf(fromB, at) || !clearOf(false, texCoord) || !clearOf(true, texCoord)) return false;
    if (fromB ? taintedAt(MaskB, at, texCoord, BFlags) : taintedAt(MaskA, at, texCoord, AFlags)) return false;
#else
    const bool useB = false, fromB = false;
    if (offscreen(at) || !clearOf(false, at) || !clearOf(false, texCoord) || taintedAt(MaskA, at, texCoord, AFlags)) return false;
#endif
    vec2 moved = map.xy / Params2.zw, side = vec2(moved.x > 0.0 ? 1.0 - at.x : at.x, moved.y > 0.0 ? 1.0 - at.y : at.y) / Params2.zw;
    if (fromB == useB && any(lessThan(side, min(abs(moved) * 1.5, vec2(0.15 / Params2.w))))) return false;
#ifdef INTERPOLATE
    if (useB ? fixedAt(texCoord, WorldB, MaskB, FinalB, BFlags, true) : fixedAt(texCoord, WorldA, MaskA, FinalA, AFlags, false)) return true;
#else
    if (fixedAt(texCoord, WorldA, MaskA, FinalA, AFlags, false)) return true;
#endif
    vec4 c = blockAt(fromB, at);
    c.rgb = moveDarkening(c.rgb, at, texCoord);
#ifdef BELOW
    c = layerOver(fromB, at, c);
#ifdef INTERPOLATE
    if (c.a > 0.0) c = layerBent(useB, fromB, at, c, 0.0);
#endif
#endif
    fragColor = vec4(c.rgb * dim, c.a);
    return true;
}
#endif

#ifdef FILL
// Whether a real frame shows a translucent block beside what hides that spot in it, in any direction. (Without one, a guess at
// the picture was laid over the world that had been found: a stripe of another colour on a wall beside the held item.)
bool blocksAround(vec2 under[2]) {
    for (int k = 0; k < SOURCES; k++) {
        bool fromB = k == 1;
#ifdef INTERPOLATE
        // (under[0] is of the frame nearer in time.)
        vec2 from = under[(Mix.x >= 0.5) == fromB ? 0 : 1];
#else
        vec2 from = under[0];
#endif
        if (from.x < -8.0) from = texCoord;
        from = clamp(from, 0.0, 1.0);
        for (int i = 0; i < 8; i++) {
            float turn = 0.7854 * float(i);
            vec2 way = vec2(cos(turn), sin(turn)) * Params2.zw;
            for (float reach = 6.0; reach < 500.0; reach *= 1.8) {
                vec2 to = from + way * reach;
                if (offscreen(to)) break;
                if (!clearOf(fromB, to)) continue;
                if (blockAt(fromB, to).a > 0.0) return true;
                // (Twice: right past the edge can be a gap.)
                if (!offscreen(to + way * 24.0) && blockAt(fromB, to + way * 24.0).a > 0.0) return true;
                break;
            }
        }
    }
    return false;
}
#endif

void main() {
    fragColor = vec4(0.0);
#ifdef SIMPLE
    if (!flatPiece()) discard;
    return;
#endif
    bool found;
    float smear;
    vec2 under[2];
    under[0] = under[1] = vec2(-9.0);
    bool swapped = false;
#ifdef INTERPOLATE
    // The same frame decides as for the world behind: the one nearer in time, the other only for what it lacks.
    bool useB = Mix.x >= 0.5;
    // (On the held item there is nothing to look for.)
    vec4 m = useB ? textureLod(MaskB, texCoord, 0.0) : textureLod(MaskA, texCoord, 0.0);
    if (useB ? (BFlags.x > 0.5 && m.r > 0.5) || (BFlags.y > 0.5 && m.a > 0.5) : (AFlags.x > 0.5 && m.r > 0.5) || (AFlags.y > 0.5 && m.a > 0.5)) return;
#ifdef DRAWN
    float drawn = drawnFar();
    if (drawn < -1.5) return;
#endif
    vec4 c = layerFrom(useB, texCoord, found, smear, under[0]);
#ifdef DRAWN
    // On a mob that is drawn by itself: only a block that is in front of it. (Nothing made up either, where
    // no source has the spot: the ice behind a leg was laid over it.)
    if (drawn >= 0.0) {
        bool behindIt = !found || c.a <= 0.0 || blockFar > drawn;
        if (!found) {
            c = layerFrom(!useB, texCoord, found, smear, under[1]);
            behindIt = !found || c.a <= 0.0 || blockFar > drawn;
        }
        if (behindIt) return;
    }
#endif
    float most = found ? smear : 1.0; // how much of something else to show
    // Towards the side of this frame's picture, over to the other one: a shader pack's reflections go wrong right at the
    // side of the screen, and that strip was carried inwards with the turn, with a straight edge.
    float ends = 0.0;
    if (most <= 0.0 && c.a > 0.0 && under[0].x > -8.0) {
        vec2 moved = (under[0] - texCoord) / Params2.zw, side = vec2(moved.x > 0.0 ? 1.0 - under[0].x : under[0].x, moved.y > 0.0 ? 1.0 - under[0].y : under[0].y) / Params2.zw;
        vec2 band = min(abs(moved) * 1.5, vec2(0.15 / Params2.w));
        if (band.x > 2.0) ends = 1.0 - smoothstep(0.3 * band.x, band.x, side.x);
        if (band.y > 2.0) ends = max(ends, 1.0 - smoothstep(0.3 * band.y, band.y, side.y));
    }
    bool borrowed = false; // from the other frame, as the item hides it in this one
    bool stained = false;
#ifdef KNOWNBITS
    stained = most <= 0.0 && c.a > 0.0 && under[0].x > -8.0 && mobBeside(under[0], useB);
#endif
    if (most > 0.0 || stained || ends > 0.0) {
        vec4 other = layerFrom(!useB, texCoord, found, smear, under[1]);
#ifdef KNOWNBITS
        if (stained) {
            if (found && smear <= 0.0 && other.a > 0.0 && !mobBeside(under[1], !useB)) {
                c = other;
                swapped = true;
            }
        } else
#endif
        if (ends > 0.0) {
            if (found && smear <= 0.0 && other.a > 0.0 && !offscreen(under[1])) {
                c = mix(c, other, ends);
                swapped = ends > 0.5;
            }
        } else if (found && smear < most) {
            borrowed = under[0].x > -8.0 && !offscreen(under[0]) && other.a > 0.0;
#ifdef FILL
            if (borrowed) other = max(other + besideDiffers(useB, under[0], under[1]), vec4(0.0));
#endif
            c = mix(c, other, most);
            swapped = most > 0.5; // (where it came from is where it is looked at below)
            ends = most;
            most = most * smear;
        }
    }
#else
    const bool useB = false;
    // (On the held item there is nothing to look for.)
    vec4 m = textureLod(MaskA, texCoord, 0.0);
    if ((AFlags.x > 0.5 && m.r > 0.5) || (AFlags.y > 0.5 && m.a > 0.5)) return;
    vec4 c = layerFrom(false, texCoord, found, smear, under[0]);
    float most = found ? smear : 1.0;
    const bool borrowed = false;
#endif
#ifndef FILL
    // (WHOLE: there was no such first draw, FILL does all that SIMPLE left.)
    // Hidden in every source, at least in part: left to a second draw (FILL), for those few pixels alone. All of them
    // paid for that code when it was in here.
    if (most > 0.0 || borrowed) discard;
#endif
    // Last: most pixels have no block, and need no answer.
    if (most <= 0.0 && c == vec4(0.0)) return;
#ifdef INTERPOLATE
    if (useB && fixedAt(texCoord, WorldB, MaskB, FinalB, BFlags, true)) return;
#endif
    if (!useB && fixedAt(texCoord, WorldA, MaskA, FinalA, AFlags, false)) return;
#ifdef FILL
    // No block anywhere around what is hidden: nothing to make up, the world there is drawn already.
    // Nor right beside a wall, where the search ends behind the camera or goes past: a frame that shows that very spot has no block
    // there. Behind the held item in it, the blocks around that spot count, not those around where the search gave up.
    for (int k = 0; k < SOURCES && most >= 1.0; k++) {
        vec2 at;
        float near;
        if (!clearOf(k == 1, texCoord)) continue;
        if (meetFlat(texCoord, texCoord, k == 1, at, near) && clearOf(k == 1, at) && blockAt(k == 1, at).a <= 0.0) return;
        if (flatSlope != vec3(0.0) && !offscreen(at) && blockAt(k == 1, texCoord).a <= 0.0) under[(k == 1) == useB ? 0 : 1] = at;
    }
    // (Not found in either: c is from wherever the search gave up, and says nothing.)
    if (most > 0.0 && (most >= 1.0 || c == vec4(0.0)) && !blocksAround(under)) return;
#endif
#if defined(FILL) && defined(INTERPOLATE) && defined(BELOW)
    // Hidden by a block alone, and that ends before here: as it is right past its end there. When that is open, so is this.
    // (A strip in the block's own colour was made up along the edge of a wall, where sky came into view.)
    for (int k = 0; k < 2 && most >= 1.0; k++) if (openPast((k == 0) == useB)) return;
    vec3 shown = vec3(0.0);
    float same = most >= 1.0 ? sameHere(shown) : 0.0;
    // Water: as it shows where the ground below it is, as in layerBent.
    for (int k = 0; k < 2 && most >= 1.0 && same <= 0.0; k++) {
        bool fromB = (k == 0) == useB;
        vec2 at;
        if (!behindAt(fromB, texCoord, at) || !clearOf(fromB, at) || blockAt(fromB, at).a <= 0.0 || !waterAt(fromB, at)) continue;
        shown = moveDarkening(pictureAt(fromB, at), at, texCoord);
        same = 1.0;
    }
    if (same >= 1.0) {
        fragColor = vec4(shown * dim, 1.0);
        return;
    }
#endif
#if defined(FILL) && defined(INTERPOLATE)
    vec4 betweenSum = vec4(0.0);
    if (most >= 1.0) {
        vec2 spot[2];
        spot[0] = under[useB ? 1 : 0];
        spot[1] = under[useB ? 0 : 1];
        for (int k = 0; k < 2; k++) {
            if (spot[k].x < -8.0) {
                vec3 turned = projectDirection(texCoord, k == 1 ? BViewProjRot : AViewProjRot);
                spot[k] = turned.z > 0.5 ? turned.xy : texCoord;
            }
        }
        // Right beside the held item, and behind it in both: the frame that the item is from shows what is beside it there, in place.
        // (The average of what is around was a pale outline of the item in front of something dark.)
        if (!offscreen(spot[0]) && !offscreen(spot[1]) && !layerClean(false, spot[0]) && !layerClean(true, spot[1])
                && !layerClean(useB, texCoord) && !(useB ? heldAt(MaskB, texCoord, BFlags) : heldAt(MaskA, texCoord, AFlags))) {
            bool particle = false; // (that has moved on)
#ifdef KNOWNBITS
            particle = bitAt(texCoord, useB);
#endif
            if (!particle) {
                fragColor = vec4(pictureAt(useB, texCoord) * dim, 1.0);
                return;
            }
        }
        // Made up from a few spots around, and only as much as there are any: one spot alone had a hard border next to what is
        // made up in another way, and the next row of pixels took its own from somewhere else (shards, stripes).
        for (int k = 0; k < 9; k++) {
            float turn = 2.3999632 * float(k), r = 40.0 * sqrt(float(k) / 9.0);
            vec2 by = vec2(cos(turn), sin(turn)) * r * Params2.zw, near[2];
            near[0] = spot[0] + by;
            near[1] = spot[1] + by;
            vec3 one;
            if (pictureBetween(texCoord + by, near, one)) betweenSum += vec4(one, 1.0);
        }
        betweenSum.rgb /= max(betweenSum.a, 1.0);
        betweenSum.a /= 9.0;
        if (betweenSum.a >= 1.0) {
#ifdef BELOW
            betweenSum.rgb = mix(betweenSum.rgb, shown, same);
#endif
            fragColor = vec4(betweenSum.rgb * dim, 1.0);
            return;
        }
    }
#endif
#ifdef FILL
    if (most > 0.0) {
        // Seen there a moment ago (in LAYER the memory holds the finished picture), or else made up.
        vec3 seen;
        vec4 around;
        vec4 change = vec4(0.0);
        bool have = false;
#ifdef MEMORY
        have = memoryAt(texCoord, seen);
#endif
        // (One call in the code: a second copy of it slowed every pixel.)
        bool made = false;
        for (int k = 0; k < SOURCES && !made; k++) made = pictureBeside((k == 0) == useB, texCoord, under[k], have, around, change);
        // (The light on it can have changed since, most often by the player's own shadow, which goes along with the item:
        // what was seen there changes as the picture beside the item did.)
        if (have) around = vec4(colourClamp(seen + change.rgb / max(change.a, 1.0e-6)), 1.0);
#if defined(DRAWN) && defined(INTERPOLATE) && defined(BELOW)
        // (The item hides it in one, a mob in the other: some from beside each. A shadow can be there by now, or be gone.)
        if (made && !have && most >= 1.0 && missed.x > -8.0 && (missedB ? EntCount.w : EntCount.z) > 0.5) {
            float d = missedDepth();
            if (!isSky(d) && drawnByEntity(missed, d, missedB)) {
                vec4 other = besideLoose();
                if (other.a > 0.0) around = mix(around, vec4(other.rgb + texelFetch(Below, ivec2(gl_FragCoord.xy), 0).rgb / max(dim, 0.01) * (1.0 - other.a), 1.0), missedB ? Mix.x : 1.0 - Mix.x);
            }
        }
#endif
        if (have || made) c = mix(c, around, most);
#ifndef INTERPOLATE
        else if (c.a > 0.0 && missed.x > -8.0) c.rgb = colourClamp(c.rgb * mix(1.0, brighterThan(missed), most));
#endif
        else if (c == vec4(0.0) && missed.x > -8.0 && (missedB ? EntCount.w : EntCount.z) > 0.5) {
            float d = missedDepth();
            if (!isSky(d) && drawnByEntity(missed, d, missedB)) c = besideLoose();
        }
#ifdef KNOWNBITS
        // (A particle's soft edge has some of its colour, and is no answer either.)
        else if (most >= 1.0 && missed.x > -8.0 && bitAt(missed, missedB)) c = besideLoose();
#endif
#ifdef INTERPOLATE
        if (betweenSum.a > 0.0) c = c == vec4(0.0) ? vec4(betweenSum.rgb, 1.0) : mix(c, vec4(betweenSum.rgb, 1.0), betweenSum.a);
#endif
        if (c == vec4(0.0)) return;
    }
#endif
#if defined(BELOW) && (!defined(FILL) || defined(WHOLE))
#ifdef WHOLE
    if (most <= 0.0 && !borrowed)
#endif
    if (under[0].x > -8.0) c = layerOver(useB != swapped, under[swapped ? 1 : 0], c);
#endif
#if defined(BELOW) && defined(INTERPOLATE)
#ifdef FILL
    if (borrowed) {
        swapped = true;
        ends = 0.0;
    }
#ifdef WHOLE
    if (most <= 0.0)
#else
    if (most <= 0.0 && borrowed)
#endif
#endif
    if (c.a > 0.0 && under[swapped ? 1 : 0].x > -8.0) c = layerBent(useB, useB != swapped, under[swapped ? 1 : 0], c, ends);
#endif
#if defined(FILL) && defined(INTERPOLATE) && defined(BELOW)
    c = mix(c, vec4(shown, 1.0), same);
#endif
    fragColor = vec4(c.rgb * dim, c.a);
}
#else
#if defined(SMOOTHEDGES) && defined(INTERPOLATE)
// The line of sight of an output pixel in a source: at distance 1 / q it is at c1 + c0 * q (clip space).
void sightLine(vec2 uvDst, bool fromB, out vec4 c0, out vec4 c1) {
    vec2 ndc = uvDst * 2.0 - 1.0;
    vec4 a = DstInvViewProjRot * vec4(ndc, 1.0, 1.0), b = DstInvViewProjRot * vec4(ndc, 0.5, 1.0);
    vec3 near = Params2.x > 0.5 ? a.xyz / a.w : b.xyz / b.w;
    vec3 dir = Params2.x > 0.5 ? b.xyz / b.w - near : a.xyz / a.w - near;
    vec4 eye = DstInvViewProjRot * (fromB ? BDstViewProj : ADstViewProj)[3];
    c0 = (fromB ? BViewProjRot : AViewProjRot) * vec4(near - eye.xyz / eye.w, 1.0);
    c1 = (fromB ? BViewProjRot : AViewProjRot) * vec4(normalize(dir), 0.0);
}

// Whether that is the depth of the held item: with a shader pack it is in the picture, and in the world's depth.
bool heldDepth(float d, bool fromB) {
#ifdef INTERPOLATE
    vec4 flags = fromB ? BFlags : AFlags;
#else
    vec4 flags = AFlags;
#endif
    return flags.y > 0.5 && (Params2.x > 0.5 ? d > flags.z : d < flags.z);
}

// (The held item is no scenery: taken for a block close by, pieces of it were drawn next to it.)
float sceneryDepth(vec2 uv, bool fromB) {
#ifdef MOBS
    float d = terrainDepth(uv, fromB);
#else
    float d = fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv);
#endif
    return heldDepth(d, fromB) ? (Params2.x > 0.5 ? 0.0 : 1.0) : d;
}

// Whether that line comes by something much nearer than what the search found (its nearness), a block close by that is
// somewhere else on the screen by now. Only once the camera moves so fast that this is far off.
bool passesNear(vec2 uvDst, bool fromB, float found) {
    vec4 c0, c1;
    sightLine(uvDst, fromB, c0, c1);
    vec4 c = c1 + c0 * 0.5;
    if (c1.w < 1.0e-4 || c.w < 1.0e-4 || length((c.xy / c.w - c1.xy / c1.w) * 0.5 / Params2.zw) < 24.0) return false;
    for (int k = 0; k < 3; k++) {
        c = c1 + c0 * (k == 0 ? 0.5 : k == 1 ? 0.3 : 0.18);
        vec2 at = (c.xy / c.w) * 0.5 + 0.5;
        if (offscreen(at)) continue;
        float d = sceneryDepth(at, fromB);
        if (!isSky(d) && nearness(d) > 2.0 * found) return true;
    }
    return false;
}

// Whether a spot of the sky is right beside scenery. Ground seen at a very flat angle changes so fast from one pixel to the
// next that the search went past it and took the sky: slits of sky in the grass along its edge.
bool skyBeside(vec2 at, bool fromB) {
    for (int k = 0; k < 4; k++) {
        vec2 to = at + vec2((k & 1) == 0 ? -12.0 : 12.0, k < 2 ? -12.0 : 12.0) * Params2.zw;
        if (!offscreen(to) && !isSky(sceneryDepth(to, fromB))) return true;
    }
    return false;
}
#endif

#if defined(SMOOTHEDGES) && defined(INTERPOLATE) && !defined(FIRST)
// Follows the line of sight of an output pixel through a source, from far away to the camera, to where it first goes
// behind something the source shows. The search in warp() steps by how far off it lands, which can go back and forth
// between two surfaces and miss a third one: the far wall that shows above a near one.
// at: the spot. False: it is hidden in this source too, or off its screen.
bool trace(vec2 uvDst, bool fromB, out vec2 at) {
    at = vec2(-1.0);
    vec4 c0, c1;
    sightLine(uvDst, fromB, c0, c1);
    mat4 inv = fromB ? BInvViewProj : AInvViewProj;
    if (c1.w < 1.0e-4) return false;
    vec4 c = c1 + c0 * 0.01;
    float perQ = c.w > 1.0e-4 ? max(length((c.xy / c.w - c1.xy / c1.w) * 0.5 / Params2.zw) * 100.0, 1.0) : 400.0;
    // From half a pixel off the sky's spot to 0.5, each step a part longer than the one before.
    float q = 0.5 / perQ, grow = pow(0.5 / q, 1.0 / float(24)), lo = -1.0, hi = 0.0;
    int halving = 0;
    for (int i = 0; i < 24 + 6 + 1; i++) {
        float now = halving > 0 ? 0.5 * (lo + hi) : q;
        c = c1 + c0 * now;
        vec2 uv = (c.xy / c.w) * 0.5 + 0.5;
        bool known = c.w > 1.0e-4 && !offscreen(uv), hidden = false;
        float off = 1.0;
        if (known) {
            float d = fromB ? depthAt(DepthB, uv) : depthAt(DepthA, uv);
#ifdef MOBS
            float ground = terrainDepth(uv, fromB);
            if (abs(ground - d) > 1.0e-7) {
                if (mobAt(uv, fromB)) d = ground;
                else known = false; // (a dropped item: where it was is not where it is)
            }
#endif
            if (heldDepth(d, fromB)) known = false; // (the scenery there is behind the held item)
            if (known && !isSky(d)) {
                off = now - c.w * (inv * vec4(uv * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0)).w;
                hidden = off < 0.0;
            }
        }
        if (halving > 0) {
            if (!known) return false;
            if (abs(off) * perQ < 0.7) {
                at = uv;
#ifdef MOBS
                // (Not the smoothed edge of something that moves.)
                for (int k = 0; k < 5; k++) {
                    vec2 by = k == 4 ? vec2(0.0) : vec2((k & 1) == 0 ? -2.0 : 2.0, (k & 2) == 0 ? -2.0 : 2.0);
                    vec2 to = uv + by / vec2(textureSize(DepthA, 0));
                    float d = fromB ? depthAt(DepthB, to) : depthAt(DepthA, to);
                    if (abs(terrainDepth(to, fromB) - d) > 1.0e-7) return false;
                }
#endif
                return clean(fromB, uv); // (nor what a shader pack smeared of the held item)
            }
            if (hidden) lo = now; else hi = now;
            if (++halving > 6) return false;
            continue;
        }
        // (Not hidden this far off, hidden a step before.)
        if (known && !hidden && lo > 0.0) {
            hi = now;
            halving = 1;
            continue;
        }
        lo = known && hidden ? now : -1.0;
        q *= grow;
        if (q > 0.5 * 1.001) break;
    }
    return false;
}
#endif

#if defined(SMOOTHEDGES) && !defined(INTERPOLATE) && !defined(FIRST)
// Something close by moved off this spot, and no real frame shows what is behind it: made up from the
// scenery beside it (beside: some of that). Where the spot is in the frame, as far away as that, it is still behind the
// thing. From there the shortest way out, so that a wall or the horizon goes on straight, and as far out again as it
// was in, so that what is there goes on and is not one stripe. False: no way out found.
bool revealed(vec2 beside, vec2 uvDst, out vec3 color) {
    color = vec3(0.0);
    vec2 px = 1.0 / vec2(textureSize(DepthA, 0)), at = beside;
    float d = depthAt(DepthA, beside);
    if (isSky(d)) at = turnedTo(uvDst, false);
    else for (int i = 0; i < 3; i++) {
        vec4 p = AInvViewProj * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
        p = ADstViewProj * vec4(p.xyz / p.w, 1.0);
        if (p.w <= 1.0e-6) return false;
        at += uvDst - ((p.xy / p.w) * 0.5 + 0.5);
    }
    if (offscreen(at)) return false;
    d = depthAt(DepthA, at);
    if (isSky(d)) return false;
    // (Its end is where it suddenly gets much farther away: right beside the camera one side of a block is several
    // times as far as the other.)
    float last[8], limit = 0.0, r = 2.0, in1 = 0.0;
    for (int k = 0; k < 8; k++) last[k] = nearness(d);
    vec2 way = vec2(0.0);
    for (int i = 0; i < 24 && way == vec2(0.0); i++) {
        float far = 1.0e9;
        for (int k = 0; k < 8; k++) {
            float turn = 0.7854 * float(k);
            vec2 to = vec2(cos(turn), sin(turn)), q = at + to * r * px;
            if (offscreen(q)) continue;
            d = depthAt(DepthA, q);
            float n = isSky(d) ? -1.0 : nearness(d);
            if (n < 0.6 * last[k] && n < far) {
                far = n;
                way = to;
                limit = 0.6 * last[k];
            }
            last[k] = n;
        }
        if (way == vec2(0.0)) {
            in1 = r;
            r *= 1.25;
        }
    }
    if (way == vec2(0.0)) return false;
    for (int i = 0; i < 6 && r - in1 > 1.0; i++) {
        float mid = 0.5 * (in1 + r);
        d = depthAt(DepthA, at + way * mid * px);
        if (isSky(d) || nearness(d) < limit) r = mid; else in1 = mid;
    }
    // (Past its smoothed edge.)
    vec2 from = at + way * (r + 5.0) * px;
    if (offscreen(from)) return false;
    at = from;
    for (float more = r; more >= 1.0; more *= 0.5) {
        vec2 q = from + way * more * px;
        if (offscreen(q)) continue;
        d = depthAt(DepthA, q);
        if (!isSky(d) && nearness(d) >= limit) continue;
        at = q;
        break;
    }
    if (nearLocked(MaskA, at, AFlags)) return false;
    color = moveDarkening(sceneColor(WorldA, NoHandA, MaskA, at, AFlags), at, uvDst);
    return true;
}
#endif

#if (defined(SIMPLE) || defined(LIGHT) || defined(HELDEDGE)) && defined(INTERPOLATE)
// Where a spot of a real frame's world is in the other one. False: that one does not see it.
// closer: how much nearer the camera is to it in one of them than in the other.
float closer = 1.0;
bool alsoIn(bool fromB, vec2 at, out vec2 to) {
    to = at;
    closer = 1.0;
    float d = fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
    if (isSky(d)) return false;
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    vec4 clip = (fromB ? BToA : AToB) * vec4(p.xyz / p.w, 1.0);
    if (clip.w <= 1.0e-6) return false;
    closer = max(clip.w * p.w, 1.0 / max(clip.w * p.w, 1.0e-6)); // (p.w: 1 / depth)
    to = clip.xy / clip.w * 0.5 + 0.5;
    if (offscreen(to) || !clean(!fromB, to)) return false;
    float there = fromB ? depthAt(DepthA, to) : depthAt(DepthB, to);
    float should = clip.z / clip.w;
    if (Params2.y < 0.5) should = should * 0.5 + 0.5;
    return !isSky(there) && abs(nearness(there) - nearness(should)) <= 0.02 * nearness(should);
}

#ifndef LIGHTTILES
// A shadow that moves over a flat piece is somewhere else in the other frame. Taken from one frame it jumped, and was cut
// where that frame's picture ends. So where the light differs between them: some of both, by the time between them.
vec3 lightBetween(bool fromB, vec2 at, vec2 uvDst, vec3 c) {
#ifdef LIGHT
    // (Measured to be the same around here: nothing to look for.)
    vec3 change = abs(textureLod(Light, uvDst, 0.0).rgb);
    if (max(change.r, max(change.g, change.b)) < 0.03) return c;
#endif
    vec2 to;
    if (!alsoIn(fromB, at, to)) return c * lightChange(uvDst, fromB, at);
    vec3 o = moveDarkening(plainWorld(!fromB, to), to, uvDst), differ = abs(o - c);
    if (max(differ.r, max(differ.g, differ.b)) < 0.03) return c;
    // (The light, not a detail that is a little sharper in one of them: that is as much brighter as darker around here.)
    vec3 mine = c, other = o;
    for (int k = 0; k < 4; k++) {
        vec2 by = vec2((k & 1) == 0 ? -4.0 : 4.0, k < 2 ? -4.0 : 4.0) * Params2.zw;
        mine += plainWorld(fromB, at + by);
        other += plainWorld(!fromB, to + by);
    }
    differ = abs(other - mine) * 0.2;
#ifdef LIGHT
    float gone = textureLod(Light, uvDst, 0.0).a; // (lightgone.fsh)
    if (fromB) gone = 1.0 - gone;
#else
    float gone = fromB ? 1.0 - Mix.x : Mix.x;
#endif
    o = mix(c, o, smoothstep(0.02, 0.06, max(differ.r, max(differ.g, differ.b))) * gone);
    // (Right at the side of the other frame's picture, its last pixels made a frayed line: slowly over to what is done past it.)
    vec2 side = min(to, 1.0 - to) / Params2.zw;
    float near = smoothstep(5.0, 40.0, min(side.x, side.y) * 1080.0 * Params2.w);
    return near < 1.0 ? mix(c * lightChange(uvDst, fromB, at), o, near) : o;
}
#endif
#endif

#ifdef HELDEDGE
#ifdef INTERPOLATE
const int GLOWS = 2;
#else
const int GLOWS = 1;
#endif

// (Which frame instead of its textures, as in clean().)
bool itemAt(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return textureLod(MaskB, uv, 0.0).a > 0.5;
#endif
    return textureLod(MaskA, uv, 0.0).a > 0.5;
}

bool nearLocked(bool fromB, vec2 uv) {
#ifdef INTERPOLATE
    if (fromB) return nearLocked(MaskB, uv, BFlags);
#endif
    return nearLocked(MaskA, uv, AFlags);
}

float sceneDepthB(vec2 uv) {
#ifdef INTERPOLATE
    return depthAt(DepthB, uv);
#else
    return depthAt(DepthA, uv);
#endif
}

vec3 finished(bool fromB, vec2 uv) {
    uv = clamp(uv, 0.0, 1.0);
#ifdef INTERPOLATE
    if (fromB) return textureLod(WorldB, uv, 0.0).rgb;
#endif
    return textureLod(WorldA, uv, 0.0).rgb;
}

bool heldFixed(bool fromB) {
#ifdef INTERPOLATE
    if (fromB) return fixedAt(texCoord, WorldB, MaskB, FinalB, BFlags, true);
#endif
    return fixedAt(texCoord, WorldA, MaskA, FinalA, AFlags, false);
}
#endif

#ifdef LIGHTTILES
// A small picture: how the light on the flat pieces changed from A to B, where both see them (rgb: logarithm, a: 1).
void main() {
    fragColor = vec4(0.0);
    vec4 map = texelFetch(Map, ivec2(texCoord * vec2(textureSize(Map, 0))), 0);
    if (map.z < 0.5) return;
    bool fromB = map.w > 1.5;
    vec2 at = texCoord + map.xy, to;
    if (offscreen(at) || !clean(fromB, at) || !alsoIn(fromB, at, to)) return;
    vec3 mine = vec3(0.0), other = vec3(0.0);
    for (int k = 0; k < 5; k++) {
        vec2 by = k == 4 ? vec2(0.0) : vec2((k & 1) == 0 ? -4.0 : 4.0, k < 2 ? -4.0 : 4.0) * Params2.zw;
        mine += moveDarkening(plainWorld(fromB, at + by), at + by, texCoord);
        other += moveDarkening(plainWorld(!fromB, to + by), to + by, texCoord);
    }
    vec3 change = log((other * 0.2 + 0.01) / (mine * 0.2 + 0.01));
    fragColor = vec4(clamp(fromB ? -change : change, -2.0, 2.0), 1.0);
}
#elif defined(HELDEDGE)
// (The pack blurs the light before it makes a picture of it: beside a bright item there can be more of it than the item itself shows.)
const float BRIGHTEST = 3.0;

// How much of the held item one real frame has in a pixel beside it, for each colour: how far that is from the scenery further out
// towards the item's own. near: how far from the item to look at (pixels), instead of at (0: right there). False: none, or not to be told.
bool heldGlow(bool fromB, vec2 at, float near, out float reach, out vec3 share, out vec3 item, out vec3 scenery, out float moved, out bool sure) {
    sure = false;
    float unit = 1.0 / (1080.0 * Params2.w);
    vec2 way = vec2(0.0), nearest = vec2(0.0);
    reach = moved = 0.0;
    share = item = scenery = vec3(0.0);
    // The way to the item. (The mask says whether it is within three pixels.)
    for (int i = nearLocked(fromB, at) ? 0 : 3; i < 8 && reach == 0.0; i++) {
        float r = max(1.0, unit * (i < 4 ? float(i) + 1.0 : float(i - 1) * float(i - 1) * 0.7));
        for (int k = 0; k < 16; k++) {
            float turn = 0.3927 * float(k);
            vec2 to = vec2(cos(turn), sin(turn));
            vec2 spot = at + to * r * Params2.zw;
            if (!offscreen(spot) && itemAt(fromB, spot)) {
                way += to;
                nearest = spot;
            }
        }
        if (dot(way, way) > 0.01) reach = r;
    }
    if (reach == 0.0) return false;
    way = normalize(way) * Params2.zw;
    if (near > 0.0) {
        at += way * (reach - near);
        if (offscreen(at) || itemAt(fromB, at)) return false;
        reach = near;
    }
    // The item's own colour there, and the scenery's out of its reach. (In a corner of the item its two sides are farther off
    // that way than straight on: single pixels found nothing there, and were specks.)
    vec2 inside = at, outside = at;
    bool found = false;
    for (int k = 0; k < 3 && !found; k++) {
        inside = clamp(at + (k == 0 ? way * (reach + 2.0 * unit) : k == 1 ? way * (1.5 * reach + 3.0 * unit) : nearest - at), 0.0, 1.0);
        found = itemAt(fromB, inside);
    }
    if (!found) return false;
    item = finished(fromB, inside);
#ifdef INTERPOLATE
    // Mostly the other frame has that very spot of the scenery out of the item's reach: then it is the difference.
    vec2 to;
    float trust = -1.0; // (not compared with the other frame)
    vec3 other = vec3(0.0), behind = vec3(0.0);
    // (Not a wall right beside the camera: it is so much larger in one of them that its own detail is a difference as well.)
    if (alsoIn(fromB, at, to) && closer < 1.5) {
        sure = true;
        moved = length((to - at) / Params2.zw) * 1080.0 * Params2.w * (fromB ? 1.0 - Mix.x : Mix.x);
        scenery = moveDarkening(finished(!fromB, to), to, at);
        vec3 own = item - scenery, seen = finished(fromB, at) - scenery;
        for (int i = 0; i < 3; i++) share[i] = abs(own[i]) < 0.03 ? 0.0 : clamp(seen[i] / own[i], 0.0, BRIGHTEST) * smoothstep(0.03, 0.08, abs(own[i]));
        // (A wall close by has other detail and light in it a step further, and an item hardly unlike it got that as its edge:
        // then both have to have it, this and what is further out.)
        // (Darker than the scenery only if it is not that close: there a bright detail of the wall looks the same.)
        vec3 unlike = mix(abs(own), own, smoothstep(1.04, 1.15, closer));
        trust = closer < 1.04 ? 1.0 : smoothstep(0.1, 0.25, max(unlike.r, max(unlike.g, unlike.b)));
        if (trust >= 1.0) return true;
        sure = false;
        other = share;
        behind = scenery;
        share = vec3(0.0);
    }
#endif
    float out1 = 0.0;
    // (Between two parts of the item, straight away from one is the other: then to the side.)
    // (In a corner of a glass block or a cage the item is on every side: then past it.)
    vec2 straight = way;
    for (int k = 0; k < 22 && out1 == 0.0; k++) {
        int j = k % 11;
        float turn = 0.3927 * float((j + 1) / 2) * ((j & 1) == 0 ? 1.0 : -1.0);
        vec2 to = straight / Params2.zw;
        to = vec2(to.x * cos(turn) - to.y * sin(turn), to.x * sin(turn) + to.y * cos(turn)) * Params2.zw;
        for (int i = 1; i < 20; i++) {
            float away = float(i) * (k < 11 ? 4.0 : 8.0) * unit;
            vec2 spot = at - to * away;
            if (offscreen(spot) || (k < 11 && itemAt(fromB, spot))) break;
            if (itemAt(fromB, spot) || !clean(fromB, spot)) continue;
            out1 = away;
            outside = spot - to * unit;
            way = to;
            break;
        }
    }
    if (out1 == 0.0) {
#ifdef INTERPOLATE
        share = other * trust;
        scenery = behind;
        return trust > 0.0;
#else
        return false;
#endif
    }
    // How far the scenery moved.
#ifdef INTERPOLATE
    float d = fromB ? sceneDepthB(outside) : depthAt(DepthA, outside);
    vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(outside * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w < 0.0) p = -p;
    p = (fromB ? BDstViewProj : ADstViewProj) * p;
#else
    float d = depthAt(DepthA, outside);
    vec4 p = AInvViewProj * vec4(outside * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
    if (p.w < 0.0) p = -p;
    p = ADstViewProj * p;
#endif
    moved = p.w <= 1.0e-9 ? 100.0 : length((p.xy / p.w * 0.5 + 0.5 - outside) / Params2.zw) * 1080.0 * Params2.w;
    vec3 here = finished(fromB, at);
    vec2 along = vec2(-way.y / Params2.w * Params2.z, way.x / Params2.z * Params2.w) * 3.0 * unit;
    scenery = (finished(fromB, outside) * 2.0 + finished(fromB, outside + along) + finished(fromB, outside - along)) * 0.25;
    // (An edge of the scenery itself there: what is mixed in can not be told from it.)
    vec3 low = scenery, high = scenery;
    for (int k = 0; k < 4; k++) {
        vec3 c = finished(fromB, k < 2 ? outside + along * (k == 0 ? 2.0 : -2.0) : outside - way * unit * (k == 2 ? 4.0 : 9.0));
        low = min(low, c);
        high = max(high, c);
    }
    vec3 apart = item - scenery;
    for (int i = 0; i < 3; i++) share[i] = abs(apart[i]) < 0.03 ? 0.0 : clamp((here[i] - scenery[i]) / apart[i], 0.0, BRIGHTEST) * smoothstep(0.03, 0.08, abs(apart[i]));
    vec3 differ = high - low;
    float edges = max(differ.r, max(differ.g, differ.b)) / max(0.02, max(abs(apart.r), max(abs(apart.g), abs(apart.b))));
    // (A blur mixes in less and less further out.)
    share = min(share, 1.6 * (1.0 - reach / (reach + out1))) * (1.0 - smoothstep(0.6, 1.2, edges));
#ifdef INTERPOLATE
    if (trust >= 0.0) share = mix(min(share, other), other, trust);
#endif
    return true;
}

// The held item's edge: a shader pack blurs the picture, each colour by a little more or less, and some of the item is in the
// world beside it. The world was moved without that, so while the camera turned the item had a hard edge in generated frames
// and a soft, coloured one in real ones: it blinked. As much of the item as a real frame has there is laid over the finished picture.
void main() {
    bool useB = false;
#ifdef INTERPOLATE
    useB = Mix.x >= 0.5;
    vec4 m = useB ? textureLod(MaskB, texCoord, 0.0) : textureLod(MaskA, texCoord, 0.0);
    vec4 flags = useB ? BFlags : AFlags;
#else
    vec4 m = textureLod(MaskA, texCoord, 0.0), flags = AFlags;
#endif
    if (flags.y < 0.5 || m.b <= 0.5 || m.a > 0.5) discard;
#ifdef MEMORY
    // A flame of the held item, or right beside one (lockmask.fsh): what the real frame has there more or less than the scenery remembered behind it.
    if (m.r > 0.2 && m.r < 0.4) {
        if (heldFixed(useB)) discard;
        // (It left no depth: there it is the scenery's.)
        float d = useB ? sceneDepthB(texCoord) : depthAt(DepthA, texCoord);
        vec4 p = vec4(texCoord * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
#ifdef INTERPOLATE
        p = (useB ? BInvViewProj : AInvViewProj) * p;
#else
        p = AInvViewProj * p;
#endif
        if (p.w < 0.0) p = -p;
        vec2 at = texCoord;
#ifdef INTERPOLATE
        vec4 to = (useB ? BDstViewProj : ADstViewProj) * p;
        if (useB) {
            vec4 inA = BToA * p;
            at = inA.w > 1.0e-9 ? inA.xy / inA.w * 0.5 + 0.5 : vec2(-1.0);
        }
#else
        vec4 to = ADstViewProj * p;
#endif
        float moved = to.w <= 1.0e-9 ? 100.0 : length((to.xy / to.w * 0.5 + 0.5 - texCoord) / Params2.zw) * 1080.0 * Params2.w;
#ifdef LAYERS
        float much = m.g > 0.5 ? 1.0 : smoothstep(3.0, 9.0, moved);
#else
        float much = smoothstep(3.0, 9.0, moved);
#endif
        if (much <= 0.0) discard;
        vec3 seen = finished(useB, texCoord), take = vec3(1.0), add = seen;
        ivec2 size = textureSize(Memory, 0);
        vec4 behind = offscreen(at) ? vec4(-1.0) : texelFetch(Memory, clamp(ivec2(at * vec2(size)), ivec2(0), size - 1), 0);
        if (behind.a >= 0.0) {
            vec3 scenery = moveDarkening(behind.rgb, at, texCoord), more = seen - scenery;
            more = sign(more) * max(abs(more) - 0.015, 0.0);
            take = clamp(-more / max(scenery, vec3(0.02)), 0.0, 1.0);
            add = max(more, vec3(0.0));
        }
#ifdef HELDTAKE
        fragColor = vec4(take * much, 1.0);
#else
        fragColor = vec4(add * much * dim, 1.0);
#endif
        return;
    }
#endif
    vec3 share = vec3(0.0), item = vec3(0.0), scenery = vec3(0.0);
    float most = 0.0, much = 0.0, reach = 0.0, far1 = 1.0;
    // What the scenery itself has there (the next block's darker side) looks the same in one frame, and was a smudge next to the
    // item. That moves, the item stays: only what both frames have at this distance from it.
    for (int k = 0; k < GLOWS; k++) {
        float from, moved;
        vec3 mine, own, behind;
        bool sure;
        if (!heldGlow((k == 0) == useB, texCoord, reach, from, mine, own, behind, moved, sure)) {
            if (k == 0) discard;
            break;
        }
#ifdef INTERPOLATE
        far1 = max(far1, closer);
#endif
        if (k == 0) {
            // (With the blocks in a layer of their own, the picture they lie over has nothing of the item to begin with. Else:
            // hardly moved, and the frame's own edge was left in the picture, rest and smear in warp().)
#ifdef LAYERS
            much = m.g > 0.5 ? 1.0 : smoothstep(3.0, 9.0, moved);
#else
            much = m.g > 0.5 ? smoothstep(3.0, 9.0, moved) : smoothstep(3.0, 9.0, moved);
#endif
            share = mine;
            item = own;
            scenery = behind;
            reach = max(from - 1.0, 0.6); // (the distance is only known to about a pixel)
        } else {
            share = min(share, mine);
        }
        most = max(share.r, max(share.g, share.b)) * much;
        if (most <= 0.0) discard;
        if (sure) break;
    }
    if (heldFixed(useB)) discard;
    share *= much;
    // (Each colour by its own share, which one blend can not do: what was there first loses that much, then the item's is added.)
#ifdef HELDTAKE
    fragColor = vec4(min(share, vec3(1.0)), 1.0);
#else
    fragColor = vec4(max(min(share, vec3(1.0)) * item + max(share - 1.0, vec3(0.0)) * (item - scenery), vec3(0.0)) * dim, 1.0);
#endif
}
#else
#ifdef SIMPLE
// The world at a pixel that shows a flat piece flatmap.vsh moved. False: something else is there, or near.
bool flatPiece(vec2 uvDst) {
    vec4 map = texelFetch(Map, ivec2(gl_FragCoord.xy), 0);
    if (map.z < 0.5 || Params.y > 0.5 || Params.w > 0.5 || Params.z > 0.0) return false;
    vec2 at = uvDst + map.xy;
    if (offscreen(at) || edgeBand(at, uvDst, at, false) > 0.0 || nearLocked(MaskA, uvDst, AFlags)) return false;
    vec3 c;
#ifdef INTERPOLATE
    bool fromB = map.w > 1.5;
    if (nearLocked(MaskB, uvDst, BFlags)) return false;
    if (fromB ? nearLocked(MaskB, at, BFlags) || taintedAt(MaskB, at, uvDst, BFlags) : nearLocked(MaskA, at, AFlags) || taintedAt(MaskA, at, uvDst, AFlags)) return false;
#ifdef FLOWTEX
    // (Optical flow found something moving there: the search follows it.)
    if (FlowParams.x > 0.5) {
        float d = fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
        if (!isSky(d)) {
            vec4 p = (fromB ? BInvViewProj : AInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
            if ((fromB ? flowResidual(DepthB, at, p.xyz / p.w, false, true) : flowResidual(DepthA, at, p.xyz / p.w, false, false)) != vec2(0.0)) return false;
        }
    }
#endif
    // (The frame nearer in time last: how dark the GUI is there is that one's, as in warp().)
    bool useB = Mix.x >= 0.5;
    if (useB ? fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false) || fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true)
             : fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true) || fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false)) return false;
    if (textGone) return false;
    c = fromB ? sceneColor(WorldB, NoHandB, MaskB, at, BFlags) : sceneColor(WorldA, NoHandA, MaskA, at, AFlags);
    c = lightBetween(fromB, at, uvDst, moveDarkening(c, at, uvDst));
#else
    if (nearLocked(MaskA, at, AFlags) || taintedAt(MaskA, at, uvDst, AFlags) || fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false) || textGone) return false;
    c = moveDarkening(sceneColor(WorldA, NoHandA, MaskA, at, AFlags), at, uvDst);
#endif
    fragColor = vec4(c * dim, 1.0);
    return true;
}
#endif

void main() {
    vec2 uvDst = texCoord;
#ifdef FIRST
#ifndef MOBS
    gl_FragDepth = 0.0; // done; 1: marked
#endif
    // (MOBS: the depth is the triangle's own where done, so that what is under a mob is skipped; marked: left as it was.)
#endif
#ifdef SIMPLE
    // A flat piece that flatmap.vsh moved needs no search.
    if (flatPiece(uvDst)) return;
#endif
#ifdef COMPOSITE
    // GUI or held item in the frame that decides those (the one nearer in time): from it, at full
    // resolution. Everything else: the upscaled world (already tinted / debug-coloured).
#ifdef INTERPOLATE
    bool useB = Mix.x >= 0.5;
    bool fixedHere = useB ? fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true) : fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false);
#else
    bool useB = false;
    bool fixedHere = fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false);
#endif
    if (!fixedHere) {
        fragColor = vec4(texture(Upscaled, uvDst).rgb * dim, 1.0);
        return;
    }
#ifdef INTERPOLATE
    Warp n = useB ? warpB(uvDst) : warpA(uvDst);
#else
    Warp n = warpA(uvDst);
#endif
    vec3 color = n.color;
    int reason = n.reason;
#elif !defined(INTERPOLATE)
    Warp a = warp(uvDst, WorldA, DepthA, MaskA, NoHandA, FinalA, AInvViewProj, ADstViewProj, AViewProjRot, AFlags, false);
    vec3 color = a.color;
    int reason = a.reason;
#ifdef SMOOTHEDGES
    // Low latency: there is no other real frame to fill from, only the memory, or a guess.
    if (!isFixed(reason)) {
        if (!a.hit || a.tainted) {
#ifdef FIRST
            gl_FragDepth = 1.0;
            fragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
#else
            vec3 made;
            vec2 at = turnedTo(uvDst, false);
            bool have = memoryAt(uvDst, made);
            if (have) reason = R_MEMORY;
            else {
                have = offscreen(at) ? pastBorder(false, at, uvDst, made) : besideItem(false, at, uvDst, made);
                if (!have) have = besideItem(false, a.uv, uvDst, made);
            }
            if (!have && !a.hit && a.hasBg && a.reason != R_PAST_HAND) {
                have = revealed(a.bgAt, uvDst, made);
                if (!have) made = a.bg;
                have = true;
                reason = R_FILL;
            }
            if (have) color = a.hit ? mix(a.color, made, a.smear) : made;
#endif
        }
        color = mix(color, a.still, a.rest);
    }
#endif
#else
    vec3 color;
    int reason;
#ifdef SMOOTHEDGES
    // A spot only the held item's far side has (besideItem): made up at the end, in one place, over under.
    bool makeUp = false, look = false;
    vec3 under = vec3(0.0);
    float over = 1.0;
    int madeUp = R_FILL;
#endif
    // One frame builds the picture: the one nearer in time (B from halfway on). The other is only
    // searched where it is needed (its search costs as much as the main one's, and most pixels never
    // use it): a fill where the main frame found nothing.
    float t = Mix.x;
    bool useB = t >= 0.5;
#if defined(SMOOTHEDGES) && defined(FIRST)
    // (Not asked here: it only matters for a spot that is left to the second pass, which asks.)
    const bool oFixed = false;
#else
    bool oFixed = useB ? fixedAt(uvDst, WorldA, MaskA, FinalA, AFlags, false)
                       : fixedAt(uvDst, WorldB, MaskB, FinalB, BFlags, true);
#endif
#if defined(SMOOTHEDGES) && !defined(FIRST)
    // Most of what is left for this pass is not in the main frame at all (past its side of the screen). So the other
    // frame first: where what it found is outside the main frame, that one need not be searched again.
    Warp o, p;
    bool outside = false;
#ifdef ONECALL
    // (A loop, for one call of each in the code: every one is a copy of the whole search, and an OpenGL driver took seconds longer
    // to get the shader ready. A little slower to draw.)
    for (int k = oFixed ? 1 : 0; k < 2 && !outside; k++) {
        bool fromB = (k == 1) == useB;
        Warp w;
        if (fromB) w = warpB(uvDst);
        else w = warpA(uvDst);
        if (k == 1) {
            p = w;
            break;
        }
        o = w;
#else
    if (!oFixed) {
        o = useB ? warpA(uvDst) : warpB(uvDst);
#endif
        noGuess = o.hit && !o.tainted && !o.entity;
        if (noGuess && !(useB ? nearLocked(MaskB, uvDst, BFlags) : nearLocked(MaskA, uvDst, AFlags))) {
            vec2 at = clamp(o.uv, 0.0, 1.0);
            float d = useB ? depthAt(DepthA, at) : depthAt(DepthB, at);
            if (isSky(d)) outside = offscreen(turnedTo(uvDst, useB));
            else {
                vec4 clip = (useB ? AInvViewProj : BInvViewProj) * vec4(at * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
                clip = (useB ? AToB : BToA) * vec4(clip.xyz / clip.w, 1.0);
                outside = clip.w <= 1.0e-6 || offscreen((clip.xy / clip.w) * 0.5 + 0.5);
            }
        }
    }
    if (outside) {
        p = o;
        p.uv = vec2(-1.0);
        p.hit = p.rim = p.entity = p.part = p.flowed = p.tainted = p.hasBg = p.bgOff = false;
        p.reason = R_OFFSCREEN;
        p.rest = p.smear = 0.0;
#ifdef ONECALL
    }
#else
    } else p = useB ? warpB(uvDst) : warpA(uvDst);
#endif
#else
    Warp p = useB ? warpB(uvDst) : warpA(uvDst);
#endif
    bool pFixed = isFixed(p.reason);
    bool pClean = p.hit && !p.tainted;
    color = p.color;
    reason = p.reason;
#ifdef SMOOTHEDGES
    // First what the other frame has, then the memory (looked up in one place in the code: a second copy
    // slowed every pixel), then what comes of them.
    bool fixedSpot = pFixed || oFixed;
    float e = fixedSpot ? 0.0 : pClean ? edgeBand(p.uv, uvDst, p.entity ? turnedTo(uvDst, useB) : p.uv, useB) : p.rest < 1.0 ? 1.0 : 0.0;
#ifdef FIRST
    if (pClean && !fixedSpot && !p.entity && e <= 0.0) e = itemBand(p.uv, uvDst, useB);
#else
    if (pClean && !fixedSpot && !p.entity && o.hit && !o.tainted && !o.entity) e = max(e, itemBand(p.uv, uvDst, useB));
#endif
    bool wantMemory = fixedSpot && !pFixed && !pClean && !p.rim && p.rest < 1.0;
    bool missing = false, oOk = false, have = false, oKeep = false;
    bool oFar = false; // the other frame's guess is something much farther away than this one's
    bool oShows = false; // the other frame shows the very spot
    bool oHidden = false; // ...and it is hidden there as well, behind something that moved over it
    bool oSeesNear = false; // the other frame has a near surface at the spot it found for this pixel (not sky, not off screen)
    vec3 made = color, other = color;
    int madeReason = reason, otherReason = reason;
    float oe = 0.0;
#ifdef FIRST
    // What was found here may be behind something the search went past: a block close by moves far between two frames, and
    // both places it starts from were beside it. When the other frame has something much nearer there, it is asked too.
    bool ask = false;
    if (pClean && !fixedSpot && !p.entity) {
        vec2 at = turnedTo(uvDst, !useB);
        float there = 0.0;
        for (int k = 0; k < 2; k++) {
            float d = sceneryDepth(clamp(k == 0 ? uvDst : at, 0.0, 1.0), !useB);
            if (!isSky(d)) there = max(there, nearness(d));
        }
        float d = useB ? depthAt(DepthB, clamp(p.uv, 0.0, 1.0)) : depthAt(DepthA, clamp(p.uv, 0.0, 1.0));
        float found = isSky(d) ? 0.0 : nearness(d);
        ask = there > 2.0 * found || (found == 0.0 && skyBeside(p.uv, useB)) || passesNear(uvDst, useB, found);
        // (The soft rim of a block close by: rimMoved.)
        if (!ask && !p.part) ask = rimAround(useB, clamp(p.uv, 0.0, 1.0), found, 1.5 * rimReach(d));
    }
    if (e > 0.0 || ask) {
#ifdef MOBS
        discard;
#else
        gl_FragDepth = 1.0;
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
#endif
    }
#else
    if (e > 0.0) {
        float od = useB ? depthAt(DepthA, clamp(o.uv, 0.0, 1.0)) : depthAt(DepthB, clamp(o.uv, 0.0, 1.0));
        // (Only when that is about here: a guess that goes far away from this pixel says nothing about it. Unless the
        // spot is past that one's side of the screen, with scenery there and not a mob: then it is the best there is.)
        oSeesNear = !offscreen(o.uv) && !isSky(od);
        if (oSeesNear && o.err >= 48.0) {
            vec2 at = turnedTo(uvDst, !useB), side = clamp(at, 0.0, 1.0);
            oSeesNear = offscreen(at)
#ifdef MOBS
                && abs(sceneryDepth(side, !useB) - (useB ? depthAt(DepthA, side) : depthAt(DepthB, side))) <= 1.0e-7
#endif
                ;
        }
        oHidden = o.hasBg;
        oShows = o.hit && !o.tainted;
        // Neither has the spot. Something right beside the camera hid it here, and what the other frame has is far behind that.
        // (What this one's guess is of: the surface it would show.)
        vec2 guess = clamp(p.uv, 0.0, 1.0);
        float gd = useB ? depthAt(DepthB, guess) : depthAt(DepthA, guess);
        oFar = o.reason == R_FILL && !o.entity && !offscreen(o.uv) && nearness(od) < 0.4 * max(p.near, isSky(gd) ? 0.0 : nearness(gd));
        other = made = o.color;
        otherReason = madeReason = o.reason;
        // Not a moving entity from the other frame, unless it is moved part by part: otherwise its
        // limbs are in another pose there, and filling from it showed both sets of legs. A mob that
        // moves part by part is in the output's pose from either frame, so this brings back what the
        // main frame could not see of it, a mob coming in from the screen edge or a leg it hid.
        // Where the main frame's picture ends there is no mob of its own to double, and leaving the other's
        // out stretched the last pixels into stripes: a limb a fraction of a step off is right by comparison.
        // (A dropped item has no limbs.)
        bool item = false;
        if (o.hit && o.entity && !o.part && !pClean && !isSky(od)) {
            vec4 at = (useB ? AInvViewProj : BInvViewProj) * vec4(clamp(o.uv, 0.0, 1.0) * 2.0 - 1.0, Params2.y > 0.5 ? od : od * 2.0 - 1.0, 1.0);
            item = inItemBox(at.xyz / at.w, !useB, true);
        }
        oOk = (o.hit || o.rim) && (!o.entity || o.part || pClean || item || offscreen(p.uv));
        oKeep = p.hit && o.tainted;
        have = oOk && !o.tainted;
        // Near a mob: this frame's own colour, without what the mob's smoothed edge added to it, a line of light around where
        // it had been. (Only what it added: darker, it is the mob's shadow, and that can be somewhere else in the other frame.)
        if (p.rim) {
            vec3 without = have ? min(p.color, o.color) : p.color, added = p.color - without;
            other = made = max(max(added.r, added.g), added.b) > 0.03 ? without : p.color;
            have = oOk = true;
        }
        // Neither search found it: along the line of sight, first in the frame that builds the picture.
        if (!have && !oOk && !pClean && !p.rim && p.reason != R_PAST_HAND && !fixedSpot) {
            for (int k = 0; k < 2 && !have; k++) {
                vec2 at;
                bool fromB = (k == 0) == useB;
                if (!trace(uvDst, fromB, at)) continue;
                made = other = moveDarkening(fromB ? sceneColor(WorldB, NoHandB, MaskB, at, BFlags)
                                                   : sceneColor(WorldA, NoHandA, MaskA, at, AFlags), at, uvDst) * lightChange(uvDst, fromB, at);
                madeReason = otherReason = R_ROTATION;
                have = oOk = true;
            }
        }
        // It may have missed something close by there too: the corner of a post that is past this frame's side of the screen.
        else if (have && o.hit && !o.entity && !p.entity && !p.rim && !fixedSpot) {
            float found = isSky(od) ? 0.0 : nearness(od);
            vec2 at;
            if (passesNear(uvDst, !useB, found) && trace(uvDst, !useB, at)) {
                float d = useB ? depthAt(DepthA, at) : depthAt(DepthB, at);
                if (!isSky(d) && nearness(d) > 1.5 * found) {
                    made = other = moveDarkening(useB ? sceneColor(WorldA, NoHandA, MaskA, at, AFlags)
                                                      : sceneColor(WorldB, NoHandB, MaskB, at, BFlags), at, uvDst) * lightChange(uvDst, !useB, at);
                    o.uv = at;
                }
            }
        }
        // The other frame's picture ends as well, and past that neither has the spot: the same fade there.
        oe = have && !pClean && !p.rim && !o.entity ? edgeBand(o.uv, uvDst, o.uv, !useB) : 0.0;
        // Better than a smeared or made-up spot: the scenery remembered there, or made up from both sides
        // of the item. (The memory has no mobs: do not fade one out into it.)
        missing = oe > 0.0 || (!have && !((o.hit || o.rim) && !o.tainted) && !(pClean && p.entity));
        // (The memory is in A's camera and ends where A does: at A's own edge it is only A again,
        // and fading to that left the line where it was.)
        wantMemory = missing && !(pClean ? !useB : oe > 0.0 && useB);
    }
#endif
    vec3 seen = vec3(0.0);
    bool remembered = wantMemory && memoryAt(uvDst, seen);
#endif
    if (pFixed || oFixed) {
        // GUI or held item in either source: the source nearer in time decides the whole pixel
        // (its hand, its GUI, or its world there). Mixing would show both hand positions at once.
#ifdef SMOOTHEDGES
        if (remembered) {
            color = seen;
            reason = R_MEMORY;
        } else
#endif
        if (!pFixed && !pClean && !p.rim) {
            // Where the other frame's hand was, and this one's warp found nothing (it lands on
            // its own hand edge) or only what a shader pack smeared around its own hand: the world there
            // barely moves in a fraction of a frame, so show it unwarped instead of a fill that streaks.
            color = p.still;
            reason = R_ROTATION;
#ifdef SMOOTHEDGES
            // (Unmoved, it was a strip of other scenery along the item once the camera turned faster.)
            makeUp = look = p.rest < 1.0;
            under = color;
#endif
        }
    } else {
        // Choosing per pixel between A and B made edges a patchwork of both frames, which with a
        // shader pack's TAA (soft, jittered edges that differ frame to frame) showed as every block
        // edge shimmering. So the other frame only fills what the main one could not see (uncovered
        // behind a moving edge, or off its screen).
        if (pClean && p.flowed) reason = R_FLOW;
#ifdef SMOOTHEDGES
        if (e > 0.0) {
            if (missing) {
                have = remembered;
                madeReason = R_MEMORY;
                makeUp = !have && (pClean || !p.hit || p.tainted);
                over = oe > 0.0 ? oe : e;
                if (oe > 0.0) {
                    // (Not where the light has changed since: both are the same spot, and the real frame is right.)
                    vec3 apart = abs(seen - other);
                    made = have ? mix(other, seen, oShows ? oe * (1.0 - smoothstep(0.04, 0.12, max(apart.r, max(apart.g, apart.b)))) : oe) : other;
                    madeReason = otherReason;
                    have = true;
                } else if (have) made = seen;
            }
            if (have) {
                color = mix(p.color, made, e);
                if (!pClean) reason = madeReason;
            } else if (pClean) {
                // Nothing to blend with: the main frame as it is.
            } else if (oOk) {
                // (A main frame with only a smeared read keeps it unless the other has a clean one.)
                color = oKeep ? p.color : other;
                reason = oKeep ? p.reason : otherReason;
            } else {
                // Neither: fill from the main frame. Next to the held item (the search stepped past
                // it) the unwarped world is steadier than the fill.
                // (The background behind a surface that moved over it, unless the other frame has a surface there: then
                // the surface goes on, and this frame's own guess is the better one.)
                // (Where that surface goes on past the side of the screen there is no background to take: the other frame's guess.)
                color = p.reason == R_PAST_HAND ? p.still : p.hasBg && (!oSeesNear || oHidden) ? p.bg
                      : oFar ? other : p.color;
#ifndef FIRST
                // (That is past the side of its frame: only its last pixels, stretched into stripes.)
                bool fromB = oFar != useB;
                vec2 at = turnedTo(uvDst, fromB);
                // (Past the side of one frame, and the other has sky a few pixels from it: the gap is what a wall uncovered of that.
                // The wall itself was drawn on into it, a dark line in front of the sky.)
                bool sky = false, past = offscreen(turnedTo(uvDst, useB)), skyIn = past != useB;
                vec2 turned = turnedTo(uvDst, skyIn);
                for (int k = 0; k < 16 && !sky && !p.hasBg && p.reason != R_PAST_HAND && (past || offscreen(turnedTo(uvDst, !useB))); k++) {
                    float turn = 0.7854 * float(k & 7);
                    vec2 way = vec2(cos(turn), sin(turn)) * Params2.zw, to = turned + way * (4.0 + 4.0 * float(k >> 3)), out4 = to + way * 4.0;
                    if (offscreen(out4) || !isSky(sceneryDepth(to, skyIn)) || !isSky(sceneryDepth(out4, skyIn)) || !clean(skyIn, out4)) continue;
                    color = moveDarkening(plainWorld(skyIn, out4), out4, uvDst);
                    sky = true;
                }
                if (!sky && p.reason != R_PAST_HAND && !(p.hasBg && (!oSeesNear || oHidden)) && offscreen(at) && (offscreen(oFar ? o.uv : p.uv) || mobAtBorder(fromB, at))
                        && pastBorder(fromB, at, uvDst, made)) color = made;
#endif
            }
            under = color;
            if (pClean || oe > 0.0) madeUp = reason;
        }
#ifndef FIRST
        // The nearer of what the two frames found: what is behind it is hidden.
        bool nearer = false;
        if (pClean && !p.entity && o.hit && !o.tainted && !o.entity && !offscreen(o.uv)) {
            float od = useB ? depthAt(DepthA, o.uv) : depthAt(DepthB, o.uv);
            vec2 at = clamp(p.uv, 0.0, 1.0);
            float pd = useB ? depthAt(DepthB, at) : depthAt(DepthA, at);
            // (Both from the output's camera: the same wall is a lot nearer in the later frame, and its picture was swapped for that.)
            if (!isSky(od) && (isSky(pd) || farHere(o.uv, od, !useB) * 1.5 < farHere(at, pd, useB))) {
                color = o.color;
                nearer = true;
            }
        }
        // Nor may something close by be in the way that both searches missed.
        if (pClean && !p.entity && !nearer) {
            vec2 at = clamp(p.uv, 0.0, 1.0);
            float pd = useB ? depthAt(DepthB, at) : depthAt(DepthA, at), found = isSky(pd) ? 0.0 : nearness(pd);
            // (Then in the other frame, where its search found nothing: a far wall this one has sky in front of.)
            bool shown = false;
            for (int k = 0; k < 2 && !shown; k++) {
                bool fromB = (k == 0) == useB;
                if (k == 0 ? !(found == 0.0 && skyBeside(p.uv, useB)) && !passesNear(uvDst, useB, found) : found > 0.0 || o.hit || oFixed) continue;
                if (!trace(uvDst, fromB, at)) continue;
                float d = fromB ? depthAt(DepthB, at) : depthAt(DepthA, at);
                shown = !isSky(d) && nearness(d) > 1.5 * found;
                if (shown) color = moveDarkening(fromB ? sceneColor(WorldB, NoHandB, MaskB, at, BFlags) : sceneColor(WorldA, NoHandA, MaskA, at, AFlags), at, uvDst);
            }
            nearer = shown;
        }
        if (!nearer && !p.rim && (pClean ? e <= 0.0 && !p.entity : e > 0.0 && have && !missing && o.hit && !o.tainted && !o.entity && !offscreen(o.uv)))
            color = rimMoved(pClean ? useB : !useB, uvDst, clamp(pClean ? p.uv : o.uv, 0.0, 1.0), color);
#endif
#endif
    }
#if defined(SMOOTHEDGES) && !defined(FIRST)
    // (Rather than the memory as well: the light there can have changed since.)
    bool bridged = remembered && !fixedSpot && !p.hit && !o.hit && !p.rim && !o.rim;
    if (makeUp || bridged) have = bridge(uvDst, made);
    if (bridged && have) color = made;
    if (makeUp) {


        // Where the camera's turn puts the spot, in the source that has it behind the item (the search of a hidden
        // spot ends somewhere beside it); after a step to the side, where that search ended.
        if (look && !have) {
            // Between where the item is in the two frames the other one was not looked at yet, and it often has
            // the spot in plain sight, where the turn puts it.
            vec2 at = turnedTo(uvDst, !useB);
            have = !offscreen(at) && clean(!useB, at);
            if (have) {
                made = moveDarkening(useB ? sceneColor(WorldA, NoHandA, MaskA, at, AFlags)
                                          : sceneColor(WorldB, NoHandB, MaskB, at, BFlags), at, uvDst) * lightChange(uvDst, !useB, at);
                madeUp = R_ROTATION;
            }
        }
        if (!have) have = between(uvDst, made);
        // Both frames show the same right here on the screen, and around: better than anything made up.
        if (!have) {
            float off = 0.0, n = 0.0;
            for (int k = 0; k < 9; k++) {
                float turn = 2.3999632 * float(k), r = k == 0 ? 0.0 : 4.0 * sqrt(float(k));
                vec2 to = uvDst + vec2(cos(turn), sin(turn)) * r * Params2.zw;
                if (offscreen(to) || !clean(false, to) || !clean(true, to)) {
                    if (k == 0) break;
                    continue;
                }
                vec3 one = plainWorld(false, to), two = plainWorld(true, to);
                if (k == 0) made = mix(one, two, Mix.x);
                off += dot(abs(one - two), vec3(0.3333));
                n += 1.0;
            }
            have = n > 3.5 && off < 0.05 * n;
        }
        // First where the item hides it here in both frames, as it stays where it is on the screen: what is right beside it in
        // both, by the time between them. (From one alone, a shadow that moved in since left a pale strip:
        // only where the light changed.)
        // (One call in the code: each copy of it slowed every pixel.)
        vec3 here = vec3(0.0);
        for (int k = lightSoFar(uvDst, useB) == vec3(1.0) || clean(false, uvDst) || clean(true, uvDst) ? 2 : 0; k < 5 && !have; k++) {
            bool fromB = k < 2 ? k == 1 : k == 3 ? !useB : useB;
            vec2 at = k < 2 ? uvDst : k == 4 ? p.uv : turnedTo(uvDst, fromB);
            vec3 one;
            bool found = besideItem(fromB, at, uvDst, one);
            if (k == 0) {
                here = one;
                if (!found) k = 1;
            } else if (found) {
                made = k == 1 ? mix(here, one, Mix.x) : one * lightSoFar(uvDst, fromB);
                have = true;
            }
        }
        // Nothing to go by, and the search may have ended far away, on the other side of the item (a wall in the sun, or the sky,
        // in the player's own shadow): rather what is in the same direction, where both frames show the same there.
        if (!have && madeUp == R_FILL) {
            vec2 a = turnedTo(uvDst, false), b = turnedTo(uvDst, true);
            if (!offscreen(a) && !offscreen(b) && clean(false, a) && clean(true, b)) {
                vec3 one = moveDarkening(plainWorld(false, a), a, uvDst), two = moveDarkening(plainWorld(true, b), b, uvDst);
                made = mix(one, two, Mix.x);
                have = dot(abs(one - two), vec3(0.3333)) < 0.05;
            }
        }
        if (have) {
            color = mix(under, made, over);
            reason = madeUp;
        }
        // And what a real frame has there says a lot, if only some of the item is blurred over it.
        if (p.hit && p.tainted) color = withoutItem(useB, p.uv, p.color, color);
        else if (!p.hit && o.hit && o.tainted) color = withoutItem(!useB, o.uv, other, color);
    }
#endif
    if (!pFixed) {
        bool own = p.hit && p.tainted;
        if (own) color = mix(p.color, color, p.smear);
        color = mix(color, p.still, p.rest);
#ifdef SMOOTHEDGES
        // (And what came from anywhere else, beside the item: HELDEDGE counts on the frame's own edge there as well, as long
        // as next to nothing moves. Lines along the item had neither.)
        if (!own && p.rest <= 0.0 && (useB ? BFlags.y > 0.5 && texture(MaskB, uvDst).b > 0.5 : AFlags.y > 0.5 && texture(MaskA, uvDst).b > 0.5)) {
            // (How far what that frame shows right here moves, as HELDEDGE measures it.)
            float d = useB ? depthAt(DepthB, uvDst) : depthAt(DepthA, uvDst);
            vec4 at = (useB ? BInvViewProj : AInvViewProj) * vec4(uvDst * 2.0 - 1.0, Params2.y > 0.5 ? d : d * 2.0 - 1.0, 1.0);
            if (at.w < 0.0) at = -at;
            at = (useB ? BDstViewProj : ADstViewProj) * at;
            float by = at.w <= 1.0e-9 ? 100.0 : length((at.xy / at.w * 0.5 + 0.5 - uvDst) / Params2.zw) * 1080.0 * Params2.w;
            color = mix(p.still, color, smoothstep(3.0, 9.0, by));
        }
#endif
    }
#endif

    if (Params.w > 0.5) {
        color = debugColor(color, reason);
    } else if (Params.y > 0.5) {
        color = mix(color, vec3(1.0, 0.0, 1.0), 0.15);
    }
    fragColor = vec4(color * dim, 1.0);
}
#endif // LIGHTTILES
#endif
