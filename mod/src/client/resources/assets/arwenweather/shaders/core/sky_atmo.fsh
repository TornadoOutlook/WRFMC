#version 330

#moj_import <minecraft:fog.glsl>


layout(std140) uniform SkyAtmo {
    mat4 InvViewProj;
    vec4 Sun;      // xyz world direction to the sun, w elevation (deg)
    vec4 Params;
    vec4 Dim;
};

in vec2 texCoord;
out vec4 fragColor;

const float RE = 6360e3, RA = 6420e3, HR = 8000.0, HM = 1200.0, BM = 12e-6, G = 0.8;
const vec3 BR = vec3(5.8e-6, 13.5e-6, 33.1e-6);
const vec3 BO = vec3(2.0e-6, 2.2e-6, 0.085e-6);
const float PI = 3.14159265;

float oz(float h) { return max(0.0, 1.0 - abs(h - 25e3) / 15e3); }

float raySphere(vec3 o, vec3 d, float r) {
    float b = dot(o, d), c = dot(o, o) - r * r;
    return -b + sqrt(max(b * b - c, 0.0));
}

vec3 single(vec3 d, vec3 s) {
    vec3 o = vec3(0.0, RE + 2.0, 0.0);
    float L = min(raySphere(o, d, RA), 300e3);
    float ds = L / 12.0;
    float mu = dot(d, s);
    vec3 odv = vec3(0.0), sumR = vec3(0.0), sumM = vec3(0.0);
    for (int i = 0; i < 12; i++) {
        vec3 p = o + d * ((float(i) + 0.5) * ds);
        float r = length(p), h = r - RE;
        float hr = exp(-h / HR) * ds, hm = exp(-h / HM) * ds;
        odv += BR * hr + BO * oz(h) * ds + 1.1 * BM * hm;
        // in the earth's shadow? (cos of the sun's zenith angle here against the tangent; h(r+RE)/r^2 = 1-(RE/r)^2)
        float cosz = dot(p / r, s);
        if (cosz <= -sqrt(max(h * (r + RE), 0.0)) / r) continue;
        float Ll = raySphere(p, s, RA), dl = Ll / 8.0;
        vec3 ods = vec3(0.0);
        for (int j = 0; j < 8; j++) {
            float hl = length(p + s * ((float(j) + 0.5) * dl)) - RE;
            ods += (BR * exp(-hl / HR) + BO * oz(hl) + 1.1 * BM * exp(-hl / HM)) * dl;
        }
        vec3 att = exp(-(odv + ods));
        sumR += att * hr;
        sumM += att * hm;
    }
    float pr = 3.0 / (16.0 * PI) * (1.0 + mu * mu);
    float g2 = G * G;
    float pm = 3.0 / (8.0 * PI) * (1.0 - g2) * (1.0 + mu * mu) / ((2.0 + g2) * pow(1.0 + g2 - 2.0 * G * mu, 1.5));
    return 20.0 * (sumR * BR * pr + sumM * BM * pm);
}

vec3 full(vec3 d, vec3 s, float sel) {
    vec3 ss = single(d, s);
    float tw = clamp(-sel / 3.0, 0.0, 1.0) * sqrt(max(d.y, 0.0));
    ss *= 1.0 - tw * vec3(0.55, 0.3, 0.0);
    float k = sel >= 0.0 ? 0.010 * exp(min(sel, 4.0) / 2.6) : 0.010 * exp(sel / 4.2);
    vec3 ms = (k + 0.00004) * vec3(0.22, 0.45, 1.0) * (0.55 + 0.45 * exp(-3.0 * max(d.y, 0.0)));
    ss += ms;
    // by day multiple scattering whitens the low sky (single scattering alone leaves it greenish)
    float hz = exp(-max(d.y, 0.0) / 0.15) * smoothstep(1.0, 15.0, sel) * 0.7;
    const vec3 HAZE = vec3(0.80, 0.90, 1.06);
    return mix(ss, HAZE / dot(HAZE, vec3(0.2126, 0.7152, 0.0722)) * dot(ss, vec3(0.2126, 0.7152, 0.0722)), hz);
}

float lum(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

vec3 tone(vec3 L) {
    L *= Params.x;
    float y = max(lum(L), 1e-6);
    vec3 c = L * (1.0 - exp(-y)) / y;
    float m = max(c.r, max(c.g, c.b));
    if (m > 1.0) c = c / m + (1.0 - 1.0 / m) * 0.6;
    return pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2));
}

vec3 weather(vec3 col) {
    // rain and thunder darken and grey the sky like vanilla's sky colour (as SkyAtmo.weather)
    float rain = Params.y, thunder = Params.z;
    return mix(col, vec3(lum(col)), 0.6 * rain) * vec3(1.0 - 0.5 * rain, 1.0 - 0.5 * rain, 1.0 - 0.4 * rain) * (1.0 - 0.5 * thunder);
}

void main() {
    vec2 ndc = texCoord * 2.0 - 1.0;
    vec4 far = InvViewProj * vec4(ndc, 1.0, 1.0);
    vec3 dir = normalize(far.xyz / far.w);
    float clear = Params.w;
    if ((dir.y <= 0.0 && clear < 0.01) || Dim.x > 0.995) { fragColor = vec4(FogColor.rgb, 1.0); return; }

    vec2 hd = dir.xz / max(length(dir.xz), 1e-5);
    float ye = sqrt(max(dir.y, 0.0) * max(dir.y, 0.0) + 0.03 * 0.03);
    float c = sqrt(max(1.0 - ye * ye, 0.0));
    vec3 d = vec3(hd.x * c, ye, hd.y * c);
    vec3 col = weather(tone(full(d, normalize(Sun.xyz), Sun.w)));

    float rho = 16.0 * length(dir.xz) / max(dir.y, 1e-4);
    float sph = 16.0 + 0.969 * rho;
    float f = (dir.y <= 0.0 || rho > 512.0) ? 1.0 : linear_fog_value(sph, 0.0, FogSkyEnd);
    float mu = max(dot(dir, normalize(Sun.xyz)), 0.0);
    float glow = clamp(Dim.y, 0.0, 1.0) * 0.9 * (mu * mu) * (mu * mu) * (mu * mu);
    col = mix(col, FogColor.rgb, max(max(f * FogColor.a * (1.0 - clear), clamp(Dim.x, 0.0, 1.0)), glow));

    // dither against banding in the dark twilight gradients
    float n = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    col += (n - 0.5) / 255.0;
    fragColor = vec4(col, 1.0);
}
