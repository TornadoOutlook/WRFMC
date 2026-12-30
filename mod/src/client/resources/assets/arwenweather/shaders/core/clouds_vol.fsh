#version 330

#moj_import <minecraft:fog.glsl>

// ArWen volumetric clouds. Camera-relative world space in blocks.
uniform sampler2D FieldA;
uniform sampler2D FieldB;
uniform sampler2D FieldA0;
uniform sampler2D FieldB0;
uniform sampler2D Noise;
uniform sampler2D SceneDepth;
uniform sampler2D FarDist;
uniform sampler2D Vol;
uniform sampler2D Vol0;
uniform sampler2D FieldC;
uniform sampler2D Warp;
uniform sampler2D Puff;

layout(std140) uniform CloudVol {
    mat4 InvViewProj;
    vec4 FieldOrig;
    vec4 NoiseOff;
    vec4 LightDir;
    vec4 LightCol;
    vec4 SkyCol;
    vec4 Heights;     // hOff - cam.y, blocks per step, ymin - cam.y, ymax - cam.y
    vec4 Params;
    vec4 Extra;
    vec4 Flash;
    vec4 VolA;
    vec4 VolB;
    vec4 Obsc;
    vec4 Bolt;
    vec4 FogOrig;
    vec4 Levels;
    vec4 RoomA;
    vec4 RoomB;
};
vec3 rainVeil(vec3 dir) { return FogColor.rgb * (1.0 - 0.18 * smoothstep(0.1, 0.9, dir.y)) * mix(1.0, RoomB.w, smoothstep(0.02, 0.4, dir.y)); }
float gRoom = 0.0;

float repDepth(float d) { return clamp(log2(1.0 + d) / 20.0, 0.0, 0.99); }

in vec2 texCoord;
out vec4 fragColor;

const float PI = 3.14159265;

float hg(float c, float g) {
    float g2 = g * g;
    return (1.0 - g2) / pow(1.0 + g2 - 2.0 * g * c, 1.5);
}

float phase(float c, float s) {
    return mix(hg(c, -0.25 * s), hg(c, 0.65 * s), 0.72);
}

float remap(float v, float l0, float h0, float l1, float h1) {
    return l1 + (v - l0) * (h1 - l1) / max(1e-4, h0 - l0);
}

vec4 noise3(vec3 q, float tile) {
    // each projection is sheared by the third axis so no lookup is constant along an axis (no streaks)
    vec4 a = texture(Noise, (q.xz + q.y * vec2(0.23, 0.17)) / tile);
    vec4 b = texture(Noise, (q.xy + q.z * vec2(0.19, 0.27)) / tile + vec2(0.31, 0.17));
    vec4 c = texture(Noise, (q.zy + q.x * vec2(0.21, 0.13)) / tile + vec2(0.63, 0.41));
    vec4 m = (a + b + c) * (1.0 / 3.0);
    return clamp((m - 0.5) * 1.35 + 0.5, 0.0, 1.0);
}

float hash3(ivec3 c) {
    uvec3 v = uvec3(c) * uvec3(1597334673u, 3812015801u, 2798796415u);
    uint n = (v.x ^ v.y ^ v.z) * 1597334673u;
    n ^= n >> 15; n *= 2246822519u; n ^= n >> 13;
    return float(n >> 8) * (1.0 / 16777216.0);
}

// one period of the puff texture per unit of u (two fetches: neighbouring z slices, 1 texel wrap border per slice)
vec4 puff3(vec3 u) {
    vec3 v = fract(u) * 64.0;
    float zf = v.z - 0.5;
    float z0 = floor(zf), t = zf - z0;
    float za = mod(z0 + 64.0, 64.0), zb = mod(z0 + 65.0, 64.0);
    vec2 a = (vec2(mod(za, 8.0), floor(za / 8.0)) * 66.0 + 1.0 + v.xy) / 528.0;
    vec2 b = (vec2(mod(zb, 8.0), floor(zb / 8.0)) * 66.0 + 1.0 + v.xy) / 528.0;
    return mix(texture(Puff, a), texture(Puff, b), t);
}

vec4 puffS(vec3 q, vec3 o, float s) {
    float w = clamp((s - 1.0) * 0.5, 0.0, 1.0);
    if (w < 0.02) return puff3(q + o);
    if (w > 0.98) return puff3(q / 3.0 + o);
    return mix(puff3(q + o), puff3(q / 3.0 + o), w);
}

vec3 warpN(vec3 u) {
    vec3 v = fract(u / 32.0) * 128.0;
    float zf = v.z - 0.5;
    float z0 = floor(zf), t = zf - z0;
    float za = mod(z0 + 128.0, 128.0), zb = mod(z0 + 129.0, 128.0);
    vec2 a = (vec2(mod(za, 16.0), floor(za / 16.0)) * 130.0 + 1.0 + v.xy) / vec2(2080.0, 1040.0);
    vec2 b = (vec2(mod(zb, 16.0), floor(zb / 16.0)) * 130.0 + 1.0 + v.xy) / vec2(2080.0, 1040.0);
    return mix(texture(Warp, a).rgb, texture(Warp, b).rgb, t);
}

float vnoise(vec3 x, int period) {
    vec3 fl = floor(x);
    vec3 f = x - fl;
    f = f * f * (3.0 - 2.0 * f);
    ivec3 i = ivec3(fl);
    ivec3 i0 = ivec3((i.x % period + period) % period, i.y, (i.z % period + period) % period);
    ivec3 i1 = ivec3((i0.x + 1) % period, i.y + 1, (i0.z + 1) % period);
    float a = mix(mix(hash3(ivec3(i0.x, i0.y, i0.z)), hash3(ivec3(i1.x, i0.y, i0.z)), f.x),
                  mix(hash3(ivec3(i0.x, i1.y, i0.z)), hash3(ivec3(i1.x, i1.y, i0.z)), f.x), f.y);
    float b = mix(mix(hash3(ivec3(i0.x, i0.y, i1.z)), hash3(ivec3(i1.x, i0.y, i1.z)), f.x),
                  mix(hash3(ivec3(i0.x, i1.y, i1.z)), hash3(ivec3(i1.x, i1.y, i1.z)), f.x), f.y);
    return mix(a, b, f.z);
}

// three independent value noises for the price of one (the same 8 corners, three numbers from each): for the warps
vec3 hash33(ivec3 c) {
    uvec3 v = uvec3(c) * uvec3(1597334673u, 3812015801u, 2798796415u);
    uint n = (v.x ^ v.y ^ v.z) * 1597334673u;
    n ^= n >> 15; n *= 2246822519u; n ^= n >> 13;
    return vec3(uvec3(n, n * 3266489917u, (n ^ (n >> 11)) * 668265263u) >> 8) * (1.0 / 16777216.0);
}
vec3 vnoise3(vec3 x, int period) {
    vec3 fl = floor(x);
    vec3 f = x - fl;
    f = f * f * (3.0 - 2.0 * f);
    ivec3 i = ivec3(fl);
    ivec3 a = ivec3((i.x % period + period) % period, i.y, (i.z % period + period) % period);
    ivec3 b = ivec3((a.x + 1) % period, i.y + 1, (a.z + 1) % period);
    return mix(mix(mix(hash33(a), hash33(ivec3(b.x, a.y, a.z)), f.x), mix(hash33(ivec3(a.x, b.y, a.z)), hash33(ivec3(b.x, b.y, a.z)), f.x), f.y),
               mix(mix(hash33(ivec3(a.x, a.y, b.z)), hash33(ivec3(b.x, a.y, b.z)), f.x), mix(hash33(ivec3(a.x, b.y, b.z)), hash33(b), f.x), f.y), f.z);
}

// base/top: with a volume, the volume's cloudy extent (top <= base: clear column); pbase: the 2-D cloud base the
// precipitation shafts hang from
struct Col { float base; float top; float cover; float path; float rain; float snow; float pbase; float low; };
// FieldB g: 0 no data, 1 data, 0.5 data and the lowest cloud lies on the model's ground (fog, hill cloud: Col.low)
const float PBM = 5100.0;   // range of FieldB a (the 2-D cloud base), m: 20 m a step
float vld(float g) { return clamp(g * 2.0, 0.0, 1.0); }
float lowOf(float g) { return g > 0.49 ? clamp((1.0 - g) * 2.0, 0.0, 1.0) : 0.0; }

bool useVol() { return VolB.x > 0.5; }
bool clearCol(Col c) { return useVol() ? c.top <= c.base : c.cover < 0.01; }

bool inField(vec2 uv) { return all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0))); }

const float FTEX = 512.0;
vec3 lvl(vec2 rel, float n) {
    vec2 d = rel * FieldOrig.w - 0.5;
    float m = max(abs(d.x), abs(d.y)), s = 1.0, k = 0.0;
    while (k < n - 1.0 && m > s * (0.5 - 2.0 / FTEX)) { s *= 2.0; k += 1.0; }
    if (m > 0.5 * s) return vec3(0.0, 0.0, -1.0);
    return vec3(d / s + 0.5, k);
}
vec2 fuv(vec3 l) {
    vec2 q = vec2(mod(l.z, 2.0), floor(l.z * 0.5));
    return (q + clamp(l.xy, vec2(0.5 / FTEX), vec2(1.0 - 0.5 / FTEX))) * 0.5;
}

Col column(vec2 xz) {
    Col c;
    vec3 l = lvl(xz - FieldOrig.xy, Levels.x);
    vec4 a = vec4(0.0), b = vec4(0.0);
    if (l.z >= 0.0) { vec2 uv = fuv(l); a = texture(FieldA, uv); b = texture(FieldB, uv); }
    float w = Extra.y;
    if (w < 1.0) {
        // cross-fade from the previous field: cover/path/rain linearly, heights weighted by cover
        vec3 l0 = lvl(xz - Extra.zw, Levels.y);
        vec4 a0 = vec4(0.0), b0 = vec4(0.0);
        if (l0.z >= 0.0) { vec2 uv0 = fuv(l0); a0 = texture(FieldA0, uv0); b0 = texture(FieldB0, uv0); }
        float c1 = a.b * vld(b.g) * w, c0 = a0.b * vld(b0.g) * (1.0 - w);
        vec2 hb = (c1 + c0) > 1e-5 ? (a.rg * c1 + a0.rg * c0) / (c1 + c0) : a.rg;
        float pb = (c1 + c0) > 1e-5 ? (b.a * c1 + b0.a * c0) / (c1 + c0) : b.a;
        if (useVol()) {
            // the volumes are blended, so the march bounds are the union of both extents
            bool n1 = a.g > a.r, n0 = a0.g > a0.r && w < 0.999;
            hb = n1 && n0 ? vec2(min(a.r, a0.r), max(a.g, a0.g)) : n1 ? a.rg : n0 ? a0.rg : vec2(0.0);
        }
        c.cover = c1 + c0;
        c.base = Heights.x + hb.x * 255.0 * Heights.y;
        c.top = Heights.x + hb.y * 255.0 * Heights.y;
        c.pbase = useVol() ? Heights.x + pb * PBM / VolA.y : c.base;
        c.path = mix(a0.a * a0.a, a.a * a.a, w) * 4.0;
        c.rain = mix(b0.r * b0.r, b.r * b.r, w) * 50.0;
        c.snow = mix(b0.b, b.b, w);
        c.low = mix(lowOf(b0.g), lowOf(b.g), w);
        return c;
    }
    c.base = Heights.x + a.r * 255.0 * Heights.y;
    c.top = Heights.x + a.g * 255.0 * Heights.y;
    c.cover = a.b * vld(b.g);
    c.low = lowOf(b.g);
    c.path = a.a * a.a * 4.0;
    c.rain = b.r * b.r * 50.0;
    c.snow = b.b;
    c.pbase = useVol() ? Heights.x + b.a * PBM / VolA.y : c.base;
    return c;
}

