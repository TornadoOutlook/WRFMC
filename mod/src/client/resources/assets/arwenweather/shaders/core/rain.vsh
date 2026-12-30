#version 330

layout(std140) uniform Rain {
    mat4 VP;
    vec4 Vel;
    vec4 CamVel;       // camera x y z (m/s), pixels per radian
    vec4 CamPos;       // camera modulo 128 (xz), camera y, time (s, wraps at 512)
    vec4 Look;         // drop size (m), opacity, curtain strength, drizzle 0-1
    vec4 Light;        // colour of the light the drops pass on, night 0-1
    vec4 Gale;
    ivec4 Counts;
    ivec4 Counts2;
    vec4 Tree;
    vec4 Off[24];
};
uniform sampler2D Ground;

out vec2 uv;
flat out vec4 tint;
flat out vec4 kind;

const float BOX[6] = float[6](10.0, 28.0, 64.0, 96.0, 24.0, 56.0);

uint pcg(uint v) { uint s = v * 747796405u + 2891336453u; uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u; return (w >> 22u) ^ w; }
uint gs = 0u;
float rnd() { gs = pcg(gs); return float(gs >> 8u) / 16777216.0; }

vec4 ground(vec2 rel) {
    vec4 g = texelFetch(Ground, ivec2(mod(floor(rel + CamPos.xy), 128.0)), 0);
    return vec4((floor(g.r * 255.0 + 0.5) + 256.0 * floor(g.g * 255.0 + 0.5)) / 32.0 - 512.0 - CamPos.z, g.b, g.a, 0.0);
}

float alt(vec2 v) { return (floor(v.x * 255.0 + 0.5) + 256.0 * floor(v.y * 255.0 + 0.5)) / 32.0 - 512.0 - CamPos.z; }
vec2 under(vec2 rel) {
    vec4 g = texelFetch(Ground, ivec2(mod(floor(rel + CamPos.xy), 128.0)) + ivec2(128, 0), 0);
    return vec2(alt(g.rg), alt(g.ba));
}
// 0 open air, 1 leaves in the way, 2 something solid
int blocked(vec3 u) {
    if (u.y >= ground(u.xz).x) return 0;
    vec2 n = under(u.xz);
    return u.y < n.x ? 2 : u.y >= n.y ? 1 : 0;
}

float h2(ivec2 p) { return float(pcg(uint(p.x & 1023) + 1024u * uint(p.y & 1023)) >> 8u) / 16777216.0; }
float noise(vec2 x) {
    vec2 i = floor(x), f = x - i; f = f * f * (3.0 - 2.0 * f); ivec2 k = ivec2(i);
    return mix(mix(h2(k), h2(k + ivec2(1, 0)), f.x), mix(h2(k + ivec2(0, 1)), h2(k + ivec2(1, 1)), f.x), f.y);
}

