#version 330


uniform sampler2D Low;
uniform sampler2D SceneDepth;
uniform sampler2D FarDist;

in vec2 texCoord;
out vec4 fragColor;

// ~distance / near for a perspective depth buffer (sky -> very large)
float lin(float d) { return 1.0 / max(1.0 - d, 1e-7); }
// scene distance at uv; the far terrain's where the depth buffer ends (near plane 0.05)
float zAt(vec2 uv) {
    float d = texture(SceneDepth, uv).r;
    if (d >= 0.99999) {
        vec4 q = texelFetch(FarDist, ivec2(uv * vec2(textureSize(FarDist, 0))), 0);
        if (q.a > 0.5) return 20.0 * exp2((floor(q.r * 255.0 + 0.5) * 256.0 + q.g * 255.0) / 65535.0 * 18.0);
        return 1e7;
    }
    return lin(d);
}

// plain bilinear of the low-res pass at low-res texel coordinate p (texel centres at integers)
vec4 bil(vec2 p, vec2 ls) {
    vec2 i0 = floor(p), f = p - i0;
    ivec2 a = ivec2(clamp(i0, vec2(0.0), ls - 1.0)), b = ivec2(clamp(i0 + 1.0, vec2(0.0), ls - 1.0));
    return mix(mix(texelFetch(Low, a, 0), texelFetch(Low, ivec2(b.x, a.y), 0), f.x),
               mix(texelFetch(Low, ivec2(a.x, b.y), 0), texelFetch(Low, b, 0), f.x), f.y);
}

const float RINGS[7] = float[7](1.5, 2.6, 4.0, 6.5, 10.0, 17.0, 30.0);   // low-res texels

void main() {
    vec2 ls = vec2(textureSize(Low, 0));
    float zp = zAt(texCoord);
    vec2 p = texCoord * ls - 0.5;
    vec2 i0 = floor(p);
    vec2 f = p - i0;
    vec4 acc = vec4(0.0);
    float ws = 0.0, best = 1e9, worst = 0.0, behind = 0.0, nearer = 0.0;
    for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) {
        vec2 t = clamp(i0 + vec2(i, j), vec2(0.0), ls - 1.0);
        // the low-res pass read depth (nearest) at its texel centre: read the same depth here
        float zi = zAt((t + 0.5) / ls);
        float rel = abs(zi - zp) / min(zi, zp);
        best = min(best, rel); worst = max(worst, rel);
        behind += zi > zp ? 0.25 : 0.0;
        nearer += zi < zp ? 0.25 : 0.0;
        float bw = (i == 0 ? 1.0 - f.x : f.x) * (j == 0 ? 1.0 - f.y : f.y);
        float w = (bw + 1e-3) / (0.03 + rel);
        acc += texelFetch(Low, ivec2(t), 0) * w;
        ws += w;
    }
    vec4 c = acc / ws;
    if (nearer > 0.99 && best > 0.3) {
        vec4 a = vec4(0.0); float aw = 0.0;
        for (int n = 0; n < 7 && aw == 0.0; n++) for (int k = 0; k < 12; k++) {
            float an = (float(k) + 0.5 * float(n & 1)) * 0.5235988;
            vec2 t = floor(p + 0.5 + RINGS[n] * vec2(cos(an), sin(an)));
            if (any(lessThan(t, vec2(0.0))) || any(greaterThanEqual(t, ls))) continue;
            float zi = zAt((t + 0.5) / ls);
            if (abs(zi - zp) / min(zi, zp) > 0.15) continue;
            a += texelFetch(Low, ivec2(t), 0); aw += 1.0;
        }
        if (aw > 0.0) c = a / aw;
    }
    if (behind > 0.99) c *= 1.0 - smoothstep(0.15, 0.6, best);
    if (worst < 0.02) {
        ivec2 q = ivec2(clamp(floor(p + 0.5), vec2(1.0), ls - 2.0));
        vec4 l1 = vec4(1e9), l2 = vec4(1e9), h1 = vec4(-1e9), h2 = vec4(-1e9);
        for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
            if (i == 0 && j == 0) continue;
            vec4 v = texelFetch(Low, q + ivec2(i, j), 0);
            l2 = min(l2, max(l1, v)); l1 = min(l1, v); h2 = max(h2, min(h1, v)); h1 = max(h1, v);
        }
        c = clamp(c, l2, h2);
        float gx = bil(p + vec2(1.0, 0.0), ls).a - bil(p - vec2(1.0, 0.0), ls).a;
        float gy = bil(p + vec2(0.0, 1.0), ls).a - bil(p - vec2(0.0, 1.0), ls).a;
        float g = length(vec2(gx, gy));
        if (g > 0.04) {
            vec2 tn = vec2(-gy, gx) / g;
            vec4 e = bil(p + tn * 0.8, ls) + bil(p - tn * 0.8, ls) + bil(p + tn * 1.9, ls) + bil(p - tn * 1.9, ls);
            // not where the blur would reach onto a tree or hill: those texels lack the cloud (a bright rim round the
            // leaves)
            bool same = true;
            for (int n = 0; n < 4 && same; n++) {
                vec2 o = tn * (n < 2 ? 1.9 : 0.8) * ((n & 1) == 0 ? 1.0 : -1.0);
                vec2 b0 = floor(p + o);
                for (int m = 0; m < 4; m++) {
                    float zi = zAt((clamp(b0 + vec2(m & 1, m >> 1), vec2(0.0), ls - 1.0) + 0.5) / ls);
                    if (abs(zi - zp) / min(zi, zp) > 0.15) { same = false; break; }
                }
            }
            if (same) c = mix(c, 0.25 * e, 0.85 * smoothstep(0.04, 0.25, g));
        } else if (c.a > 0.05) {
            vec4 bl = 0.25 * (bil(p + vec2(0.75, 0.75), ls) + bil(p + vec2(-0.75, 0.75), ls)
                            + bil(p + vec2(0.75, -0.75), ls) + bil(p + vec2(-0.75, -0.75), ls));
            vec3 d3 = c.rgb / max(c.a, 1e-3) - bl.rgb / max(bl.a, 1e-3);
            float dl = abs(dot(d3, vec3(0.2126, 0.7152, 0.0722)));
            c = mix(c, bl, 0.6 * exp(-dl * dl / 0.004));
        }
    }
    if (c.a < 0.002) discard;
    fragColor = c;
}