// one level of the volume atlas at field uv (rows clamped half a texel inside the tile: no bleed between levels)
float volLevel(sampler2D tex, vec3 l, int k) {
    int t = k >> 2;
    vec2 tile = vec2(float(t & 3), float(t >> 2));
    vec2 inner = clamp(l.xy, vec2(0.5 / 256.0), vec2(1.0 - 0.5 / 256.0));
    vec2 q = vec2(mod(l.z, 2.0), floor(l.z * 0.5));
    vec4 v = texture(tex, (q + (tile + inner) * 0.25) * 0.5);
    int ch = k & 3;
    return ch == 0 ? v.r : ch == 1 ? v.g : ch == 2 ? v.b : v.a;
}

float volAt(sampler2D tex, vec3 uv, float s) {
    float n = VolB.y - 1.0;
    if (s < 0.0 || s > n || uv.z < 0.0) return 0.0;
    int k0 = int(floor(s));
    int k1 = min(k0 + 1, int(n));
    float e = mix(volLevel(tex, uv, k0), volLevel(tex, uv, k1), s - float(k0));
    return e * e * VolB.z;
}

// model cloud water (g/m3) at camera-relative p, cross-faded between the previous and the current volume
float lwcAt(vec3 p) {
    float zm = (p.y - VolA.x) * VolA.y;
    if (zm < 0.0) return 0.0;
    float a = VolA.z, cq = VolA.w;
    float s = (-a + sqrt(a * a + 4.0 * cq * zm)) / (2.0 * cq);
    float l = volAt(Vol, lvl(p.xz - FieldOrig.xy, Levels.x), s);
    float w = Extra.y;
    if (w < 1.0 && VolB.w > 0.5) l = mix(volAt(Vol0, lvl(p.xz - Extra.zw, Levels.y), s), l, w);
    return l;
}

float layerness(vec2 xz, float top) {
    if (!useVol()) return 0.0;
    float n = 0.0;
    for (int i = 0; i < 4; i++) {
        vec2 o = vec2(i == 0 ? 96.0 : i == 1 ? -96.0 : 0.0, i == 2 ? 96.0 : i == 3 ? -96.0 : 0.0) ;
        vec3 l = lvl(xz + o - FieldOrig.xy, Levels.x);
        if (l.z < 0.0) continue;
        vec4 a = texture(FieldA, fuv(l));
        float tn = Heights.x + a.g * 255.0 * Heights.y;
        n += a.g > a.r ? 1.0 - smoothstep(6.0, 20.0, abs(tn - top)) : 0.0;
    }
    return smoothstep(2.5, 4.0, n);
}
float cloudWater(vec2 xz) {
    float m = 0.0;
    for (int i = 0; i < 5; i++) {
        vec2 o = vec2(i == 1 ? 10.0 : i == 2 ? -10.0 : 0.0, i == 3 ? 10.0 : i == 4 ? -10.0 : 0.0);
        vec3 l = lvl(xz + o - FieldOrig.xy, Levels.x);
        if (l.z < 0.0) continue;
        vec4 a = texture(FieldA, fuv(l));
        m = max(m, a.a * a.a * 4000.0 / (max((a.g - a.r) * 255.0 * Heights.y, 6.0) * VolA.y));
    }
    return m;
}
float gZoom = 1.0;
float gSd = -1e9, gS0 = 0.0;
float gStrat = 0.0;
float stratOf(sampler2D tex, vec2 rel, float n) {
    float wet = 0.0, all_ = 1.0;
    for (int i = 0; i < 5; i++) {
        vec2 o = vec2(i == 1 ? 160.0 : i == 2 ? -160.0 : 0.0, i == 3 ? 160.0 : i == 4 ? -160.0 : 0.0);
        vec3 l = lvl(rel + o, n);
        if (l.z < 0.0) continue;
        vec4 a = texture(tex, fuv(l));
        float pth = a.a * a.a * 4000.0;
        all_ *= smoothstep(15.0, 60.0, pth);
        if (all_ <= 0.0) return 0.0;
        wet = max(wet, pth / (max((a.g - a.r) * 255.0 * Heights.y, 60.0) * VolA.y));
        if (wet >= 0.26) return 0.0;
    }
    return all_ * (1.0 - smoothstep(0.08, 0.26, wet));
}
float stratiform(vec2 xz) {
    float s = stratOf(FieldA, xz - FieldOrig.xy, Levels.x), w = Extra.y;
    return w < 1.0 ? mix(stratOf(FieldA0, xz - Extra.zw, Levels.y), s, w) : s;
}
float gRes = 1.0;
float gPix = 0.002;   // radians per pixel
float gDy = 1.0;
bool gFar = false;
bool gTap = false;
float gIce = 0.0;
float gNr = -1.0, gLay = 0.0;
float gNear = 0.0;
float gWm = 0.0;
float gThin = 0.0;
vec3 gW = vec3(0.0);
// weight of a noise octave by the pixels one of its cells covers: under ~2 pixels it is only grain, so it goes to its
// mean
float octW(float cell, float px) { return smoothstep(2.0 * px, 6.0 * px, cell); }
vec2 densityVol(vec3 p, Col c, bool cheap, float dist) {
    vec3 q = p + vec3(NoiseOff.x, NoiseOff.y, NoiseOff.z);
    vec3 pw = p;
    if (!cheap || dot(gW, gW) == 0.0) {
        vec4 wn = texture(Noise, (q.xz + q.y * vec2(0.23, 0.17)) / 900.0 + vec2(0.37, 0.11));
        pw += vec3((wn.a - 0.5) * 30.0, (wn.r - 0.5) * 6.0, (wn.g - 0.5) * 30.0);
    }
    float fine = cheap ? 0.0 : 1.0 - smoothstep(1500.0, 4000.0, dist);
    float fpx = dist / max(gZoom, 1e-3) * gPix;
    float thick0 = max(3.0, c.top - c.base);
    // deep cloud (congestus and up): its bulges are hundreds of metres, the 120 m octaves read as gravel on a km face
    float gs = mix(1.0, 3.0, smoothstep(50.0, 220.0, thick0));
    float fpA = fpx / max(gDy, mix(1.0, 0.03, 1.0 - smoothstep(40.0, 120.0, thick0)));
    float lay = 0.0;
    if (!cheap) { if (thick0 < 70.0) lay = layerness(p.xz, c.top) * (1.0 - smoothstep(40.0, 70.0, thick0)); gLay = lay; if (!gTap) gNear = (1.0 - smoothstep(350.0, 900.0, dist)) * smoothstep(60.0, 140.0, thick0); if (!gTap) gWm = dist < 1800.0 ? mix(cloudWater(p.xz), 0.0, smoothstep(800.0, 1800.0, dist)) : 0.0; }
    if (!cheap && !gTap) {      // (taps are 160 blocks apart: reused over a few steps)
        if (thick0 > 100.0 && abs(dist - gSd) > 8.0 + 0.008 * dist) { gSd = dist; gS0 = stratiform(p.xz); }
        gStrat = thick0 > 100.0 ? gS0 * smoothstep(100.0, 200.0, thick0) : 0.0;
    }
    vec3 wv = vec3(1.0, mix(1.0, 0.25, lay), 1.0);
    if (!cheap) {
    vec3 wq = q / 64.0;
    pw += (vnoise3(wq, 32) - 0.5)
          * vec3(22.0, 14.0, 22.0) * wv;
    vec3 wq2 = q / 22.0 + vec3(3.7, 1.3, 8.9);
    if (fine > 0.0) pw += fine * (vnoise3(wq2, 128) - 0.5)
          * vec3(18.0, 14.0, 18.0) * wv * mix(1.0, 0.5, lay);
    // small cauliflower bulges on the near faces (~120 m)
    float f2 = 1.0 - smoothstep(900.0, 2400.0, dist);
    vec3 wq3 = q / (8.0 * gs) + vec3(9.1, 4.7, 2.3);
    f2 *= 1.0 - lay;
    if (false) pw += sqrt(gs) * f2 * (vec3(vnoise(wq3, 256), vnoise(wq3 + vec3(3.9, 8.3, 6.1), 256), vnoise(wq3 + vec3(1.7, 5.3, 11.9), 256)) - 0.5)
          * vec3(9.0, 8.0, 9.0);
    gW = pw - p;
    } else if (dot(gW, gW) > 0.0) pw = p + gW;
    float lwc = lwcAt(pw);
    float pbS = c.pbase;
    if (Extra.y >= 1.0) {
        vec3 l = lvl(pw.xz - FieldOrig.xy, Levels.x);
        vec2 tx = l.xy * FTEX - 0.5, fi = floor(tx), fr = tx - fi;
        vec2 uvb = (fi + fr * fr * (3.0 - 2.0 * fr) + 0.5) / FTEX;
        if (l.z >= 0.0) pbS = Heights.x + texture(FieldB, fuv(vec3(uvb, l.z))).a * PBM / VolA.y;
    }
    float ab = p.y - pbS;
    if (lwc < 0.002 && (ab <= -6.0 || ab >= 25.0)) return vec2(-1.0, 0.0);
    float bj = abs(ab) < 6.0 ? (vnoise(vec3(q.x / 56.0, 3.0, q.z / 56.0), 64) - 0.5) * 4.0 : 0.0;
    // the model's water below the condensation level (240 m interpolation + warp) is cut: a level base sheet
    float bcut = smoothstep(-1.0, 3.0, ab - bj);
    lwc *= mix(1.0, bcut, smoothstep(-38.0, -12.0, ab));
    if (ab > -6.0 && ab < 25.0) lwc = max(lwc, lwcAt(pw + vec3(0.0, 25.0 - max(ab, 0.0), 0.0)) * bcut);
    if (lwc < 0.002) return vec2(-1.0, 0.0);
    if (cheap) lay = gLay;
    if (!cheap) gThin = thick0 > 60.0 && lwcAt(pw + vec3(0.0, 40.0, 0.0)) < 0.002 && lwcAt(pw - vec3(0.0, 40.0, 0.0)) < 0.002 ? 1.0 : 0.0;
    if (gThin > 0.5) {
        if (!cheap) { lay = layerness(p.xz, c.top); gLay = lay; gNear = 0.0; }
        c.base = p.y - 15.0; c.top = p.y + 15.0; thick0 = 30.0; gs = 1.0;
    }
    float thick = max(3.0, c.top - c.base);
    float h = clamp((p.y - c.base) / thick, 0.0, 1.0);
    float deep = smoothstep(25.0, 120.0, thick);
    float cb = smoothstep(120.0, 400.0, thick);   // 1.8-6 km deep: towering/storm cloud
    float zmI = (p.y - VolA.x) * VolA.y;
    float lws = lwc / max(1.0, gWm / 0.08 * (1.0 - smoothstep(5500.0, 7000.0, zmI)));
    float cv = smoothstep(0.0, 1.0, log(max(lws, 0.0005) / 0.003) * 0.161);
    // height above sea: ice cloud (cirrus, anvil fringe) above ~6 km, altocumulus cloudlets in thin mid-level layers
    float zm = (p.y - VolA.x) * VolA.y;
    float low = c.low * (1.0 - smoothstep(60.0, 110.0, p.y - c.pbase));
    float ice = smoothstep(6500.0, 8000.0, zm) * (1.0 - smoothstep(0.5, 0.8, cv));
    float acm = smoothstep(1800.0, 2600.0, zm) * (1.0 - smoothstep(5000.0, 6500.0, zm)) * (1.0 - smoothstep(25.0, 50.0, thick));
    vec3 qs = q * vec3(1.0, mix(1.6, 1.1, deep), 1.0);
    float nr = cheap && gNr >= 0.0 ? gNr : clamp((vnoise(qs / 128.0, 16) * 0.65 + vnoise(qs / 64.0 + vec3(5.1, 0.0, 9.7), 32) * 0.35 - 0.5) * 1.6 + 0.5, 0.0, 1.0);
    if (!cheap) { nr = mix(0.5, nr, smoothstep(2.0 * fpA, 5.0 * fpA, 90.0)); gNr = nr; }
    vec3 qb = q * vec3(1.0, 1.3, 1.0) + vec3(0.0, -NoiseOff.w * 0.15, 0.0);
    float kS = smoothstep(2.0 * fpA, 5.0 * fpA, 20.0 * gs);
    vec4 pf = gFar || kS <= 0.0 ? vec4(0.5) : mix(vec4(0.5), puffS(qb / 80.0, vec3(0.37, 0.0, 0.71), gs), kS);
    float pz = pf.r;
    float bnr = clamp((mix(pz, pf.a, cb * 0.7) - 0.40) * 2.0 + 0.5, 0.0, 1.0);
    float shape = nr * 0.25 + bnr * 0.75;
    // tall clouds have puffs of 60+ blocks: close up that is a smooth face, so near ones carry 20/10 block lobes too
    float sm = 0.0;
    if (gNear > 0.0 && !gFar && !cheap) { vec4 ps = puff3(qb / 80.0 + vec3(0.13, 0.0, 0.47)); sm = (ps.r * 0.65 + ps.g * 0.35 - 0.45) * gNear; }
    shape = clamp(shape + sm * 0.9, 0.0, 1.0);
    float cvL = clamp(lws / 0.45, 0.0, 1.0);
    float cvs = mix(cv, cvL, smoothstep(60.0, 160.0, thick) * (1.0 - smoothstep(0.5, 1.0, ice + acm)) * (1.0 - gStrat));
    float d = clamp(remap(cvs, (1.0 - shape) * 0.85, 1.0, 0.0, 1.0), 0.0, 1.0);
    float cu = (1.0 - lay) * (1.0 - smoothstep(0.3, 0.8, ice + acm)) * (1.0 - cb * 0.7) * (1.0 - gStrat) * (1.0 - low);
    if (cu > 0.0) {
        float gC = clamp(max(thick0 / 70.0, 4.5 / max(VolA.y, 0.5)), 0.35, 3.0);
        float fpC = mix(min(fpx * 1.4, fpA), fpA, lay);
        float kC = smoothstep(2.0 * fpC, 5.0 * fpC, 20.0 * gC);
        vec4 pc = gFar || kC <= 0.0 ? vec4(0.5) : mix(vec4(0.5), (gC < 1.0 ? mix(puff3(qb / 28.0 + vec3(0.61, 0.0, 0.23)), puff3(qb / 80.0 + vec3(0.61, 0.0, 0.23)), (gC - 0.35) / 0.65) : puffS(qb / 80.0, vec3(0.61, 0.0, 0.23), gC)), kC);
        float lob = clamp((pc.r * 0.6 + pc.g * 0.4 - 0.42) * 2.0 + 0.5, 0.0, 1.0) * 0.62 + pc.b * 0.38;
        float ls = cv * 0.55 + lob * 0.45 - h * h * 0.12 + (1.0 - smoothstep(0.0, 6.0, ab)) * 0.05;
        float dc = smoothstep(0.5, 0.6, ls + sm * 0.4);
        d = mix(d, max(dc, smoothstep(0.85, 1.0, cv) * d), cu);
    }
    if (!cheap) gIce = ice;
    float sheet = max(ice, gStrat);
    if (low > 0.0) d = mix(d, smoothstep(0.0, 0.55, cv - 0.45 * (1.0 - shape)), low);
    if (sheet > 0.0) d = mix(d, smoothstep(0.0, 0.4, cv) * (0.5 + 0.5 * shape), sheet);
    // altocumulus: the 240 m grid sees a smooth sheet, real Ac is an array of rounded cloudlets ~150 m across with
    // blue gaps between them
    if (acm > 0.0 && gFar) d *= mix(1.0, 0.5, acm);
    else if (acm > 0.0) {
        float ac = clamp(160.0 / max(VolA.y, 0.5), 10.0, 40.0);
        vec3 qa = q / vec3(ac, 0.6 * ac, ac) + vec3(3.3, 0.0, 8.1);
        float a2 = octW(0.45 * ac, fpA);
        float an = vnoise(qa, 256) * 0.75 + (a2 > 0.0 ? mix(0.5, vnoise(qa * 2.2 + vec3(1.1, 0.0, 5.3), 512), a2) : 0.5) * 0.25;
        d *= mix(1.0, mix(0.5, smoothstep(0.36, 0.64, an), min(fine, smoothstep(2.0 * fpA, 5.0 * fpA, ac))), acm);
    }
    if (d <= 0.0) return vec2(0.0);
    float ero = 0.1;
    float fade = cheap || gTap ? 0.0 : 1.0 - smoothstep(700.0, 2200.0, dist);
    if (fade > 0.0) {
        vec3 qe = q * vec3(1.0, 1.6, 1.0) + vec3(0.0, -NoiseOff.w * 0.4, 0.0);
        vec4 pe = puffS(qe / 64.0, vec3(0.13, 0.0, 0.59), gs);
        float en = clamp((pe.a - 0.5) * 1.7 + 0.5, 0.0, 1.0);
        float eb = clamp((pe.g - 0.47) * 2.4 + 0.5, 0.0, 1.0);
        float eN = mix(1.0 - en, eb, clamp(h * 2.0, 0.0, 1.0)) * mix(0.3, 0.48, clamp(h * 2.0, 0.0, 1.0)) * mix(0.35, 1.0, smoothstep(2.0, 14.0, ab));
        ero = mix(ero, eN * mix(1.0, 0.35, lay) * mix(1.0, 0.45, smoothstep(60.0, 160.0, thick0)), fade);
    }
    // erode only the soft fringe, the core (d ~ 1) keeps its water
    d = clamp(remap(d, ero * (1.0 - d * 0.7), 1.0, 0.0, 1.0), 0.0, 1.0);
    d = clamp(remap(d, (1.0 - cb) * (1.0 - lay) * h * h * 0.35, 1.0, 0.0, 1.0), 0.0, 1.0);
    float conv = max(smoothstep(40.0, 120.0, thick), cu * smoothstep(10.0, 28.0, thick)) * (1.0 - ice) * (1.0 - gStrat) * (1.0 - low);
    float soft = max(low, max(max(1.0 - smoothstep(mix(0.3, 0.05, conv), mix(0.65, 0.2, conv), cv), 1.0 - smoothstep(6.0, 16.0, thick)), ice));
    float dHard = smoothstep(0.2, 0.45, d);
    float body = smoothstep(0.1, 0.35, cv) * (1.0 - ice);
    float dSoft = smoothstep(0.02, 0.85, d) * mix(mix(0.25, 0.8, body), 1.0, smoothstep(0.15, 0.75, cv));
    if (fade > 0.0) {
        vec3 qw = q * vec3(1.0, 2.5, 1.0) / 6.0 + vec3(NoiseOff.w * 0.05, 0.0, 0.0);
        float w1 = octW(6.0, fpx * 1.3), w2 = octW(2.9, fpx * 1.3);
        float wisp = clamp(((w1 > 0.0 ? mix(0.5, vnoise(qw, 256), w1) : 0.5) * 0.6 + (w2 > 0.0 ? mix(0.5, vnoise(qw * 2.1 + vec3(4.3, 1.1, 7.7), 512), w2) : 0.5) * 0.4 - 0.5) * 2.0 + 0.5, 0.0, 1.0);
        dSoft *= mix(1.0, 0.2 + 0.8 * wisp, fade * (1.0 - dSoft * 0.5));
    }
    if (ice > 0.0 && !cheap) {
        vec3 qf = vec3(q.x / 70.0, q.y / 2.5, (q.z + 25.0 * sin(q.x / 110.0) + 6.0 * q.y) / 4.0);
        float fib = clamp((vnoise(qf, 256) * 0.65 + vnoise(qf * 2.3 + vec3(1.3, 4.1, 2.7), 512) * 0.35 - 0.5) * 2.6 + 0.5, 0.0, 1.0);
        dSoft = mix(dSoft, smoothstep(0.02, 0.85, d) * fib * fib, ice);
    } else if (ice > 0.0) dSoft *= mix(1.0, 0.4, ice);
    d = mix(dHard, dSoft, soft * mix(0.85, 1.0, ice));
    float k = clamp(mix(0.15, 0.05, ice) * VolA.y * mix(lws, lwc, body) * 1.3, mix(mix(0.3, mix(0.04, 0.09, body), soft), 0.01, ice), 0.8);
    return vec2(d, k);
}

