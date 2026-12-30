#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>

in float vertexDistance;
in vec4 vertexColor;

out vec4 fragColor;

void main() {
    vec4 c = vertexColor * ColorModulator;
    float d = clamp(vertexDistance / max(FogCloudsEnd, 1.0), 0.0, 1.0);
    // aerial perspective: distant clouds take on the horizon colour, then fade out over the last 40 %
    c.rgb = mix(c.rgb, FogColor.rgb, 0.45 * d * d);
    c.a *= 1.0 - smoothstep(0.6, 1.0, d);
    if (c.a < 0.004) discard;
    fragColor = c;
}
