#version 450
// window.frag without any effects or color changes, for the opaque windows. Its output is the same as window.frag's with
// effectId 0, effectMask 0, brightness 0, contrast 0 and gamma 1.
layout(binding = 0) uniform sampler2D texSampler;

layout(location = 0) in  vec2 fragTexCoord;
layout(location = 0) out vec4 outColor;

void main() {
    outColor = vec4(texture(texSampler, fragTexCoord).rgb, 1.0);
}