float lwcCol(vec3 l1, vec3 l0, float y) {
    float zm = (y - VolA.x) * VolA.y;
    if (zm < 0.0) return 0.0;
    float a = VolA.z, cq = VolA.w, s = (-a + sqrt(a * a + 4.0 * cq * zm)) / (2.0 * cq);
    float l = volAt(Vol, l1, s);
    return Extra.y < 1.0 && VolB.w > 0.5 ? mix(volAt(Vol0, l0, s), l, Extra.y) : l;
}
// z: share of the column's water that is above p (0..1), from the water itself: with the column bounds it jumped from
// cell to cell
vec3 ownLayer(vec3 p, float soft) {
    vec3 l1 = lvl(p.xz - FieldOrig.xy, Levels.x), l0 = lvl(p.xz - Extra.zw, Levels.y);
    float dn = 0.0, up = 0.0, cd = 1.0, cu = 1.0, e0 = 0.0, wu = 0.0, wd = 0.0;
    for (int i = 0; i < 3; i++) {
        float d = i == 0 ? 18.0 : i == 1 ? 80.0 : 280.0, e1 = i == 0 ? 38.0 : i == 1 ? 150.0 : 450.0;
        float ld = lwcCol(l1, l0, p.y - d), lu = lwcCol(l1, l0, p.y + d);
        cd *= smoothstep(0.001, 0.012, ld); cu *= smoothstep(0.001, 0.012, lu);
        wd += ld * (e1 - e0); wu += lu * (e1 - e0);
        dn += cd * (e1 - e0); up += cu * (e1 - e0); e0 = e1;
    }
    if (p.y + 450.0 < Heights.w) wu += lwcCol(l1, l0, p.y + 620.0) * 350.0 + lwcCol(l1, l0, p.y + 1200.0) * 900.0;
    return vec3((dn + soft) / (dn + up + 2.0 * soft + 5.0), dn + up + 6.0, (wu + 0.002) / (wu + wd + 0.004));
}

