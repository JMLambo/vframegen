#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: once per real frame, mark the pixels of the held item so the reprojection pass
// reads one texel instead of re-testing depth around every pixel it looks at.
// r: held item from vanilla's separate hand depth buffer.
// g: held item by near depth, grown by 3 px (TAA blends the item's colour into its surroundings);
//    also the player's own body (First-person Model), which moves with the camera like the item.

uniform sampler2D Depth;
uniform sampler2D HandDepth;
uniform sampler2D Terrain;    // depth before entities were drawn
uniform sampler2D FullDepth;  // depth of the whole world, right before the held item

layout(std140) uniform MaskParams {
    vec4 Flags;   // x: hand buffer valid, y: near-depth lock, z: its depth threshold, w: own-body lock
    vec4 Params2; // x: reversed Z, y: Aetherium held item (see nearAt), z: 1/width, w: 1/height
    mat4 InvViewProj; // NDC -> position relative to the camera
    vec4 OwnLo;   // own body box min (w: depth range zero-to-one)
    vec4 OwnHi;   // max (w: water surface height around the body)
    vec4 OwnTag;  // third person: screen rectangle of the name tag (xMin, yMin, xMax, yMax), empty if zw <= xy
    vec4 OwnExtra; // x: how far bodyBehind shrinks the box on each side (x, z)
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

bool isSky(float d) {
    return Params2.x > 0.5 ? d <= 1.0e-7 : d >= 1.0 - 1.0e-7;
}

bool nearAt(vec2 uv) {
    // Aetherium keeps the world's depth under the held item and squeezes the item's own into
    // 0.4375..0.5625, where the world only gets within about 10 cm of the camera.
    if (Params2.y > 0.5) {
        float h = texture(HandDepth, uv).r;
        return h > 0.4374 && h < 0.5626;
    }
    float d = texture(Depth, uv).r;
    return Params2.x > 0.5 ? d > Flags.z : d < Flags.z;
}

// Whether the view ray, carried on past pos, meets the body itself (a narrower box than OwnLo/Hi,
// which leaves room for arms and for the body being moved back).
bool bodyBehind(vec3 pos) {
    vec3 shrink = vec3(OwnExtra.x, 0.0, OwnExtra.x);
    vec3 dir = mix(pos, vec3(1.0e-5), lessThan(abs(pos), vec3(1.0e-5)));
    vec3 a = (OwnLo.xyz + shrink) / dir, b = (OwnHi.xyz - shrink) / dir;
    vec3 near = min(a, b), far = max(a, b);
    return max(max(near.x, near.y), max(near.z, 1.0)) <= min(min(far.x, far.y), far.z);
}

// The player's own body: drawn after the terrain (depth changed since), inside its box. From the
// depth taken just before the held item: First-person Model draws the body after the depth that
// Depth holds (from before translucents).
bool ownAt(vec2 uv) {
    float d = texture(FullDepth, uv).r;
    if (isSky(d) || abs(texture(Terrain, uv).r - d) <= 1.0e-7) return false;
    float ndcZ = OwnLo.w > 0.5 ? d : d * 2.0 - 1.0;
    vec4 p = InvViewProj * vec4(uv * 2.0 - 1.0, ndcZ, 1.0);
    if (abs(p.w) < 1.0e-12) return false;
    vec3 pos = p.xyz / p.w;
    // The water it stands in was drawn after the terrain too. It stays warped, except where the
    // body shows through it: there this depth is the water's, so test what lies behind it.
    if (abs(pos.y - OwnHi.w) < 0.03) return bodyBehind(pos);
    return all(greaterThanEqual(pos, OwnLo.xyz)) && all(lessThanEqual(pos, OwnHi.xyz));
}

void main() {
    vec2 uv = texCoord;
    float hand = 0.0;
    if (Flags.x > 0.5 && !isSky(texture(HandDepth, uv).r)) hand = 1.0;
    float locked = 0.0;
    if (Flags.y > 0.5 || Flags.w > 0.5) {
        // Every texel within 3 px (a disc), so a thin item edge leaves no gaps.
        for (int y = -3; y <= 3 && locked < 0.5; y++) {
            for (int x = -3; x <= 3; x++) {
                if (x * x + y * y > 10) continue;
                vec2 at = uv + vec2(x, y) * Params2.zw;
                if ((Flags.y > 0.5 && nearAt(at)) || (Flags.w > 0.5 && ownAt(at))) {
                    locked = 1.0;
                    break;
                }
            }
        }
    }
    // The name tag is also drawn see-through, with no depth: pin its rectangle as it is.
    if (Flags.w > 0.5 && OwnTag.z > OwnTag.x && OwnTag.w > OwnTag.y
            && uv.x >= OwnTag.x && uv.x <= OwnTag.z && uv.y >= OwnTag.y && uv.y <= OwnTag.w) locked = 1.0;
    fragColor = vec4(hand, locked, 0.0, 1.0);
}
