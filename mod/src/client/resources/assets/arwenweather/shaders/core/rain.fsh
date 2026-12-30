#version 330

in vec2 uv;
flat in vec4 tint;
flat in vec4 kind;

out vec4 fragColor;

float h1(float n) { return fract(sin(n * 12.9898) * 43758.5453); }
float n1(float x) { float i = floor(x), f = x - i; f = f * f * (3.0 - 2.0 * f); return mix(h1(i), h1(i + 1.0), f); }
float n2(vec2 x) {
    vec2 i = floor(x), f = x - i; f = f * f * (3.0 - 2.0 * f); float a = i.x + i.y * 57.0;
    return mix(mix(h1(a), h1(a + 1.0), f.x), mix(h1(a + 57.0), h1(a + 58.0), f.x), f.y);
}

void main() {
    float a, k = kind.x, x = uv.x * 2.0 - 1.0;
    if (k < 2.5) {
        a = exp(-3.0 * x * x) * smoothstep(0.0, 0.12, uv.y) * smoothstep(1.0, 0.45, uv.y);
        a *= 0.85 + 0.15 * sin(uv.y * 24.0 + kind.y * 40.0);
    } else if (k < 3.5) {
        float s = kind.y, e = (1.0 - x * x) * sin(3.14159 * uv.y);
        float th = n1(uv.x * 83.0 + s) * 0.35 + n1(uv.x * 37.0 + s * 1.7) * 0.35 + n1(uv.x * 11.0 + s * 2.3) * 0.3;
        a = e * e * (0.6 + 0.6 * smoothstep(0.3, 0.85, th * (0.7 + 0.6 * n2(vec2(uv.x * 9.0 + s, uv.y * 5.0)))));
    } else if (k < 4.5) {
        float t = kind.z; a = 0.0;
        vec2 p = vec2(x, uv.y);
        float pr = 1.0 / max(kind.w, 1.0), r = max(0.055, 0.9 * pr);
        for (int i = 0; i < 6; i++) {
            float f = float(i) + kind.y, vx = (h1(f) - 0.5) * 1.7, vy = 1.4 + 1.6 * h1(f + 3.1);
            vec2 d = p - vec2(vx * t, vy * t - 2.4 * t * t);
            a += exp(-dot(d, d) / (r * r)) * min(1.0, 0.055 / r + 0.35);
        }
        vec2 c = vec2(abs(x) - 0.32 * t - 0.05, (uv.y - 0.05) * 1.5);
        a += 0.7 * (1.0 - t) * exp(-dot(c, c) / 0.012);
        a = min(a, 1.0);
    } else if (k < 5.5) {
        float e = 1.0 - x * x, n = n2(vec2(x * 2.2 + kind.y, uv.y * 1.6 + kind.y)) * 0.6 + n2(vec2(x * 6.0 - kind.y, uv.y * 3.5 + kind.y * 2.0)) * 0.4;
        a = e * e * (1.0 - uv.y) * (1.0 - uv.y) * smoothstep(0.0, 0.2, uv.y) * smoothstep(0.25, 0.8, n) * 1.4;
    } else {
        float r = length(uv * 2.0 - 1.0);
        a = exp(-pow((r - 0.82) / 0.1, 2.0)) + 0.4 * exp(-pow((r - 0.5) / 0.09, 2.0));
    }
    a *= tint.a;
    if (a < 0.003) discard;
    fragColor = vec4(min(tint.rgb, vec3(1.0)), min(a, 1.0));
}
