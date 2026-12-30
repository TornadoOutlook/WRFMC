#version 330


uniform sampler2D Quarter;
uniform sampler2D QDepth;
uniform sampler2D Hist;       // last frame's resolved image
uniform sampler2D SceneDepth;

layout(std140) uniform CloudRp {
    mat4 InvViewProj;
    mat4 PrevViewProj;  // last frame, camera-relative to last frame's camera
    vec4 CamDelta;
    vec4 Info;
    vec4 Ctl;
};

in vec2 texCoord;
out vec4 fragColor;

float lin(float d) { return 1.0 / max(1.0 - d, 1e-7); }
float sceneAt(vec2 pix) { return texture(SceneDepth, pix / Info.xy).r; }

const float RINGS[6] = float[6](1.5, 2.6, 4.0, 6.5, 10.0, 16.0);

void main() {
    ivec2 ip = ivec2(gl_FragCoord.xy);
    ivec2 off = ivec2(Info.zw);
    ivec2 rel = ip - off + 2;
    ivec2 qs = textureSize(Quarter, 0);
    if ((rel.x & 1) == 0 && (rel.y & 1) == 0) {
        fragColor = texelFetch(Quarter, clamp((ip - off) / 2, ivec2(0), qs - 1), 0);
        return;
    }
    vec2 pc = vec2(ip) + 0.5;
    float zRaw = sceneAt(pc);
    float zp = lin(zRaw);
    // the four nearest fresh pixels, weighted bilinearly and by scene-depth similarity
    vec2 qp = (vec2(ip - off)) * 0.5;
    vec2 i0 = floor(qp), f = qp - i0;
    vec4 sp = vec4(0.0), mn = vec4(1.0), mx = vec4(0.0);
    float ws = 0.0, dw = 0.0, dsum = 0.0, nb = 0.0, nearer = 0.0;
    bool sky = true;
    for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) {
        ivec2 q = clamp(ivec2(i0) + ivec2(i, j), ivec2(0), qs - 1);
        vec4 c = texelFetch(Quarter, q, 0);
        float zi = lin(sceneAt(vec2(q * 2 + off) + 0.5));
        float r = abs(zi - zp) / min(zi, zp);
        nearer += zi < zp && r > 0.3 ? 1.0 : 0.0;
        float bw = (i == 0 ? 1.0 - f.x : f.x) * (j == 0 ? 1.0 - f.y : f.y);
        float w = (bw + 1e-3) / (0.03 + r);
        sp += c * w; ws += w;
        if (r < 0.05) { mn = min(mn, c); mx = max(mx, c); nb += 1.0; }
        float qd = texelFetch(QDepth, q, 0).r;
        if (qd < 0.995) {
            float wd = w * (c.a + 0.02);
            dsum += (exp2(qd * 20.0) - 1.0) * wd; dw += wd; sky = false;
        }
    }
    sp /= ws;
    bool lost = false, few = nb < 3.0;
    if (nb < 1.0 && nearer > 3.5) {
        vec4 a = vec4(0.0); float aw = 0.0, d1 = 0.0, d1w = 0.0;
        for (int n = 0; n < 6 && aw == 0.0; n++) for (int k = 0; k < 12; k++) {
            float an = (float(k) + 0.5 * float(n & 1)) * 0.5235988;
            ivec2 q = ivec2(floor(qp + 0.5 + RINGS[n] * vec2(cos(an), sin(an))));
            if (any(lessThan(q, ivec2(0))) || any(greaterThanEqual(q, qs))) continue;
            float zi = lin(sceneAt(vec2(q * 2 + off) + 0.5));
            if (abs(zi - zp) / min(zi, zp) > 0.15) continue;
            vec4 c = texelFetch(Quarter, q, 0);
            a += c; aw += 1.0; mn = min(mn, c); mx = max(mx, c);
            float qd = texelFetch(QDepth, q, 0).r;
            if (qd < 0.995) { d1 += (exp2(qd * 20.0) - 1.0) * (c.a + 0.02); d1w += c.a + 0.02; }
        }
        if (aw > 0.0) { sp = a / aw; nb = aw; dsum = d1; dw = d1w; sky = d1w == 0.0; }
        else lost = true;                       // nothing: last frame's image stays
    }
    if (nb < 1.0) { mn = min(sp, vec4(1.0)); mx = sp; }
    if (CamDelta.w > 0.5) { fragColor = sp; return; }
    // this pixel's ray and distance: the fresh pixels' cloud distance, else its own terrain, else the sky (rotation
    // only)
    vec2 ndc = pc / Info.xy * 2.0 - 1.0;
    vec4 fa = InvViewProj * vec4(ndc, 1.0, 1.0);
    vec3 dir = normalize(fa.xyz / fa.w);
    vec4 clip;
    if (!sky && dw > 0.0) {
        float D = dsum / dw;
        bool cloud = true;
        if (zRaw < 0.99999) {
            vec4 s4 = InvViewProj * vec4(ndc, zRaw * 2.0 - 1.0, 1.0);
            cloud = D < 0.9 * length(s4.xyz / s4.w);
        }
        clip = PrevViewProj * vec4(dir * D + CamDelta.xyz - (cloud ? vec3(Ctl.y, 0.0, Ctl.z) : vec3(0.0)), 1.0);
    }
    else if (zRaw < 0.99999) {
        vec4 s4 = InvViewProj * vec4(ndc, zRaw * 2.0 - 1.0, 1.0);
        clip = PrevViewProj * vec4(s4.xyz / s4.w + CamDelta.xyz, 1.0);
    } else clip = PrevViewProj * vec4(dir, 0.0);
    if (clip.w <= 1e-6) { fragColor = sp; return; }
    vec2 uvP = clip.xy / clip.w * 0.5 + 0.5;
    if (any(lessThan(uvP, vec2(0.0))) || any(greaterThan(uvP, vec2(1.0)))) { fragColor = sp; return; }
    vec2 mv = uvP * Info.xy - pc;
    float m = length(mv);
    vec4 h = m < 0.1 ? texelFetch(Hist, ip, 0) : texture(Hist, uvP);
    if (lost) { fragColor = h; return; }
    float drift = smoothstep(0.01, 0.1, length(Ctl.yz)) * (few ? smoothstep(0.1, 0.75, m) : 1.0);
    float k = max(max(Ctl.x, smoothstep(0.1, 0.75, m)), drift);
    vec4 out4 = max(h - mx, mn - h);
    if (!few) k = max(k, smoothstep(0.05, 0.15, max(out4.a, out4.g)));
    vec4 hc = mix(h, clamp(h, mn, mx), k);
    float dv = drift * smoothstep(mix(0.06, 0.0, smoothstep(0.5, 2.0, m)), mix(0.3, 0.05, smoothstep(0.5, 2.0, m)),
                                                             max(abs(hc.a - sp.a), abs(hc.g - sp.g)));
    fragColor = mix(hc, sp, 0.9 * dv);
}
