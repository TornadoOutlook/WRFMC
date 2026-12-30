#version 330

#moj_import <minecraft:fog.glsl>


uniform sampler2D Dist;
#ifdef BLEND
uniform sampler2D SceneDepth;
#endif
uniform sampler2D Wide;
uniform sampler2D Fine;
uniform sampler2D WideCol;
uniform sampler2D FineCol;

layout(std140) uniform FarT {
    mat4 InvViewProj;
    vec4 MapW;
    vec4 MapF;
    vec4 Cam;
    vec4 Sun;
    vec4 Tint;
    vec4 Air;
    vec4 Pos;
};

in vec2 texCoord;
out vec4 fragColor;

const float HBASE = -64.0;
float dec(vec2 v) { return (floor(v.x * 255.0 + 0.5) * 256.0 + floor(v.y * 255.0 + 0.5)) / 20.0 + HBASE; }
float height(sampler2D map, vec2 g) {
    vec2 c = floor(g), f = g - c; ivec2 i = ivec2(c);
    return mix(mix(dec(texelFetch(map, i, 0).rg), dec(texelFetch(map, i + ivec2(1, 0), 0).rg), f.x),
               mix(dec(texelFetch(map, i + ivec2(0, 1), 0).rg), dec(texelFetch(map, i + ivec2(1, 1), 0).rg), f.x), f.y);
}
// ground colour between the map's points: of land from its land points only, of sea from its sea points, or the
// shores get outlines
vec4 ground(sampler2D map, sampler2D cols, vec2 g, bool sea) {
    vec2 c = floor(g), f = g - c; vec4 a = vec4(0.0), any = vec4(0.0); float w = 0.0;
    for (int k = 0; k < 4; k++) {
        ivec2 o = ivec2(k & 1, k >> 1), i = ivec2(c) + o; float b = (o.x == 1 ? f.x : 1.0 - f.x) * (o.y == 1 ? f.y : 1.0 - f.y) + 1e-4; vec4 v = texelFetch(cols, i, 0);
        any += v * b; if ((dec(texelFetch(map, i, 0).rg) < 0.05) == sea) { a += v * b; w += b; }
    }
    return w > 0.0 ? a / w : any / 1.0004;
}
float hash(vec2 p) { vec3 q = fract(vec3(p.xyx) * 0.1031); q += dot(q, q.yzx + 33.33); return fract((q.x + q.y) * q.z); }
float noise(vec2 p) {
    vec2 i = floor(p), f = fract(p); f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}

float farT(ivec2 i, out vec4 q) {
    q = texelFetch(Dist, i, 0);
    return q.a < 0.5 ? -1.0 : exp2((floor(q.r * 255.0 + 0.5) * 256.0 + floor(q.g * 255.0 + 0.5)) / 65535.0 * 18.0) - 1.0;
}

