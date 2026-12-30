#version 330


uniform sampler2D Wide;
uniform sampler2D Fine;
#ifndef BEAM
uniform sampler2D Beam;
#endif
const float TILE = 8.0;

layout(std140) uniform FarT {
    mat4 InvViewProj;
    vec4 MapW;
    vec4 MapF;
    vec4 Cam;
    vec4 Sun;      // direction to the light, evening glow 0..1
    vec4 Tint;
    vec4 Air;
    vec4 Pos;      // cam.xz mod 4096, bias of the wide map (blocks), spare
};

in vec2 texCoord;
out vec4 fragColor;

const float HBASE = -64.0;
float dec(vec2 v) { return (floor(v.x * 255.0 + 0.5) * 256.0 + floor(v.y * 255.0 + 0.5)) / 20.0 + HBASE; }

#ifdef BEAM
// the same walk with a cone of radius rad * t: stops where the cone may touch the ground
bool march(sampler2D map, vec4 O, float lg, float lift, vec3 dir, float t0, float t1, float rad, out float hit) {
    vec2 d = dir.xz;
    if (abs(d.x) < 1e-6) d.x = 1e-6;
    if (abs(d.y) < 1e-6) d.y = 1e-6;
    vec2 gd = d / O.z, g0 = -O.xy / O.z - 0.5;
    vec2 a = (vec2(-2.0) - g0) / gd, b = (vec2(O.w + 1.0) - g0) / gd, lo = min(a, b), hi = max(a, b);
    float t = max(t0, max(lo.x, lo.y)); t1 = min(t1, min(hi.x, hi.y));
    int top = int(lg), l = min(4, top);
    float base = Cam.x + lift, eps = 0.004 * O.z;
    for (int i = 0; i < 160; i++) {
        if (t >= t1) return false;
        float s = float(1 << l);
        vec2 c = floor((g0 + gd * t) / s), e = ((c + step(0.0, gd)) * s - g0) / gd;
        float te = min(max(min(e.x, e.y), t) + eps, t1), m = 0.0;
        ivec2 sz = textureSize(map, l) - 1;
        for (int j = -1; j <= 1; j++) for (int k = -1; k <= 1; k++) m = max(m, dec(texelFetch(map, clamp(ivec2(c) + ivec2(k, j), ivec2(0), sz), l).ba) - HBASE);
        if (min(dir.y * t, dir.y * te) - base - rad * te > m + HBASE) { t = te; l = min(l + 1, top); continue; }
        if (l == 0 || s * O.z * 0.5 < 2.0 * rad * t) { hit = t; return true; }
        l--;
    }
    hit = t; return true;
}
#else
bool gAbove = false;
bool march(sampler2D map, vec4 O, float lg, float lift, vec3 dir, float t0, float t1, out float hit) {
    vec2 d = dir.xz;
    if (abs(d.x) < 1e-6) d.x = 1e-6;
    if (abs(d.y) < 1e-6) d.y = 1e-6;
    vec2 gd = d / O.z, g0 = -O.xy / O.z - 0.5;
    // stay between the outermost samples
    vec2 a = (vec2(0.01) - g0) / gd, b = (vec2(O.w - 1.02) - g0) / gd, lo = min(a, b), hi = max(a, b);
    float t = max(t0, max(lo.x, lo.y)); t1 = min(t1, min(hi.x, hi.y));
    int top = int(lg), l = min(2, top);
    float base = Cam.x + lift, eps = 0.004 * O.z;
    bool clear = t0 > 25.0 && t0 > Cam.y + 1.0;
    for (int i = 0; i < 180; i++) {
        if (t >= t1) return false;
        vec2 g = g0 + gd * t;
        float s = float(1 << l);
        vec2 c = floor(g / s), e = ((c + step(0.0, gd)) * s - g0) / gd;
        float te = min(max(min(e.x, e.y), t) + eps, t1);
        vec4 v = texelFetch(map, ivec2(c), l);
        float y0 = dir.y * t - base, y1 = dir.y * te - base;
        if (min(y0, y1) > dec(v.ba)) { t = te; clear = true; l = min(l + 1, top); continue; }
        if (l > 0) { l--; continue; }
        // the cell's own patch: height is bilinear, so quadratic along the ray
        float h00 = dec(v.rg), h10 = dec(texelFetch(map, ivec2(c) + ivec2(1, 0), 0).rg), h01 = dec(texelFetch(map, ivec2(c) + ivec2(0, 1), 0).rg), h11 = dec(texelFetch(map, ivec2(c) + ivec2(1, 1), 0).rg);
        vec2 f0 = clamp(g - c, 0.0, 1.0), f1 = clamp(g0 + gd * te - c, 0.0, 1.0), fm = 0.5 * (f0 + f1);
        float a0 = y0 - mix(mix(h00, h10, f0.x), mix(h01, h11, f0.x), f0.y);
        float a1 = y1 - mix(mix(h00, h10, f1.x), mix(h01, h11, f1.x), f1.y);
        float am = 0.5 * (y0 + y1) - mix(mix(h00, h10, fm.x), mix(h01, h11, fm.x), fm.y);
        if (a0 > 0.0) clear = true;
        else if (!clear && !gAbove) { t = te; continue; }
        if (a0 <= 0.0) { hit = t; return true; }
        float tm = 0.5 * (t + te);
        if (am <= 0.0) { hit = mix(t, tm, a0 / (a0 - am)); return true; }
        if (a1 <= 0.0) { hit = mix(tm, te, am / (am - a1)); return true; }
        t = te; l = 1;
    }
    return false;
}
#endif