// density (0..1) and extinction scale (per block) at p
vec2 density(vec3 p, Col c, bool cheap, float dist) {
    if (useVol()) return densityVol(p, c, cheap, dist);
    if (c.cover < 0.01) return vec2(0.0);
    float thick = max(3.0, c.top - c.base);
    vec3 q = p + vec3(NoiseOff.x, NoiseOff.y, NoiseOff.z);
    float bj = (vnoise(vec3(q.x / 56.0, 3.0, q.z / 56.0), 64) - 0.5) * min(0.14 * thick, 9.0);
    float h = (p.y - c.base - bj) / thick;
    if (h < 0.0 || h > 1.0) return vec2(0.0);
    // deep (convective) layers: rounder towers, thin layers: flat stratiform
    float deep = smoothstep(25.0, 120.0, thick);
    float prof = smoothstep(0.0, mix(0.15, 0.06, deep), h) * (1.0 - smoothstep(mix(0.55, 0.75, deep), 1.0, h));
    vec3 qs = q * vec3(1.0, mix(1.6, 1.1, deep), 1.0);
    float nr = clamp((vnoise(qs / 128.0, 16) * 0.65 + vnoise(qs / 64.0 + vec3(5.1, 0.0, 9.7), 32) * 0.35 - 0.5) * 1.6 + 0.5, 0.0, 1.0);
    float na = vnoise(qs / 256.0 + vec3(31.7, 0.0, 3.3), 8);
    // billows: mid-scale lumps about the size of the cloud depth, so tops are cauliflowered, not a plateau
    vec3 qb = q * vec3(1.0, 1.3, 1.0) + vec3(0.0, -NoiseOff.w * 0.15, 0.0);
    float bnr = clamp((vnoise(qb / 32.0 + vec3(13.3, 0.0, 7.1), 64) * 0.65 + vnoise(qb / 16.0 + vec3(2.9, 0.0, 23.9), 128) * 0.35 - 0.5) * 1.6 + 0.5, 0.0, 1.0);
    float shape = nr * 0.42 + na * 0.2 + bnr * 0.38;
    // towers: the cover-limited region shrinks with height (anvil-free cumulus taper)
    float cov = c.cover;
    // cumulus taper: the cloudy fraction shrinks with height so towers get domed tops
    float thr = 1.0 - cov * 0.92 + mix(0.3, 0.5, deep) * h * (0.4 + 0.6 * h);
    float d = remap(shape * prof, thr, 1.0, 0.0, 1.0);
    d = clamp(d, 0.0, 1.0);
    if (d <= 0.0) return vec2(0.0);
    // erosion: detail noise near, its mean far, so clouds keep their size with distance (no shrinking on approach)
    float ero = 0.13;
    float fade = cheap ? 0.0 : 1.0 - smoothstep(400.0, 1400.0, dist);
    if (fade > 0.0) {
        vec3 qe = q * vec3(1.0, 1.6, 1.0) + vec3(0.0, -NoiseOff.w * 0.4, 0.0);
        float e1 = vnoise(qe / 8.0, 256), e2 = vnoise(qe / 4.0 + vec3(17.3, 0.0, 41.7), 512);
        float en = clamp((e1 * 0.62 + e2 * 0.38 - 0.5) * 1.7 + 0.5, 0.0, 1.0);
        // wispy erosion at the bottom, billows at the top
        float eN = mix(1.0 - en, en, clamp(h * 2.0, 0.0, 1.0)) * 0.26;
        ero = mix(ero, eN, fade);
    }
    d = clamp(remap(d, ero, 1.0, 0.0, 1.0), 0.0, 1.0);
    // crisp edges for convective cloud, soft for layers
    d = clamp(d * mix(1.6, 3.0, deep), 0.0, 1.0);
    float pe = max(c.path, 0.01 * c.cover);
    float k = clamp(150.0 * pe / max(0.08, c.cover) / (thick * 0.45), 0.02, 2.0);
    return vec2(d, k);
}

float sigmaAtC(vec3 p, Col c, bool cheap) {
    gTap = true;
    vec2 d = density(p, c, cheap, 2000.0);
    gTap = false;
    return max(d.x, 0.0) * d.y;
}
float sigmaAt(vec3 p, bool cheap) { return sigmaAtC(p, column(p.xz), cheap); }

float groundShadow(vec3 g, vec3 L) {
    if (L.y < 0.06 || LightDir.w < 0.02 || Flash.w < 0.01) return 1.0;
    float y0 = Heights.z, y1 = Heights.w;
    if (g.y > y1) return 1.0;
    float s0 = max(0.0, (y0 - g.y) / L.y), s1 = (y1 - g.y) / L.y;
    s1 = min(s1, s0 + 700.0);
    if (s1 <= s0) return 1.0;
    // narrow the march to the cloud actually above: probe the columns along the ray, skip clear sky entirely
    float lo = 1e9, hi = -1e9;
    for (int i = 0; i < 3; i++) {
        Col c = column((g + L * mix(s0, s1, float(i) * 0.5)).xz);
        if (!clearCol(c)) { lo = min(lo, c.base - 6.0); hi = max(hi, c.top + 1.0); }
    }
    if (hi < lo) return 1.0;
    s0 = max(s0, (lo - g.y) / L.y); s1 = min(s1, (hi - g.y) / L.y);
    if (s1 <= s0) return 1.0;
    float ds = (s1 - s0) / 7.0, od = 0.0;
    for (int i = 0; i < 7; i++) {
        vec3 q = g + L * (s0 + ds * (float(i) + 0.5));
        float rng = 1.0 - smoothstep(0.85, 1.0, length(q) / Params.x);
        if (rng > 0.0) od += sigmaAt(q, true) * ds * rng;
    }
    float Ts = mix(exp(-od), exp(-od * 0.12), 0.3);
    float day = smoothstep(0.06, 0.25, L.y) * clamp(LightDir.w, 0.0, 1.0);
    Col cg = column(g.xz);
    float strength = 0.5 * mix(1.0, 0.55, smoothstep(0.1, 3.0, cg.rain)) * day * Flash.w;
    // fade with the scene's fog so distant terrain does not show crisp shadows through haze
    float dist = length(g);
    float fogv = max(linear_fog_value(dist, FogEnvironmentalStart, FogEnvironmentalEnd),
                     linear_fog_value(max(length(g.xz), abs(g.y)), FogRenderDistanceStart, FogRenderDistanceEnd));
    strength *= (1.0 - fogv) * (1.0 - smoothstep(0.8, 1.0, dist / min(Params.x, 1600.0)));
    return 1.0 - strength * (1.0 - Ts);
}


// closest approach of the view ray (origin, unit dir) to segment a-b: (distance, ray t)
vec2 raySeg(vec3 dir, vec3 a, vec3 b) {
    vec3 u = b - a;
    float uu = max(dot(u, u), 1e-6), ud = dot(u, dir), ua = dot(u, a), da = dot(dir, a);
    float den = uu - ud * ud;
    float s = den > 1e-5 ? clamp((ud * da - ua) / den, 0.0, 1.0) : 0.0;
    float t = max(0.0, da + s * ud);
    s = clamp(dot(t * dir - a, u) / uu, 0.0, 1.0);
    vec3 q = a + s * u;
    t = max(0.0, dot(q, dir));
    return vec2(length(q - t * dir), t);
}
vec2 bHash(float n) { return fract(sin(vec2(n, n + 1.7)) * vec2(43758.5453, 22578.1459)) * 2.0 - 1.0; }