void main() {
    vec4 q; ivec2 px0 = ivec2(gl_FragCoord.xy);
    float t = farT(px0, q), seam = 1.0;
    vec4 far = InvViewProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 dir = normalize(far.xyz / far.w);
#ifdef BLEND
    float d = texelFetch(SceneDepth, px0, 0).r;
    if (d >= 1.0) discard;
    ivec2 sz = textureSize(SceneDepth, 0);
    if (d >= 0.9999997) {
        // Voxy past the depth buffer's end: the land behind this pixel; for a tree or ridge before something far off,
        // the land at its foot
        vec4 qd;
        for (int i = 1; i <= 3; i++) { float tb = farT(px0 - ivec2(0, min(px0.y, i * 5)), qd); if (tb > Cam.y && (t <= 0.0 || t > 1.5 * tb)) t = tb; }
    } else { vec4 s = InvViewProj * vec4(vec3(texCoord, d) * 2.0 - 1.0, 1.0); t = length(s.xyz / s.w); }
    if (t < Cam.y * 0.45) discard;
    float reach = float(sz.y) * 0.075, near = 1.0;
    for (int i = 1; i <= 12; i++) {
        float f = (float(i) - hash(gl_FragCoord.xy)) / 12.0; f = f * f;
        ivec2 o = px0 + ivec2(0, int(f * reach) + 1);
        if (o.y >= sz.y) break;
        vec4 qo;
        if (texelFetch(SceneDepth, o, 0).r < 1.0) continue;
        float to = farT(o, qo);
        if (to > 0.0 && to < t * (1.25 + 1.2 * f) + 24.0) near = f;
        break;
    }
    seam = 1.0 - smoothstep(0.0, 1.0, near);
    vec2 gf = (dir.xz * t - MapF.xy) / max(MapF.z, 1.0);
    q = vec4(0.0, 0.0, MapF.w > 1.0 && min(gf.x, gf.y) > 2.0 && max(gf.x, gf.y) < MapF.w - 2.0 ? 1.0 : 0.0, 1.0);
#endif
    if (t <= 0.0) discard;
    vec3 p = dir * t;
    bool fine = q.b > 0.5;
    vec4 O = fine ? MapF : MapW;
    vec2 g = clamp((p.xz - O.xy) / O.z - 0.5, vec2(1.0), vec2(O.w - 2.1));
    float hx, hz, h; vec4 c;
    if (fine) {
        h = height(Fine, g);
        hx = height(Fine, g + vec2(0.7, 0.0)) - height(Fine, g - vec2(0.7, 0.0)); hz = height(Fine, g + vec2(0.0, 0.7)) - height(Fine, g - vec2(0.0, 0.7));
        c = ground(Fine, FineCol, g, h < 0.05);
    } else {
        h = height(Wide, g);
        hx = height(Wide, g + vec2(0.7, 0.0)) - height(Wide, g - vec2(0.7, 0.0)); hz = height(Wide, g + vec2(0.0, 0.7)) - height(Wide, g - vec2(0.0, 0.7));
        c = ground(Wide, WideCol, g, h < 0.05);
    }
    vec2 gr = vec2(hx, hz) / (1.4 * O.z);
    bool sea = h < 0.05;
    float px = t * Tint.w; vec2 w = p.xz + Pos.xy;
    float n1 = noise(w / 7.0) - 0.5, n2 = noise(w / 23.0 + 7.3) - 0.5, n3 = noise(w / 90.0 + 3.1) - 0.5;
    float k1 = 1.0 - smoothstep(2.0, 6.0, px), k2 = 1.0 - smoothstep(6.0, 20.0, px), k3 = 1.0 - smoothstep(24.0, 80.0, px);
    float k0 = 1.0 - smoothstep(0.8, 2.5, px), n0 = noise(w / 2.6 + 3.7) - 0.5;
    float rough = 0.7 * n0 * k0 + 0.55 * n1 * k1 + 0.4 * n2 * k2 + 0.45 * n3 * k3;
    float st = smoothstep(0.12, 0.7, length(gr)) * (fine ? 0.5 : 1.0), k4 = 1.0 - smoothstep(40.0, 140.0, px);
    float r1 = abs(noise(w / 34.0 + 1.7) - 0.5) - 0.2, r2 = abs(noise(w / 120.0 + 5.1) - 0.5) - 0.2;
    float carve = st * (r1 * k2 + r2 * k4);
    float plain = 1.0 - 0.65 * smoothstep(0.55, 0.8, min(c.r, c.b));
    vec3 n = normalize(vec3(-gr.x, 1.0, -gr.y) + (sea ? vec3(0.0) : 0.5 * plain * vec3(n1 * k1 + n3 * k3, 0.0, n2 * k2) + st * 1.6 * vec3(r1 * k2 + r2 * k4, 0.0, (noise(w / 41.0 + 11.0) - 0.5) * k2 + (noise(w / 140.0 + 2.0) - 0.5) * k4)));
    vec3 col = c.rgb * (sea ? 1.0 : 1.0 + plain * (0.45 * rough + 0.7 * carve));
    float slope = length(gr);
    if (!sea) col = mix(col, vec3(0.47, 0.46, 0.45) * (1.0 + 0.3 * rough), 0.65 * smoothstep(0.9, 1.6, slope));
    // water as the game draws it close by, turning into a mirror of the sky with distance
    float mir = sea ? 0.7 * pow(1.0 - clamp(-dir.y, 0.0, 1.0), 4.0) * smoothstep(Cam.y, Cam.y + 3500.0, t) : 0.0;
    // the light: like the game's (flat ground full, sides darker), the sun picks out the slopes facing it
    float nd = dot(n, Sun.xyz), nl = 0.5 * (nd + sqrt(nd * nd + 0.02)), flat0 = max(Sun.y, 0.35);
    float up = 0.5 * (Sun.y + sqrt(Sun.y * Sun.y + 0.02)), face = clamp((nl - up) / flat0, -1.0, 0.35);
    float lit = 1.0 + 0.38 * face;
    lit *= mix(1.0, n.y, 0.25);
    // cloud shadow: the cloud pass draws it in detail on everything nearer than Pos.w, the map's own takes over from
    // there
    float shd = mix(1.0, mix(0.55, 1.0, c.a), smoothstep(0.75 * Pos.w, Pos.w, t));
    col *= shd * lit * Tint.rgb * mix(vec3(1.0), vec3(1.15, 0.95, 0.75), Sun.w * smoothstep(0.05, 0.6, dot(normalize(vec3(-gr.x, 1.0, -gr.y)), Sun.xyz) - Sun.y));
    col = mix(col, FogColor.rgb * mix(0.75, 1.0, c.a), mir);
    // the air in between
    float low = Air.w <= 0.0 ? (p.y < Air.w ? t * clamp((Air.w - p.y) / max(-p.y, 1.0), 0.0, 1.0) : 0.0) : (dir.y > 1e-4 ? min(t, Air.w / dir.y) : t);
    vec3 T = exp(-Air.x * t * vec3(0.8, 1.0, 1.3)) * exp(-3.0 * (Air.y * min(t, 6000.0) + Air.z * low));
    // and the end of the map
    if (!fine) {
        vec2 e = min(g, O.w - g) / O.w; float ed = min(e.x, e.y);
        T *= smoothstep(0.004, 0.07, ed);
    }
    if (T.g < 0.004) discard;
#ifdef BLEND
    float veil = 1.0 - exp(-Air.x * t);
    fragColor = vec4(mix(FogColor.rgb * veil, col * T + FogColor.rgb * (1.0 - T), seam), 1.0 - (1.0 - seam) * (1.0 - veil) * shd);
    if (fragColor.a < 0.004) discard;
#else
    fragColor = vec4(max(col * T + FogColor.rgb * (T.g - T), 0.0), T.g);
#endif
}
