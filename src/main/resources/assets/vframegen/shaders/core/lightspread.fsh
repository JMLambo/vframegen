#version 330
#extension GL_ARB_separate_shader_objects : require

// VFrameGen: how the light changed from real frame A to B (LIGHTTILES in reproject.fsh), carried on to where only one of the two
// sees the world: from the nearest places around that both see, less and less with the distance.

uniform sampler2D Light; // rgb: the logarithm of how much brighter, a: 1 where known

layout(location = 0) out vec4 fragColor;

void main() {
    ivec2 at = ivec2(gl_FragCoord.xy), size = textureSize(Light, 0);
    fragColor = texelFetch(Light, at, 0);
    if (fragColor.a > 0.5) return;
    vec3 sum = vec3(0.0);
    float total = 0.0;
    for (int k = 0; k < 16; k++) {
        float turn = 0.3927 * float(k), reach = 1.0, before = 0.0;
        for (int i = 0; i < 10; i++) {
            ivec2 to = at + ivec2(round(vec2(cos(turn), sin(turn)) * reach));
            if (any(lessThan(to, ivec2(0))) || any(greaterThanEqual(to, size))) break;
            vec4 l = texelFetch(Light, to, 0);
            if (l.a > 0.5) {
                // (Back to the first one that is known: the steps out there are large, and showed as stairs in a shadow.)
                float back = before + 1.0;
                for (; back < reach; back += 1.0) {
                    vec4 m = texelFetch(Light, at + ivec2(round(vec2(cos(turn), sin(turn)) * back)), 0);
                    if (m.a > 0.5) {
                        l = m;
                        break;
                    }
                }
                reach = min(back, reach);
                sum += l.rgb / (reach * reach);
                total += 1.0 / (reach * reach);
                break;
            }
            before = reach;
            reach = max(reach + 1.0, reach * 1.45);
        }
    }
    // (Known in one direction only: half as much at some 35 squares. By the nearest one alone it changed at once from one square to the next: dark smudges.)
    fragColor = vec4(sum / (total + 0.0008), 0.0);
}