vec4 boltChannel(vec3 dir, float tScene, out float bT) {
    bT = 1e9;
    if (Bolt.w < 0.002) return vec4(0.0);
    float top = Bolt.x + 4.0, gnd = Bolt.y, H = top - gnd;
    if (H < 8.0) return vec4(0.0);
    // cheap reject: the ray must pass within the channel's reach of the vertical through the flash
    vec2 c = Flash.xy;
    float reach = 0.45 * H + 12.0;
    vec2 dh = dir.xz; float dl = length(dh);
    if (dl > 1e-4) {
        float tc = max(0.0, dot(c, dh) / (dl * dl));
        if (length(c - dh * tc) > reach * 1.2 + 0.5) return vec4(0.0);
    } else if (length(c) > reach) return vec4(0.0);
    const int N = 26;
    float seg = H / float(N), sd = Bolt.z;
    vec2 lean = bHash(sd * 3.1) * 0.25 * H;
    vec3 a = vec3(c.x, top, c.y);
    vec2 walk = vec2(0.0);
    float best = 1e9, bestT = 1e9, bestI = 0.0;
    vec3 bp[3]; float bi[3];
    for (int k = 0; k < 3; k++) { bp[k] = vec3(1e9); bi[k] = 0.0; }
    for (int i = 1; i <= N; i++) {
        float fi = float(i);
        walk += bHash(sd + fi * 7.13) * seg * 0.55;
        walk *= 0.9;
        vec3 b = vec3(c.x + lean.x * fi / float(N) + walk.x, top - seg * fi, c.y + lean.y * fi / float(N) + walk.y);
        vec2 r = raySeg(dir, a, b);
        if (r.x < best) { best = r.x; bestT = r.y; bestI = 1.0; }
        int k = i == 4 ? 0 : i == 8 ? 1 : i == 13 ? 2 : -1;
        if (k >= 0 && bHash(sd + fi).x > -0.4) { bp[k] = b; bi[k] = 0.4 + 0.25 * bHash(sd + fi * 3.0).y; }
        a = b;
    }
    for (int k = 0; k < 3; k++) {
        if (bi[k] <= 0.0) continue;
        vec3 q = bp[k];
        vec2 out2 = normalize(bHash(sd * 5.0 + float(k) * 11.0) + 1e-3);
        vec2 w = vec2(0.0);
        int nb = 4 + k * 2;
        for (int j = 1; j <= 8; j++) {
            if (j > nb) break;
            w += bHash(sd + float(k * 31 + j) * 3.7) * seg * 0.5;
            vec3 b = q + vec3(out2.x * seg * 0.7 + w.x * 0.5, -seg * 0.8, out2.y * seg * 0.7 + w.y * 0.5);
            if (b.y < gnd) break;
            vec2 r = raySeg(dir, q, b);
            float fade = bi[k] * (1.0 - float(j) / float(nb + 1));
            // compare by brightness-weighted distance so a branch only wins where it is the visible line
            if (r.x / max(fade, 0.05) < best / max(bestI, 0.05)) { best = r.x; bestT = r.y; bestI = fade; }
            q = b;
        }
    }
    if (bestT >= tScene) return vec4(0.0);
    bT = bestT;
    // the channel is ~cm wide but saturates the eye: a core of at least ~0.7 px, then a soft scattered halo
    float w0 = max(0.3, bestT * gPix * 1.05);
    float core = exp(-(best * best) / (w0 * w0));
    float halo = 0.3 * exp(-best / (w0 * 2.5 + 2.0)) + 0.08 * exp(-best / (w0 * 12.0 + 8.0));
    float I = Bolt.w * bestI;
    // air between: falling rain hides a far channel
    I *= exp(-3.0 * bestT * Obsc.x);
    float cov = clamp(I * core, 0.0, 1.0);
    vec3 rgb = vec3(0.86, 0.89, 1.0) * I * (core * 1.6 + halo);
    return vec4(rgb, max(cov, clamp(I * halo * 0.5, 0.0, 1.0)));
}
float fogRef() { return VolA.x - 20.0; }   // FOG_REF blocks below sea level, relative to the camera
float fogLump(vec2 xz) {
    vec2 q = xz - FogOrig.xy;
    return (texture(Noise, q / 610.0 + vec2(0.7, 0.2)).a - 0.5) * 8.0
         + (texture(Noise, q / 190.0).a - 0.5) * 6.0
         + (texture(Noise, q / 47.0 + vec2(0.3, 0.6)).a - 0.5) * 2.0;
}
float fogFloor = 0.0;
float fogAt(vec3 p, out float vis) {
    vis = 1e5;
    vec2 uv = (p.xz - FogOrig.xy) * FieldOrig.w;
    if (!inField(uv)) return 0.0;
    vec4 f = texture(FieldC, uv);
    if (f.b < 0.01) return 0.0;
    vis = pow(10.0, min(f.r, 0.99) * 3.0 - 2.0) * 1000.0;
    float h = fogRef() + f.g * 255.0 * 1.5 + fogLump(p.xz) - p.y;    // blocks below the (lumpy) top
    vec2 e = min(uv, 1.0 - uv);
    float fy = p.y - (fogRef() + f.g * 255.0 * 1.5 - f.a * 255.0);
    float fl = f.a > 0.99 ? 1.0 : fogFloor > 0.5 ? smoothstep(-4.0, 2.0, fy) : smoothstep(-14.0, -4.0, fy);
    // its underside is above the camera: a low cloud, which the cloud volume draws (with its shapes and shading)
    if (f.a <= 0.99) fl *= 1.0 - smoothstep(2.0, 15.0, p.y - fy);
    return f.b * smoothstep(-3.0, 4.0, h) * fl * clamp((10000.0 - vis) / 5000.0, 0.0, 1.0) * smoothstep(0.0, 0.1, min(e.x, e.y));
}
float fogSun(vec3 g, vec3 L) {
    if (FogOrig.w < -1e4) return 1.0;
    vec2 uv = (g.xz - FogOrig.xy) * FieldOrig.w;
    if (!inField(uv)) return 1.0;
    vec4 f = texture(FieldC, uv);
    float vis = pow(10.0, min(f.r, 0.99) * 3.0 - 2.0) * 1000.0;
    float dm = max(fogRef() + f.g * 255.0 * 1.5 - g.y, 0.0) * VolA.y;   // fog above the point, m
    return exp(-3.0 * f.b * dm / (vis * max(L.y, 0.15)));
}
float groundFog(vec3 dir, float tScene, float jit, vec3 amb, float lum, vec3 sun, vec3 L, float shade, out vec3 F) {
    F = vec3(0.0);
    if (FogOrig.w < -1e4 || Obsc.w > 0.99) return 1.0;
    float top = FogOrig.w + 7.0, t0 = 0.0, t1 = min(tScene, Params.x);
    if (top < 0.0) { if (dir.y >= -1e-4) return 1.0; t0 = top / dir.y; }
    else if (dir.y > 1e-4) t1 = min(t1, top / dir.y);
    // looking down past the cloud range from above the fog: the sea goes on to the horizon (no sky band under it)
    bool horizon = tScene > 1e8 && dir.y < 0.0 && top < 0.0 && t1 <= t0;
    t0 = max(t0, gRoom);
    if (t1 <= t0 && !horizon) return 1.0;
    const float FOG_MPB = 5.0;
    float span = t1 - t0, tau = 0.0, tw = 0.0, ws = 0.0, dl = 0.0, vl = 1e5;
    float pres = 0.0;
    fogFloor = tScene > 1e8 ? 1.0 : 0.0;
    if (dir.y < 0.0 && tScene > 1e8) {
        float th = min(t0 * length(dir.xz), Params.x * 0.85);
        float t2 = max(Params.x, th + 1.0);
        vec2 dh = normalize(dir.xz), sd = vec2(-dh.y, dh.x);
        float acc = 0.0, nin = 0.0;
        for (int k = 0; k < 16; k++) {
            float u = (float(k) + 0.5) / 16.0;
            vec2 q = dh * mix(th, t2, u) + sd * (fract(float(k) * 0.618034) - 0.5) * 800.0;
            vec2 uvp = (q - FogOrig.xy) * FieldOrig.w;
            if (inField(uvp)) { float b = texture(FieldC, uvp).b; acc += b * step(0.01, b); nin += 1.0; }
        }
        pres = nin > 3.5 ? smoothstep(0.5, 0.9, acc / nin) : 0.0;
    }
    if (horizon) {
        tau = pres * 30.0; ws = 1.0 - exp(-tau); tw = ws * Params.x;
        span = 0.0;
    }
    for (int i = 0; i < (horizon ? 0 : 24); i++) {
        float ua = float(i) / 24.0, ub = float(i + 1) / 24.0;
        float ta = t0 + span * ua * ua, dt = span * (ub * ub - ua * ua);
        float vis, t = ta + dt * jit;
        float d = fogAt(dir * t, vis);
        float dtau = 3.0 * d / vis * dt * FOG_MPB;    // 5 % contrast at the visibility
        float w = exp(-tau) * (1.0 - exp(-dtau));
        tw += w * t; ws += w;
        tau += dtau; dl = d; vl = vis;
    }
    if (!horizon && tScene > 1e8 && dir.y < 0.0 && t1 >= Params.x - 1.0) {
        float dtau = pres * 30.0;
        float w = exp(-tau) * (1.0 - exp(-dtau));
        tw += w * t1; ws += w; tau += dtau;
    }
    tau *= (1.0 - Obsc.w) * Flash.w;
    float Tf = exp(-tau);
    if (ws < 1e-5) return Tf;
    float tm = tw / ws;
    if (top < 0.0 && !horizon) {
        float tr = t0;
        for (int k = 0; k < 3; k++) {
            vec3 q = dir * tr;
            float lv = fogRef() + texture(FieldC, (q.xz - FogOrig.xy) * FieldOrig.w).g * 255.0 * 1.5 + fogLump(q.xz);
            tr = clamp(lv / dir.y, t0, max(t1, t0));
        }
        tm = mix(tm, tr, smoothstep(0.0, 1.0, ws));
    }
    vec3 pm = dir * tm;
    float e = 6.0, l0 = fogLump(pm.xz);
    vec3 nrm = normalize(vec3(-(fogLump(pm.xz + vec2(e, 0.0)) - l0) / e * 2.0, 1.0, -(fogLump(pm.xz + vec2(0.0, e)) - l0) / e * 2.0));
    float hTop = fogRef() + texture(FieldC, (pm.xz - FogOrig.xy) * FieldOrig.w).g * 255.0 * 1.5 + l0 - pm.y;
    float depth = smoothstep(1.0, 8.0, hTop);
    // far billows are below a pixel: flat there (sampled per azimuth they printed vertical stripes at the horizon)
    depth = max(depth, horizon ? 1.0 : smoothstep(0.35, 0.8, tm / max(Params.x, 1.0)));
    float relief = mix(clamp(0.9 + 0.25 * dot(nrm, L) * step(0.0, L.y), 0.84, 1.06) * mix(0.97, 1.01, smoothstep(-6.0, 6.0, l0)), 1.0, depth);
    // neutral white-grey (fog droplets scatter all colours alike), sun-lit top brighter; dark at night
    vec3 base = amb * 0.55 + vec3(lum) * 0.45;
    float l = dot(base, vec3(0.3, 0.59, 0.11));
    F = mix(vec3(l), base, mix(0.2, 0.45, 1.0 - relief)) * 0.95 * relief + sun * max(L.y, 0.0) * 0.1 * shade * relief;
    F *= mix(0.55, 1.0, 1.0 / (1.0 + 3.0 * max(column(pm.xz).path - 0.15, 0.0)));

    // far fog takes the colour of the air in front of it, so the bank melts into the horizon haze
    F = min(mix(F, FogColor.rgb, smoothstep(0.25, 1.0, tm / max(Params.x, 1.0)) * 0.75), vec3(1.0));
    return Tf;
}
// length of the falling rain/snow along the ray (blocks): out to ~1000 blocks, upward only to the lowest cloud
float rainPath(vec3 dir) {
    float r = 1000.0;
    return dir.y > 1e-3 ? min(r, max(max(Heights.z, column(vec2(0.0)).pbase), 20.0) / dir.y) : r;
}

float flashWash(vec3 dir, float tScene, float night) {
    if (Flash.z < 0.01) return 0.0;
    float e = 0.12 * exp(-length(Flash.xy) / 160.0);
    if (tScene < 1e8) {
        vec3 g = dir * tScene;
        e += 0.35 * exp(-length(vec3(g.xz - Flash.xy, (g.y - Bolt.x) * 0.3)) / 140.0);
    }
    // capped: the sky flash in the light map lights the terrain, this is only the dazzle on top
    return 0.42 * (1.0 - exp(-Flash.z * Flash.w * e * mix(0.8, 1.0, night)));
}
void emitPm(vec3 pm, float a, float fw) {
    pm = mix(pm, vec3(0.9, 0.93, 1.0), fw); a = 1.0 - (1.0 - a) * (1.0 - fw);
    fragColor = vec4(min(pm / max(a, 1e-3), vec3(1.0)), a);
}

float farDeck(vec2 xz, Col c) {
    float n = 0.0, mid = 0.5 * (c.base + c.top);
    for (int i = 0; i < 4; i++) {
        Col q = column(xz + vec2(i == 0 ? 600.0 : i == 1 ? -600.0 : 0.0, i == 2 ? 600.0 : i == 3 ? -600.0 : 0.0));
        n += !clearCol(q) && q.path > 0.02 && q.base < c.top + 60.0 && q.top > c.base - 60.0 ? 1.0 : 0.0;
    }
    return smoothstep(1.5, 3.5, n) * smoothstep(0.02, 0.08, c.path);
}

float sunFar(vec3 p, vec3 L, float s0) {
    float od = 0.0, a = s0, km = Extra.x;
    for (int i = 0; i < 9; i++) {
        float b = a * 1.42, len = b - a;
        float ya = p.y + L.y * a, yb = p.y + L.y * b;
        if (min(ya, yb) > Heights.w) break;
        Col c = column(p.xz + L.xz * (0.5 * (a + b)));
        float dy = max(abs(yb - ya), 6.0 + 0.3 * len), lo = 0.5 * (ya + yb) - 0.5 * dy, hi = lo + dy;
        if (useVol()) {
            float w2 = c.path < 0.002 ? 0.0 : lwcAt(p + L * (a + 0.25 * len)) + lwcAt(p + L * (a + 0.75 * len));
            od += min(0.075 * VolA.y * w2 * len, 7.0);
        } else if (!clearCol(c)) {
            float in_ = max(0.0, min(hi, c.top) - max(lo, c.base)) / dy;
            od += min(c.path * 150.0 / max(c.top - c.base, 8.0) * in_ * len, 7.0) * smoothstep(0.1, 0.6, c.cover);
        }
        // rain below the base (snow is denser): visibility 10 km / R^0.63
        if (c.rain > 0.05) od += min(3.0 * pow(c.rain, 0.63) / 10000.0 * mix(1.0, 6.0, c.snow) * km * len, 4.0)
            * clamp((c.pbase - lo) / dy, 0.0, 1.0);
        a = b;
    }
    return od;
}

