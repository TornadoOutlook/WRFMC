#version 330


uniform sampler2D CurA;
uniform sampler2D CurB;
uniform sampler2D CurV;
uniform sampler2D OldA;
uniform sampler2D OldB;
uniform sampler2D OldV;

layout(std140) uniform CloudMix {
    vec4 Mix;
    vec4 Lv;
};

in vec2 texCoord;
out vec4 fragColor;

float vld(float g) { return clamp(g * 2.0, 0.0, 1.0); }
float lowOf(float g) { return g > 0.49 ? clamp((1.0 - g) * 2.0, 0.0, 1.0) : 0.0; }

vec3 oldAt(vec2 uv, float k) {
    vec2 d = (uv - 0.5) * exp2(k) + Mix.xy / Mix.w;
    float m = max(abs(d.x), abs(d.y)), s = exp2(k);
    while (k < Lv.y - 1.0 && m > s * (0.5 - 2.0 / 512.0)) { s *= 2.0; k += 1.0; }
    if (k > Lv.y - 0.5 || m > 0.5 * s) return vec3(0.0, 0.0, -1.0);
    return vec3(d / s + 0.5, k);
}

void main() {
    ivec2 ip = ivec2(gl_FragCoord.xy);
    vec2 q = floor(texCoord * 2.0), l = texCoord * 2.0 - q;
    float k = q.x + 2.0 * q.y, w = Mix.z;
#ifdef MIX_V
    vec4 e = texelFetch(CurV, ip, 0);
    if (k > Lv.x - 0.5) { fragColor = vec4(0.0); return; }
    vec2 tile = floor(l * 4.0), inner = l * 4.0 - tile;
    vec3 o = oldAt(inner, k);
    vec4 e0 = vec4(0.0);
    if (o.z >= 0.0) {
        vec2 qo = vec2(mod(o.z, 2.0), floor(o.z * 0.5));
        e0 = texture(OldV, (qo + (tile + clamp(o.xy, vec2(0.5 / 256.0), vec2(1.0 - 0.5 / 256.0))) * 0.25) * 0.5);
    }
    fragColor = sqrt(mix(e0 * e0, e * e, w));
#else
    vec4 a = texelFetch(CurA, ip, 0), b = texelFetch(CurB, ip, 0), a0 = vec4(0.0), b0 = vec4(0.0);
    if (k > Lv.x - 0.5) { fragColor = vec4(0.0); return; }
    vec3 o = oldAt(l, k);
    if (o.z >= 0.0) {
        vec2 uv = (vec2(mod(o.z, 2.0), floor(o.z * 0.5)) + clamp(o.xy, vec2(0.5 / 512.0), vec2(1.0 - 0.5 / 512.0))) * 0.5;
        a0 = texture(OldA, uv); b0 = texture(OldB, uv);
    }
    float c1 = a.b * vld(b.g) * w, c0 = a0.b * vld(b0.g) * (1.0 - w);
#ifdef MIX_A
    bool n1 = a.g > a.r, n0 = a0.g > a0.r && w < 0.999;
    vec2 hb = n1 && n0 ? vec2(min(a.r, a0.r), max(a.g, a0.g)) : n1 ? a.rg : n0 ? a0.rg : vec2(0.0);
    fragColor = vec4(hb, c1 + c0, sqrt(mix(a0.a * a0.a, a.a * a.a, w)));
#else
    float pb = c1 + c0 > 1e-5 ? (b.a * c1 + b0.a * c0) / (c1 + c0) : b.a;
    fragColor = vec4(sqrt(mix(b0.r * b0.r, b.r * b.r, w)), max(b.g, b0.g) < 0.01 ? 0.0 : 1.0 - 0.5 * mix(lowOf(b0.g), lowOf(b.g), w), mix(b0.b, b.b, w), pb);
#endif
#endif
}
