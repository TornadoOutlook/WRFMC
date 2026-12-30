#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>

in float sphericalVertexDistance;
in float cylindricalVertexDistance;
in vec4 vertexColor;

out vec4 fragColor;

// The bolt is far brighter than anything fog dims: it shines through rain and haze, only fading to 35 %.
void main() {
    float fog = total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
    vec4 c = vertexColor * ColorModulator;
    // alpha is soft across the ribbon (0 at the edges): square it so the falloff looks like a glow, not a slab
    c.a = c.a * c.a * (1.0 - 0.65 * fog);
    fragColor = c;
}