void main() {
    int id = gl_VertexID / 6, c = gl_VertexID % 6;
    vec2 q = vec2(c == 1 || c == 2 || c == 4 ? 1.0 : 0.0, c == 2 || c == 4 || c == 5 ? 1.0 : 0.0);
    int layer = id < Counts.x ? 0 : id < Counts.y ? 1 : id < Counts.z ? 2 : id < Counts.w ? 3 : id < Counts2.x ? 4 : id < Counts2.y ? 5 : 6;
    gs = pcg(uint(id) + 7919u); gs ^= uint(layer) * 0x9E3779B9u;
    float L = BOX[min(layer, 5)];
    int sp = id & 3;
    float mult = 0.76 + 0.16 * float(sp);
    vec3 s = vec3(rnd(), rnd(), rnd());
    vec3 p = mod(s * L - Off[min(layer, 5) * 4 + sp].xyz, L) - 0.5 * L;
    float r1 = rnd(), r2 = rnd(), r3 = rnd();
    uv = q; kind = vec4(float(layer), r1, 0.0, 1.0); tint = vec4(0.0);
    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);

    // the wind is not one arrow: it swings the drops a little from place to place
    float t = CamPos.w;
    vec2 wp = p.xz + CamPos.xy;
    vec3 v = vec3(Vel.x, -Vel.y * mult, Vel.z);
    float wind = length(Vel.xz);
    // gusts drift through as patches with more and with less rain, drawn out along the wind
    vec2 wd = wind > 0.5 ? Vel.xz / wind : vec2(1.0, 0.0);
    vec2 a = p.xz + CamPos.xy - Gale.zw;
    vec2 b = vec2(dot(a, wd), dot(a, vec2(-wd.y, wd.x)));
    float patchy = noise(b / vec2(17.0, 7.0)) * 0.6 + noise(b / vec2(6.0, 3.1) + 31.7) * 0.4;
    float dens = mix(1.0, smoothstep(0.28, 0.72, patchy) * 1.7 + 0.12, Look.z);

    if (layer == 6) {
        int n = id - Counts2.y;
        ivec2 cell = ivec2(floor(CamPos.xy)) + ivec2(n % 22, (n / 22) % 22) - 11;
        gs = pcg(uint(cell.x & 127) + 128u * uint(cell.y & 127) + 16384u * uint(n / 484) + 77u);
        vec2 at = vec2(cell) + vec2(rnd(), rnd()) - CamPos.xy;
        vec2 g = under(at);
        float on = rnd(), ph = rnd();
        if (g.y <= g.x || on > 0.12 + 0.88 * Tree.x) return;
        float T = mix(5.0, 0.55, sqrt(Tree.x)) * (0.6 + 0.9 * rnd()), tau = fract(t / T + ph) * T;
        float y = g.y - 4.9 * tau * tau, fallT = sqrt((g.y - g.x) / 4.9);
        at += Vel.xz * 0.012 * tau * tau;
        float d = length(vec3(at.x, max(y, g.x), at.y));
        if (d > 11.0 || d < 0.4) return;
        float fd = (1.0 - smoothstep(6.0, 11.0, d)) * smoothstep(0.4, 1.2, d), lamp = ground(at).y; lamp *= lamp;
        vec3 col = Light.rgb * 0.95 + vec3(1.0, 0.76, 0.46) * lamp * 0.8;
        if (tau < fallT) {
            kind = vec4(0.0, on, 0.0, 1.0);
            float sp6 = 9.8 * tau, el = max(Vel.w * sp6, 0.012), px = d / CamVel.w, W = max(0.006, 1.2 * px);
            vec3 e = vec3(at.x, y, at.y) / d, sd = normalize(vec3(-e.z, 0.0, e.x) + 1e-4);
            gl_Position = VP * vec4(vec3(at.x, y + el * q.y, at.y) + sd * (q.x - 0.5) * W * 1.7, 1.0);
            tint = vec4(col * 1.1, fd * Look.y * 1.25 * min(1.0, 0.006 / W + 0.15));
        } else if (tau < fallT + 0.24) {
            float age = (tau - fallT) / 0.24, S = 0.2;
            vec3 sd = normalize(vec3(-at.y, 0.0, at.x) + 1e-4);
            gl_Position = VP * vec4(vec3(at.x, g.x - 0.01, at.y) + sd * (q.x * 2.0 - 1.0) * S + vec3(0.0, q.y * S, 0.0), 1.0);
            kind = vec4(4.0, on * 97.0, age, S * CamVel.w / d);
            tint = vec4(col * 1.1, fd * Look.y * (1.0 - age * age));
        }
        return;
    }
    if (layer == 4) {
        float life = 0.16 + 0.12 * r1, cyc = t / life + r2;
        gs = pcg(gs ^ uint(int(floor(cyc)) & 0xFFFF) * 2654435761u);
        vec2 at = mod(vec2(rnd(), rnd()) * L - CamPos.xy, L) - 0.5 * L;
        vec4 g = ground(at);
        { vec2 n = under(at); if (n.y > n.x) g = vec4(n.x, g.y, 0.0, 0.0); }
        float age = fract(cyc), d = length(vec3(at.x, g.x, at.y));
        if (g.x > 6.0 || d > 12.0 || d < 0.5) return;
        vec3 up = -normalize(v);
        for (int i = 1; i < 7; i++) { vec3 u = vec3(at.x, g.x + 0.2, at.y) + up * float(i); if (blocked(u) > 0) return; }
        float big = 0.6 + 0.8 * r3, al = Look.y * (1.0 - smoothstep(6.0, 12.0, d)) * min(1.0, dens);
        vec3 w;
        if (g.z > 0.5) {
            float R = (0.05 + 0.22 * age) * big * 1.3;
            w = vec3(at.x + (q.x * 2.0 - 1.0) * R, g.x - 0.1, at.y + (q.y * 2.0 - 1.0) * R);
            kind = vec4(6.0, r1, age, 1.0); al *= 0.5 * (1.0 - age);
        } else {
            vec3 side = normalize(vec3(-at.y, 0.0, at.x) + 1e-4);
            float S = 0.13 * big;
            w = vec3(at.x, g.x - 0.01, at.y) + side * (q.x * 2.0 - 1.0) * S + vec3(0.0, q.y * S, 0.0);
            w.xz += Vel.xz * 0.02 * age * q.y;
            kind = vec4(4.0, r1 * 97.0, age, S * CamVel.w / d); al *= 0.8 * (1.0 - age * age);
        }
        tint = vec4(Light.rgb * 1.15 + vec3(1.0, 0.75, 0.45) * g.y * g.y * 0.7, al);
        gl_Position = VP * vec4(w, 1.0);
        return;
    }
    if (layer == 5) {
        vec4 g = ground(p.xz);
        float d = length(vec3(p.x, g.x, p.z));
        if (g.x > 8.0 || d > 0.5 * L || Gale.x < 0.01) return;
        float S = 1.6 + 2.2 * r1, H = 0.35 + 0.65 * r2;
        vec3 side = normalize(vec3(-p.z, 0.0, p.x) + 1e-4);
        vec3 w = vec3(p.x, g.x - 0.15, p.z) + side * (q.x * 2.0 - 1.0) * S + vec3(0.0, q.y * H, 0.0);
        tint = vec4(Light.rgb * 1.05, Gale.x * 0.20 * smoothstep(2.0, 7.0, d) * (1.0 - smoothstep(0.35 * L, 0.5 * L, d)) * smoothstep(0.35, 0.8, patchy));
        kind = vec4(5.0, r3 * 61.0, t, S / H);
        gl_Position = VP * vec4(w, 1.0);
        return;
    }

    float dist = length(p), lim = 0.5 * L;
    if (dist > lim) return;
    // turbulence: the drops of a few metres swerve together
    vec3 sw = vec3(sin(wp.y * 0.41 + t * 1.9 + p.y * 0.23), 0.0, sin(wp.x * 0.37 + t * 1.6 + p.y * 0.19 + 1.7)) * (0.035 * wind + 0.05);
    v += sw * 1.7;
    // under a roof, a tree or an overhang on the way down? (only the last metres: a hillside upwind lifts the rain
    // over itself)
    vec4 g0 = ground(p.xz);
    vec3 up = -normalize(vec3(v.x, v.y, v.z));
    if (layer < 3) {
        bool leaf = false;
        for (int i = 0; i < 8; i++) {
            vec3 u = p + up * (float(i) * (0.55 + 0.1 * float(i)));
            if (abs(u.x) > 62.0 || abs(u.z) > 62.0) break;
            int k = blocked(u); if (k == 2) return;
            leaf = leaf || k == 1;
        }
        if (leaf && fract(r1 * 53.7) > Tree.y) return;
    } else if (abs(p.x) < 62.0 && abs(p.z) < 62.0 && p.y < g0.x) return;

    vec3 rel = v - CamVel.xyz;
    float len = length(rel); vec3 dir = rel / max(len, 0.01), eye = p / max(dist, 1e-3);
    vec3 side = cross(eye, dir); float sl = length(side);
    side = sl > 0.02 ? side / sl : normalize(cross(eye, vec3(0.31, 0.9, 0.17)));
    float px = dist / CamVel.w;
    float lamp = g0.y * g0.y * (1.0 - smoothstep(0.0, 14.0, abs(p.y - g0.x)));
    vec3 w;
    if (layer == 3) {
        float S = 7.0 + 8.0 * r1, H = 16.0 + 14.0 * r2;
        w = p + side * (q.x - 0.5) * S + dir * (q.y - 0.5) * H;
        kind = vec4(3.0, r3 * 131.0, H / S, 0.0);
        tint = vec4(Light.rgb * (0.95 + 0.2 * r3), Gale.y * 0.085 * dens * smoothstep(14.0, 30.0, dist) * (1.0 - smoothstep(0.32 * L, 0.5 * L, dist)));
        gl_Position = VP * vec4(w, 1.0);
        return;
    }
    float D = Look.x * (0.55 + 1.1 * r1 * r1) * (layer == 0 ? 1.0 : layer == 1 ? 1.9 : 3.6);
    float wpx = max(D, 1.15 * px);
    float al = Look.y * D / wpx * (0.55 + 0.6 * r2) * dens;
    // a drop just before the eye is a blur, not a white bar
    al *= layer == 0 ? smoothstep(0.45, 1.5, dist) * (1.0 - smoothstep(0.35 * L, lim, dist))
        : smoothstep(0.10 * L, 0.24 * L, dist) * (1.0 - smoothstep(0.36 * L, lim, dist));
    float el = Vel.w * len * (0.75 + 0.5 * r3);
    w = p - dir * el * q.y + side * (q.x - 0.5) * (wpx * 1.6 + px * 0.5);
    float glint = 0.95 + 0.45 * r3 * r3;
    tint = vec4(Light.rgb * glint + vec3(1.0, 0.76, 0.46) * lamp * 0.8, al);
    gl_Position = VP * vec4(w, 1.0);
}