float farRain(vec3 p, Col c, float t, float reach, vec3 sun, vec3 amb, float lum, float night, out vec3 sc) {
    sc = vec3(0.0);
    float hmP = (c.pbase - VolA.x) * Extra.x, pTop = VolA.x + min(hmP, 4200.0) / max(Extra.x, 0.1);
    if (c.rain <= 0.05 || p.y >= pTop - 5.0) return 0.0;
    vec2 w = p.xz + NoiseOff.xz;
    float nt = texture(Noise, w / 700.0 + vec2(0.41, 0.73)).a, st1 = texture(Noise, (w + vec2(0.22, 0.09) * (c.pbase - p.y)) / 1100.0 + vec2(0.17, 0.59)).a;
    float rel = (pTop - p.y) / max(pTop - VolA.x, 30.0);
    float streak = mix(1.0, smoothstep(0.2, 0.8, st1) * 1.3 + 0.35, 0.5 * smoothstep(0.4, 4.0, c.rain));
    float sr = 0.00025 * Extra.x * pow(c.rain, 0.63) * mix(1.0, 2.0, c.snow) * streak * smoothstep(0.0, 0.25 + 0.4 * nt, rel) * smoothstep(0.15, 1.2, c.rain)
             * smoothstep(0.0, 0.2, c.cover) * smoothstep(0.02, 0.35, c.path) * mix(1.0, 0.5, smoothstep(3500.0, 8000.0, hmP))
             * smoothstep(0.5, 0.85, t / max(1.0, Params.x)) * (1.0 - smoothstep(0.8, 0.99, t / reach));
    if (sr <= 1e-6) return 0.0;
    float cdk = mix(0.68, 1.0, 1.0 / (1.0 + 2.5 * max(c.path - 0.15, 0.0))) * mix(0.9, 1.05, smoothstep(0.0, 0.8, rel));
    sc = (mix(amb, vec3(lum), 0.55) * mix(0.82, 0.95, c.snow) * mix(0.42, 0.92, 1.0 / (1.0 + 1.3 * c.path))
        + sun * (0.03 + 0.12 * exp(-1.4 * c.path)) * mix(1.0, 1.6, c.snow)) * cdk;
    if (Flash.z > 0.001) sc += vec3(0.82, 0.86, 1.0) * Flash.z * 0.6 * mix(0.5, 1.0, night) * exp(-length(vec3(p.xz - Flash.xy, (p.y - Bolt.x) * 0.4)) / 130.0);
    return sr;
}

vec4 farStorm(vec3 dir, float tScene, float jit, vec3 sun, vec3 amb, float lum, float night, vec3 L, out float fT) {
    fT = 0.0;
    float reach = 0.5 * FieldOrig.z * exp2(Levels.x - 1.0) * 0.96;
    float tA = Params.x * 0.3;
    if (reach < Params.x * 1.15 || tScene < tA) return vec4(0.0);
    float tB = min(tScene, reach);
    if (abs(dir.y) > 1e-5) {
        float a = Heights.z / dir.y, b = Heights.w / dir.y;
        tA = max(tA, min(a, b)); tB = min(tB, max(a, b));
    } else if (0.0 < Heights.z || 0.0 > Heights.w) return vec4(0.0);
    if (tB <= tA) return vec4(0.0);
    float fpF = tA * gPix;      // blocks per cloud pixel where the far pass starts
    float deepB = 2500.0 / max(Extra.x, 0.1);
    float cosT = dot(dir, L);
    float T = 1.0, tw = 0.0, ws = 0.0;
    vec3 acc = vec3(0.0);
    float dt = (tB - tA) / 64.0;
    float t = tA + dt * jit;
    float lit = 1.0, last = 0.0, fineTo = -1.0, tDk = -1e9, fdk = 0.0, tLt = -1e9, tOl = -1e9, olF = 0.0;
    for (int i = 0; i < 160; i++) {
        if (t >= tB || T < 0.03) break;
        vec3 p = dir * t;
        vec3 qw = p + NoiseOff.xyz;
        vec3 b1 = vnoise3(qw / vec3(150.0, 120.0, 150.0), 16) - 0.5, b2 = fpF < 14.0 ? vnoise3(qw / vec3(50.0, 42.0, 50.0) + 5.3, 64) - 0.5 : vec3(0.0);
        p += b1 * vec3(110.0, 60.0, 110.0) + b2 * vec3(46.0, 34.0, 46.0) * (1.0 - smoothstep(7.0, 14.0, fpF));
        Col c = column(p.xz);
        float thick = c.top - c.base;
        float wDeep = clearCol(c) || t < 0.62 * Params.x ? 0.0 : smoothstep(1.2 * deepB, 1.9 * deepB, thick) * smoothstep(0.4, 1.2, c.path);
        bool inC = !clearCol(c) && p.y > c.base - 20.0 && p.y < c.top + 20.0;
        if (inC && wDeep < 1.0 && abs(t - tDk) > 0.12 * dt) { tDk = t; fdk = farDeck(p.xz, c); }
        float wDeck = inC && wDeep < 1.0 ? fdk * (1.0 - wDeep) : 0.0;
        bool deep = inC && wDeep + wDeck > 0.0;
        float st = max(dt, t * 0.004);
        vec3 rc; float rs = farRain(dir * t, c, t, reach, sun, amb, lum, night, rc);
        if (!deep) {
            if (rs > 0.0) { float ex = exp(-rs * st); acc += T * rc * (1.0 - ex); tw += T * (1.0 - ex) * t; ws += T * (1.0 - ex); T *= ex; }
            t += st; last = st; continue;
        }
        if (t < fineTo && T > 0.35) st *= 0.3;
        float sig = 0.0;
        if (wDeep > 0.0) { vec2 dk = density(p, c, true, t * gZoom); sig = max(dk.x, 0.0) * dk.y * wDeep * smoothstep(0.62, 0.95, t / max(1.0, Params.x)); }
        float rim = 1.0 - smoothstep(0.86, 0.99, t / reach + 0.1 * (texture(Noise, (p.xz + NoiseOff.xz) / 2600.0).a - 0.5));
        {
            float en = texture(Noise, (p.xz + NoiseOff.xz) / 1900.0 + vec2(p.y / 2300.0, 0.27)).a;
            float hb = (p.y - c.base) / max(thick, 1.0), ht = (c.top - p.y) / max(thick, 1.0);
            sig *= smoothstep(0.0, 0.05 + 0.12 * en, hb) * smoothstep(0.0, 0.03 + 0.1 * en, ht);
            float gate = wDeck * smoothstep(0.5, 0.85, t / max(1.0, Params.x));
            if (gate > 0.0) {
                if (useVol()) {
                    float lw = lwcAt(p + vec3(0.0, (en - 0.5) * 16.0, 0.0));
                    sig += gate * smoothstep(0.004, 0.03, lw) * clamp(0.15 * VolA.y * lw, 0.02, 0.3) * (0.6 + 0.8 * en);
                } else sig += gate * min(c.path * 150.0, 12.0) / max(thick, 8.0) * (0.6 + 0.8 * en)
                    * smoothstep(-0.02, 0.1 + 0.1 * en, hb) * smoothstep(-0.02, 0.1 + 0.1 * en, ht);
            }
        }
        sig *= rim;
        if (sig > 1e-5 && T > 0.25) st = min(st, max(0.08 * dt, 0.2 / sig));
        if (sig <= 1e-5) last = st;
        else if (last > 0.3 * dt && T > 0.6 && t >= fineTo) { fineTo = t + 0.5 * st; t -= 0.75 * last; last = 0.0; continue; }
        else last = 0.0;
        if (sig > 1e-5) {
            float zM = (p.y - VolA.x) * Extra.x;
            if (useVol()) { if (tOl < -1e8 || (T > 0.3 && abs(t - tOl) > 0.05 * dt)) { tOl = t; olF = ownLayer(p, 0.5 * st).x; } }
            else olF = clamp((p.y - c.base) / max(thick, 1.0), 0.0, 1.0);
            float hr = olF;
            float h = smoothstep(1500.0, 11000.0, zM) * 0.7 + 0.3 * hr;
            float dif = 1.0 / (1.0 + 3.0 * max(c.path - 0.15, 0.0));
            {
                vec2 lq = p.xz + normalize(L.xz + 1e-4) * (900.0 / max(Extra.x, 0.1)) * (1.0 - 0.6 * abs(L.y));
                Col cl = column(lq);
                float yl = p.y + L.y * 900.0 / max(Extra.x, 0.1);
                float inS = useVol() ? smoothstep(0.002, 0.03, lwcAt(vec3(lq.x, yl, lq.y))) * smoothstep(0.0, 1.5, cl.path)
                          : (!clearCol(cl) && yl > cl.base && yl < cl.top) ? smoothstep(0.0, 1.5, cl.path) : 0.0;
                dif *= 1.0 - 0.55 * inS;
            }
            // a deck is lit by the depth below its own top, not by height above sea: white on top, grey underneath
            float dk = wDeck / max(wDeck + wDeep, 1e-4);
            h = mix(h, hr, dk); dif = mix(dif, 1.0, dk * smoothstep(0.3, 0.9, hr));
            if (abs(t - tLt) > 0.2 * dt) { tLt = t; lit = mix(0.12, 1.0, exp(-0.12 * sunFar(p, L, 330.0))); }
            vec3 S = sun * lit * (0.25 + 0.5 * smoothstep(0.35, 1.0, h)) * phase(cosT, mix(1.0, 0.4, night)) * mix(0.5, 1.0, dif)
                   + mix(amb, vec3(lum), 0.15) * mix(0.45, 1.0, smoothstep(0.0, 0.5, h)) * mix(0.55, 1.0, dif);
            if (Flash.z > 0.001) {
                float fd = length(vec3(p.xz - Flash.xy, (p.y - Bolt.x) * 0.6));
                S += vec3(0.82, 0.86, 1.0) * Flash.z * mix(0.55, 1.0, night) * 0.6 * exp(-fd / 600.0);
            }
            S *= mix(1.0, mix(0.82, 1.15, smoothstep(0.2, 0.8, hr)), dk);
            float ex = exp(-sig * st);
            acc += T * S * (1.0 - ex);
            tw += T * (1.0 - ex) * t; ws += T * (1.0 - ex);
            T *= ex;
        } else if (rs > 0.0) { float ex = exp(-rs * st); acc += T * rc * (1.0 - ex); tw += T * (1.0 - ex) * t; ws += T * (1.0 - ex); T *= ex; }
        t += st;
    }
    float a = 1.0 - T;
    if (a < 0.003) return vec4(0.0);
    fT = tw / max(ws, 1e-5);
    vec3 col = acc / a;
    float Lc = dot(col, vec3(0.2126, 0.7152, 0.0722));
    col *= (1.0 - exp(-Lc * 1.1)) / max(Lc, 1e-4);
    col = min(col, vec3(1.0));
    float d = fT / reach;
    vec3 air = mix(mix(amb, vec3(lum), 0.35) * 1.25, FogColor.rgb, smoothstep(0.3, 0.9, d));
    // aerial perspective by real distance (~28 km scale), not by the fraction of the field reach
    col = mix(col, air, clamp(1.0 - exp(-fT * Extra.x / 45000.0), 0.0, 0.7));
    return vec4(col * a, a);
}