// ground height (relative to the camera) under a point beside it, from the finer map that has it; false outside both
bool ground(vec2 p, out float y) {
    vec2 g = (p - MapF.xy) / max(MapF.z, 1.0) - 0.5;
    if (MapF.w > 1.0 && min(g.x, g.y) > 0.0 && max(g.x, g.y) < MapF.w - 1.0) { y = Cam.x + dec(texelFetch(Fine, ivec2(g + 0.5), 0).rg); return true; }
    g = (p - MapW.xy) / max(MapW.z, 1.0) - 0.5;
    if (MapW.w > 1.0 && min(g.x, g.y) > 0.0 && max(g.x, g.y) < MapW.w - 1.0) { y = Cam.x + Pos.z + dec(texelFetch(Wide, ivec2(g + 0.5), 0).rg); return true; }
    return false;
}

void main() {
    vec4 far = InvViewProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 dir = normalize(far.xyz / far.w);
    float t = 0.0, start = Cam.y; bool fine = false, hit = false;
    float y0, y1;
    bool above = ground(vec2(0.0), y0) && y0 < -1.0;
#ifndef BEAM
    gAbove = above;
#endif
    if (above && ground(dir.xz * start, y1) && dir.y * start < y1) start = 24.0;
    else if (dir.y > 0.0 && dir.y * start > 4000.0) { fragColor = vec4(0.0); return; }
#ifdef BEAM
    start = 24.0;
    float rad = TILE * 0.75 * Tint.w + 0.0002;
    if (MapF.w > 1.0) {
        vec2 d = dir.xz + vec2(1e-6), a = (MapF.xy + MapF.z) / d, b = (MapF.xy + (MapF.w - 1.5) * MapF.z) / d, hi = max(a, b);
        float o1 = min(hi.x, hi.y) * 0.97;
        hit = march(Fine, MapF, Cam.w, 0.0, dir, start, o1, rad, t);
        start = max(start, o1);
    }
    if (!hit && MapW.w > 1.0) hit = march(Wide, MapW, Cam.z, Pos.z, dir, start, 1e6, rad, t);
    t *= 0.995;
#else
    vec4 bm = texelFetch(Beam, ivec2(gl_FragCoord.xy / TILE), 0);
    if (bm.a < 0.5) { fragColor = vec4(0.0); return; }
    start = max(start, exp2((floor(bm.r * 255.0 + 0.5) * 256.0 + floor(bm.g * 255.0 + 0.5)) / 65535.0 * 18.0) * 0.999 - 1.0);
    if (MapF.w > 1.0) {
        vec2 d = dir.xz + vec2(1e-6), a = (MapF.xy + MapF.z) / d, b = (MapF.xy + (MapF.w - 1.5) * MapF.z) / d, hi = max(a, b);
        float out1 = min(hi.x, hi.y);
        hit = fine = march(Fine, MapF, Cam.w, 0.0, dir, start, out1, t);
        start = max(start, out1);
    }
    if (!hit && MapW.w > 1.0) hit = march(Wide, MapW, Cam.z, Pos.z, dir, start, 1e6, t);
#endif
    if (!hit) { fragColor = vec4(0.0); return; }
    float q = clamp(log2(1.0 + t) / 18.0, 0.0, 1.0) * 65535.0, hb = floor(q / 256.0);
    fragColor = vec4(hb / 255.0, floor(q - hb * 256.0) / 255.0, fine ? 1.0 : 0.0, 1.0);
}