void main() {
#ifdef REPROJ
    vec2 pixC = floor(gl_FragCoord.xy) * 2.0 + Levels.zw + 0.5;
    gl_FragDepth = 1.0;
    if (pixC.x > Params.z || pixC.y > Params.w) discard;
    vec2 uvC = pixC / Params.zw;
#else
    vec2 pixC = gl_FragCoord.xy;
    vec2 uvC = texCoord;
#endif
    vec2 ndc = uvC * 2.0 - 1.0;
    float depth = texture(SceneDepth, uvC).r;
    vec4 far = InvViewProj * vec4(ndc, 1.0, 1.0);
    vec3 dir = normalize(far.xyz / far.w);
    // detail fades by on-screen size, not raw distance: zoomed in (spyglass, low fov) a far cloud keeps its lobes
    {
        vec4 f2 = InvViewProj * vec4(ndc + vec2(0.0, 2.0 / max(Params.w, 1.0)), 1.0, 1.0);
        float ang = acos(clamp(dot(dir, normalize(f2.xyz / f2.w)), -1.0, 1.0)) * Params.w;
        gZoom = clamp(ang / 1.4, 0.15, 1.5);
        gPix = ang / max(Params.w, 1.0);
        gDy = abs(dir.y);
        gRes = clamp(float(textureSize(SceneDepth, 0).y) / max(Params.w, 1.0), 1.0, 3.0);
        gZoom *= gRes;
    }
    float tScene = 1e9;
    if (depth < 0.99999) {
        vec4 sp = InvViewProj * vec4(ndc, depth * 2.0 - 1.0, 1.0);
        tScene = length(sp.xyz / sp.w);
    }
    // past what the depth buffer resolves (Voxy's far sections are clamped to its end, the far terrain is not in it)
    bool openSky = depth >= 0.99999;
    if (openSky) {
        vec4 fq = texelFetch(FarDist, ivec2(uvC * vec2(textureSize(FarDist, 0))), 0);
        if (fq.a > 0.5) tScene = exp2((floor(fq.r * 255.0 + 0.5) * 256.0 + floor(fq.g * 255.0 + 0.5)) / 65535.0 * 18.0) - 1.0;
    }
    if (RoomA.w > 0.0) {
        vec3 rx = mix(RoomA.xyz, RoomB.xyz, step(0.0, dir)) / (mix(vec3(-1.0), vec3(1.0), step(0.0, dir)) * max(abs(dir), vec3(1e-5)));
        gRoom = RoomA.w * (max(min(rx.x, min(rx.y, rx.z)), 0.0) + 1.2);
    }
    float tMax = min(tScene, Params.x);
    // interleaved gradient noise jitter
    vec3 hp = fract(vec3(pixC.xyx) * vec3(0.1031, 0.1030, 0.0973));
    hp += dot(hp, hp.yzx + 33.33);
    float jit = fract((hp.x + hp.y) * hp.z);
    vec3 L = normalize(LightDir.xyz);
    float shade = tScene < min(Params.x, 1600.0) ? groundShadow(dir * tScene, L) : 1.0;
    shade = mix(shade, 1.0, smoothstep(0.75, 1.0, tScene / min(Params.x, 1600.0)));      // far_shade.fsh's own from there on
    if (tScene < gRoom) shade = 1.0;
    // no direct sun under fog (overhead or around the camera), so no crisp cloud shadow there either
    if (shade < 1.0) shade = mix(1.0, shade, fogSun(dir * tScene, L) * (1.0 - Obsc.w));
    // slab ymin..ymax
    float y0 = Heights.z, y1 = Heights.w;
    float t0, t1;
    bool miss = false;
    if (abs(dir.y) < 1e-5) {
        miss = 0.0 < y0 || 0.0 > y1;
        t0 = 0.0; t1 = tMax;
    } else {
        float a = y0 / dir.y, b = y1 / dir.y;
        t0 = max(0.0, min(a, b)); t1 = min(tMax, max(a, b));
    }
    t0 = max(t0, gRoom);
    float night = 1.0 - smoothstep(-0.2, -0.03, LightCol.w);
    vec3 sun = LightCol.rgb * LightDir.w * 2.0 * mix(1.0, 0.34, night);
    vec3 amb = mix(SkyCol.rgb, vec3(0.06, 0.07, 0.1), night);
    float lum = mix(SkyCol.w, 0.08, night);
    float fw = flashWash(dir, tScene, night);
    vec3 fogC;
    float Tf = groundFog(dir, tScene, jit, amb, lum, sun, L, shade, fogC);
    float bT;
    vec4 bolt = boltChannel(dir, tScene, bT);
    if (miss || t1 <= t0) {
        // terrain behind: dst * shade * Tf + fog * (1 - Tf), then the channel over it
        float oa = 1.0 - shade * Tf * (1.0 - bolt.w);
        vec3 pm = fogC * (1.0 - Tf) * (1.0 - bolt.w) + bolt.rgb;
        float fTe;
        vec4 fs = farStorm(dir, tScene, jit, sun, amb, lum, night, L, fTe);
        if (fs.a > 0.0) {
            float trE = exp(-3.0 * (Obsc.y <= 0.0 ? 0.0 : (dir.y > 1e-4 ? min(fTe, Obsc.y / dir.y) : fTe)) * Obsc.z);
            fs = vec4(mix(FogColor.rgb * fs.a, fs.rgb, trE), fs.a * trE);
            pm += fs.rgb * Tf * (1.0 - bolt.w);
            oa = 1.0 - (1.0 - oa) * (1.0 - fs.a);
        }
        if (openSky) {
            float trS = exp(-3.0 * rainPath(dir) * Obsc.x);
            pm = rainVeil(dir) * (1.0 - trS) + pm * trS;
            oa = 1.0 - (1.0 - oa) * trS;
        }
        if (oa < 0.003 && fw < 0.003 && dot(pm, vec3(1.0)) < 0.003) discard;
#ifdef REPROJ
        gl_FragDepth = fs.a > 0.05 ? repDepth(fTe) : tScene < 1e8 ? repDepth(tScene) : 1.0;
#endif
        emitPm(pm, oa, fw);
        return;
    }

    float cosT = dot(dir, L);
    float pf = mix(1.0, 0.4, night);

    float T = 1.0, TB = 1.0;
    vec3 acc = vec3(0.0);
    float tw = 0.0, wsum = 0.0, wNear = 0.0;
    float t = t0;
    float base = clamp(t0 * 0.004, 1.0, 6.0);
    float dt = base;
    t += dt * jit;
    float skipped = 0.0, noSkip = -1.0, gap = 0.0, noGap = -1.0;
    vec3 olC = vec3(0.0, 30.0, 0.5); float tO = -1e9;
    float odC = 0.0, oduC = 0.0, tC = -1e9, paC = 0.0, pbC = 0.0, odF = 0.0, tF = -1e9;
    bool lightOk = false;
    float tn = min(t1, 2040.0);
    int jf = 0;
    for (int i = 0; i < 1120; i++) {
        if (t >= t1 || T < 0.015) break;
        if (t < tn && i >= 640) { t = tn; continue; }
        float need = t < tn ? 1.15 * (tn - t) / float(max(560 - i, 8)) : 1.15 * (t1 - t) / float(max(480 - jf, 8));
        if (t >= tn) jf++;
        if (t < bT) TB = T;
        vec3 p = dir * t;
        Col c = column(p.xz);
        float step = clamp(t * 0.005, 1.0, 14.0);
        vec2 dkPre = vec2(-2.0);
        float hmP = (c.pbase - VolA.x) * Extra.x;
        float pTop = VolA.x + min(hmP, 4200.0) / max(Extra.x, 0.1);
        if (c.rain > 0.05 && p.y < pTop - 5.0) {
            if (!clearCol(c) && p.y >= c.base - 20.0) dkPre = density(p, c, false, t * gZoom);
            bool inCl = dkPre.x > 0.0;
            if (inCl && skipped > step) { t -= skipped; noSkip = t + skipped; skipped = 0.0; continue; }
            float sh = (inCl || t < noSkip) ? step : clamp(t * 0.01, 2.0, 24.0);
            float nn = texture(Noise, (p.xz + NoiseOff.xz + vec2(p.y * 0.08, 0.0)) / 384.0).a;
            nn = mix(0.5, nn, smoothstep(150.0, 800.0, t));
            // extinction ~0.25 R^0.63 per km (R mm/h): ~0.4 /km at 2 mm/h, ~3 /km (1 km visibility) at 50 mm/h
            float nt = texture(Noise, (p.xz + NoiseOff.xz) / 700.0 + vec2(0.41, 0.73)).a;
            float rel = (pTop - p.y) / max(pTop - VolA.x, 30.0);
            float topf = smoothstep(0.0, 0.25 + 0.4 * nt, rel);
            float fall = c.pbase - p.y;
            float fp = smoothstep(0.15, 1.2, c.rain * (0.4 + 1.2 * nn));
            vec2 sxz = p.xz + NoiseOff.xz + vec2(0.22, 0.09) * fall;
            float st1 = texture(Noise, sxz / 1100.0 + vec2(0.17, 0.59)).a, st2 = texture(Noise, sxz / 380.0 + vec2(0.83, 0.31)).a;
            // the curtains are not one unbroken sheet from base to ground: denser and thinner stretches along the
            // fall
            float sv = texture(Noise, vec2(sxz.x / 700.0, fall / 260.0) + vec2(0.37, 0.11)).a;
            st2 = mix(st2, 0.5, smoothstep(1500.0, 3500.0, t));
            float streak = mix(1.0, smoothstep(0.2, 0.8, 0.5 * st1 + 0.3 * st2 + 0.2 * sv) * 1.3 + 0.35, mix(0.85, 0.4, c.snow) * smoothstep(0.4, 4.0, c.rain));
            streak = mix(1.0, streak, smoothstep(300.0, 1200.0, t) * (1.0 - smoothstep(0.25, 0.6, abs(dir.y))));
            float sr = 0.00025e-0 * Extra.x * pow(c.rain, 0.63) * mix(1.0, 2.0, c.snow) * (0.4 + 1.2 * nn) * streak
                     * smoothstep(24.0, 120.0, t) * topf * fp * smoothstep(0.0, 0.2, c.cover)
                     * smoothstep(0.02, 0.35, c.path) * mix(1.0, 0.5, smoothstep(3500.0, 8000.0, hmP))
                     * (1.0 - smoothstep(0.6, 0.95, t / max(1.0, Params.x)));
            if (sr > 1e-5) {
                // lit by what gets through the storm above it: dark grey under a thunderstorm, paler under a shower
                float cdk = mix(0.68, 1.0, 1.0 / (1.0 + 2.5 * max(c.path - 0.15, 0.0))) * mix(1.06, 0.9, smoothstep(0.6, 1.8, streak))
                          * mix(0.9, 1.05, smoothstep(0.0, 0.8, rel));
                float trU = exp(-1.4 * c.path);
                vec3 sc = (mix(amb, vec3(lum), 0.55) * mix(0.82, 0.95, c.snow) * mix(0.42, 0.92, 1.0 / (1.0 + 1.3 * c.path))
                          + sun * (0.03 + 0.12 * trU) * mix(1.0, 1.6, c.snow)) * cdk;
                if (Flash.z > 0.001) sc += vec3(0.82, 0.86, 1.0) * Flash.z * 0.6 * mix(0.5, 1.0, night) * exp(-length(vec3(p.xz - Flash.xy, (p.y - Bolt.x) * 0.4)) / 130.0);
                float ex = exp(-sr * sh);
                acc += T * sc * (1.0 - ex);
                tw += T * (1.0 - ex) * t; wsum += T * (1.0 - ex);
                T *= ex;
            }
            if (!inCl) { skipped = sh; t += sh; continue; }
        }
        bool empty = clearCol(c) || p.y < c.base - 20.0 || p.y > c.top + 20.0;
        vec2 dk = vec2(0.0);
        if (dkPre.x < -1.5) gIce = 0.0;
        if (!empty) { dk = dkPre.x > -1.5 ? dkPre : density(p, c, false, t * gZoom); empty = dk.x < 0.0; }
        if (empty) {
            float s = t > noSkip ? step * 2.5 : step;
            if (useVol() && t > noSkip && dk.x > -0.5) {
                float free = 40.0 / max(length(dir.xz), 0.05);
                if (!clearCol(c)) {
                    float gapY = p.y < c.base - 20.0 ? c.base - 20.0 - p.y : p.y > c.top + 20.0 ? c.top + 20.0 - p.y : 0.0;
                    free = gapY == 0.0 ? 0.0 : gapY * dir.y > 0.0 ? min(free, gapY / dir.y + 1.0) : free;
                }
                s = max(s, free);
            }
            if (t < tn ? i > 300 : jf > 300) s = max(s, need);
            skipped = s;
            t += s;
            continue;
        }
        if (skipped > step) {
            // a long stride landed inside cloud: go back and walk in at the normal step, so small or thin clouds are
            // not cut differently every time the camera moves
            t -= skipped; noSkip = t + skipped; skipped = 0.0;
            continue;
        }
        float sig = dk.x * dk.y, fine = clamp(t * 0.0009 * gZoom, 0.4, 3.0);
        // a gap inside the cloud's bounds: the plain step, and if it ends in cloud walk that last bit finely
        if (T > 0.6 && sig > 1e-4 && gap > 1.5 * fine) { t -= gap; noGap = t + gap; gap = 0.0; continue; }
        skipped = 0.0;
        step = clamp(t * 0.0018 * gZoom, 1.0, 9.0);
        // thin cirrus: the strands are a few blocks deep, steps sized for the larger drawn pixel grain them
        step /= mix(1.0, gRes, gIce * smoothstep(0.1, 0.3, T));
        step *= 1.0 + 1.5 * smoothstep(0.5, 0.05, T);
        step = max(step, need);
        if (T > 0.6 && (sig > 1e-4 || t < noGap)) step = min(step, max(fine, sig > 1e-4 ? mix(0.04, 0.06, gIce) / sig : 0.0));
        gap = sig > 1e-4 ? 0.0 : step;
        if (t < tn ? i > 300 : jf > 300) step = max(step, need);
        if (sig > 1e-4) {
            float thick = max(3.0, c.top - c.base);
            float h = clamp((p.y - c.base) / thick, 0.0, 1.0);
            bool fresh = !lightOk || t - tC > 2.5 * step || (T > 0.25 && (T * sig * step > 0.06 || t - tC > max(6.0, t * 0.004 * gZoom)));
            lightOk = fresh;
            if (useVol()) {
                if (fresh && t - tO > 6.0 + 0.008 * t) { tO = t; olC = ownLayer(p, 1.0); }
                h = olC.x; thick = olC.y;
            }
            if (fresh) tC = t;
            float od = odC;
            // geometric taps from 1.5 blocks out: the near sample sets the lit fringe, the far ones the self-shadow
            if (fresh) {
            od = 0.0;
            float e0 = 0.0, e1 = 8.0, ice0 = gIce, lay0 = gLay;
            for (int j = 0; j < 6; j++) {
                if (od > 80.0) break;
                gFar = j > 2;
                od += sigmaAt(p + L * (0.5 * (e0 + e1)), j > 2) * (e1 - e0);
                e0 = e1; e1 *= 2.1;
            }
            gFar = false; gIce = ice0; gLay = lay0;
            od *= mix(1.0, 0.45, gStrat);
            if (t - tF > 15.0 + 0.01 * t) { tF = t; odF = sunFar(p, L, 330.0); }
            od += odF;
            odC = od;
            }
            float cb = smoothstep(120.0, 400.0, thick);
            // congestus (deep, not yet a storm): less multiple-scatter fill, so the shaded flank is blue-grey
            float deepL = smoothstep(120.0, 260.0, thick) * (1.0 - cb);
            if (fresh && useVol()) { paC = c.path * olC.z; pbC = c.pbase; }
            else if (fresh) {
                float sp = 0.0, sb = 0.0, sw = 0.0;
                for (int k = 0; k < 5; k++) {
                    vec2 o = k == 0 ? vec2(0.0) : 24.0 * vec2(k < 3 ? 1.0 : -1.0, (k & 1) == 1 ? 1.0 : -1.0);
                    Col q = k == 0 ? c : column(p.xz + o);
                    if (clearCol(q)) continue;
                    float tq = max(q.top - q.base, 1.0), wq = k == 0 ? 2.0 : 1.0;
                    sp += wq * q.path * clamp((q.top - p.y) / tq, 0.0, 1.0); sb += wq * q.pbase; sw += wq;
                }
                paC = sp / max(sw, 1e-3); pbC = sw > 0.0 ? sb / sw : c.pbase;
            }
            float pa = paC;
            od = max(od, 60.0 * pa * smoothstep(0.25, 0.6, L.y) * (1.0 - smoothstep(4.0, 30.0, p.y - pbC)));
            float dif = 1.0 / (1.0 + 3.0 * max(pa - 0.15, 0.0));
            vec3 sl = vec3(0.0);
            float aa = 1.0, bb = 1.0, cc = 1.0;
            for (int o = 0; o < 4; o++) {
                sl += aa * exp(-bb * od) * phase(cosT, cc * pf) * (o == 0 ? 1.0 : mix(0.15, 1.0, dif));
                aa *= mix(mix(0.55, 0.52, deepL), 0.7, cb); bb *= mix(0.4, 0.3, cb); cc *= 0.5;
            }
            float powder = mix(1.0, 1.0 - exp(-sig * 6.0), 0.6 * (0.5 - 0.5 * cosT));
            float rim = mix(1.0, smoothstep(0.0, 10.0, odC), 0.75 * smoothstep(0.4, 0.85, cosT) * mix(0.15, 1.0, smoothstep(0.06, 0.3, L.y)));
            if (fresh) { gFar = true; oduC = sigmaAtC(p + vec3(0.0, 5.0, 0.0), c, true) * 7.0 + sigmaAtC(p + vec3(0.0, 18.0, 0.0), c, true) * 20.0 + sigmaAtC(p + vec3(0.0, 45.0, 0.0), c, true) * 35.0; gFar = false; }
            float odu = oduC;
            float ao = exp(-odu * 0.2);
            // sky light is blue (the shadow side of a cumulus is blue-grey), the base is lit only by the ground
            // bounce: dark, flat
            vec3 ambL = mix(amb, vec3(lum), 0.15) * mix(0.45, 1.0, smoothstep(0.0, 0.35, h)) * mix(0.88, 1.0, ao) + vec3(0.06, 0.055, 0.045) * lum;
            float dkS = mix(0.45, 1.0, dif);
            dkS *= mix(1.0, 0.62, (1.0 - smoothstep(0.1, 0.5, L.y)) * smoothstep(0.2, 0.85, cosT) * (1.0 - night));
            float Td = 1.0 / (1.0 + 16.0 * pa);
            vec3 S = (sun * sl * powder + sun * mix(0.15, 0.11, deepL) * Td * mix(0.7, 1.0, h) * exp(-0.08 * od)) * rim + ambL * dkS;
            if (Flash.z > 0.001) {
                float fd = length(vec3(p.xz - Flash.xy, (p.y - Bolt.x) * 0.6));
                S += vec3(0.82, 0.86, 1.0) * Flash.z * mix(0.55, 1.0, night) * (0.45 * exp(-fd / 150.0) + 2.5 * exp(-fd / 45.0));
            }
            float ex = exp(-sig * step);
            acc += T * S * (1.0 - ex);
            tw += T * (1.0 - ex) * t; wsum += T * (1.0 - ex);
            wNear += T * (1.0 - ex) * max(exp(-t / 70.0), 0.45 * c.low * (1.0 - smoothstep(60.0, 110.0, p.y - c.pbase)));
            T *= ex;
        }
        t += step;
    }
    float alpha = 1.0 - T;
    if (t < bT) TB = T;
    float fT = 0.0;
    float fadeN = 1.0 - smoothstep(0.6, 1.0, (wsum > 0.0 ? tw / wsum : t0) / max(FogCloudsEnd, Params.x * 1.15));
    {
        float tmn = wsum > 0.0 ? tw / wsum : t0;
        vec2 qn = (dir.xz * tmn + NoiseOff.xz) / 1800.0;
        float rn = texture(Noise, qn).a * 0.6 + texture(Noise, qn * 3.1 + 0.37).a * 0.4;
        fadeN *= 1.0 - smoothstep(0.62, 0.95, tmn / max(1.0, Params.x) + 0.45 * (rn - 0.5));
    }
    vec4 fs = alpha * fadeN < 0.97 ? farStorm(dir, tScene, jit, sun, amb, lum, night, L, fT) : vec4(0.0);
    if (fw < 0.003 && alpha < 0.003 && fs.a < 0.003 && shade > 0.997 && bolt.w < 0.003 && Tf > 0.997 && Obsc.x * min(tScene, rainPath(dir)) < 0.001) discard;
    vec3 col = acc / max(alpha, 1e-4);
    // soft shoulder on the luminance only, so warm sunlit tops and blue shadow sides keep their hue
    float Lc = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float Lt = 1.0 - exp(-Lc * 1.1);
    col = col * (Lt / max(Lc, 1e-4));
    col = mix(col, vec3(Lt), smoothstep(0.85, 1.0, max(col.r, max(col.g, col.b))) * 0.5);
    col = min(col, vec3(1.0));
    if (wsum > 0.0) col = mix(col, max(col, rainVeil(dir)), clamp(wNear / wsum, 0.0, 1.0));
    // haze scale: the march range (a towering storm 1.5 km out stays solid), not vanilla's flat-cloud fog distance
    float d = (wsum > 0.0 ? tw / wsum : t0) / max(FogCloudsEnd, Params.x * 1.15);
    vec3 air = mix(mix(amb, vec3(lum), 0.35) * 1.25, FogColor.rgb, smoothstep(0.3, 0.9, d));
    col = mix(col, air, clamp(0.55 * d * d + 0.15 * d, 0.0, 1.0));
    alpha *= fadeN;
    // far storms behind the (faded) near result
    if (fs.a > 0.0) {
        float aN = alpha;
        alpha = 1.0 - (1.0 - aN) * (1.0 - fs.a);
        col = (col * aN + fs.rgb * (1.0 - aN)) / max(alpha, 1e-4);
        float tn1 = wsum > 0.0 ? tw / wsum : fT;
        tw = (aN * tn1 + (1.0 - aN) * fs.a * fT) / max(alpha, 1e-4); wsum = 1.0;
    }
    float tc = wsum > 0.0 ? tw / wsum : t0;
    float tl = tScene > 1e8 ? tc : mix(0.6 * tScene, tc, smoothstep(0.1, 0.7, alpha));
    float tLow = Obsc.y <= 0.0 ? 0.0 : (dir.y > 1e-4 ? min(tc, Obsc.y / dir.y) : tc);
    float trW = exp(-3.0 * tLow * Obsc.z);
    col = mix(FogColor.rgb, col, trW);
    if (tScene > 1e8) alpha *= trW;
    float a2 = 1.0 - (1.0 - alpha) * shade * Tf;
    vec3 pm = FogOrig.w > 0.0 ? fogC * (1.0 - Tf) + col * alpha * Tf + bolt.rgb * TB
                              : col * alpha + fogC * (1.0 - Tf) * (1.0 - alpha) + bolt.rgb * TB;
    a2 = 1.0 - (1.0 - a2) * (1.0 - bolt.w * TB);
    float up = smoothstep(0.0, 0.25, dir.y) * (tScene > 1e8 ? 1.0 : alpha), wet = 3.0 + 3.0 * up;
    float tR = max(rainPath(dir), 450.0 * up);
    vec3 veil = rainVeil(dir);
    float trP = exp(-wet * min(max(min(tl, tR), 450.0 * up), tScene) * Obsc.x);
    float trB = openSky ? exp(-3.0 * max(tR - tc, 0.0) * Obsc.x) : 1.0;
    pm += veil * (1.0 - a2) * (1.0 - trB); a2 = 1.0 - (1.0 - a2) * trB;
    pm = veil * (1.0 - trP) + pm * trP; a2 = 1.0 - (1.0 - a2) * trP;
    if (a2 < 0.003 && fw < 0.003) discard;
#ifdef REPROJ
    gl_FragDepth = alpha > 0.05 ? repDepth(tc) : tScene < 1e8 ? repDepth(tScene) : 1.0;
#endif
    emitPm(pm, a2, fw);
}
