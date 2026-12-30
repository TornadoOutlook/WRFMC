"""CUDA versions of parcel.surface_cape and stp.stp, one thread per column. Same maths as the reference
modules, in float32."""
import cupy as cp

_SRC = r"""
#define G 9.81f
#define LV 2.5e6f
#define CPD 1004.0f
#define RD 287.0f
#define EPS 0.622f
__device__ __forceinline__ float es(float tk) { return 611.2f * expf(17.67f * (tk - 273.15f) / (tk - 29.65f)); }

// stp.lift: CAPE, CIN, LCL, EL of the parcel th0, q0 from height z0; columns with stride nc
__device__ void lift(float th0, float q0, float z0, const float* p, const float* tv, const float* z, int nz, long nc, float* o) {
    float cape = 0.f, cin = 0.f, neg = 0.f, lcl = 1e5f, el = 0.f;
    float tp = th0 * powf(p[0] / 1e5f, 0.2857f), e = es(tp);
    float lr0 = logf(fmaxf(EPS * e / fmaxf(p[0] - e, 1.f), 1e-9f) / fmaxf(q0, 1e-9f));
    float b0 = G * (tp * (1.f + 0.608f * q0) - tv[0]) / tv[0]; bool sat = false;
    for (int k = 1; k < nz; k++) {
        long i = k * nc, j = i - nc; float pk = p[i], dzk = z[i] - z[j], td = th0 * powf(pk / 1e5f, 0.2857f);
        e = es(td); float lr = logf(EPS * e / fmaxf(pk - e, 1.f) / fmaxf(q0, 1e-9f));
        float f = (sat || lr0 <= 0.f) ? 0.f : (lr > 0.f ? 1.f : lr0 / fmaxf(lr0 - lr, 1e-9f));
        if (f < 1.f && lcl > 9e4f) lcl = z[j] + f * dzk;
        lr0 = lr; sat = f < 1.f; float dz = (1.f - f) * dzk, tm = f > 0.f ? tp + f * (td - tp) : tp;
        if (sat) {
            float pl = pk * powf(p[j] / pk, 1.f - f), te = 0.5f * (tv[i] + tv[j]);     // the parcel cools with the pressure: T/te times its own rate per metre
            for (int h = 0; h < 2; h++) {
                float tk = tm, dd = dz / 4.f;
                for (int g = 0; g < 2; g++) {
                    float pp = pl * powf(pk / pl, 0.5f * h + 0.25f * g), ee = es(tk), rs = EPS * ee / fmaxf(pp - ee, 1.f);
                    float gm = G * (1.f + LV * rs / (RD * tk)) / (CPD + LV * LV * rs * EPS / (RD * tk * tk));
                    tk = tm - gm * tk / te * dd; dd = dz / 2.f;
                }
                tm = tk;
            }
        }
        tp = sat ? tm : td; float qp = q0;
        if (sat) { e = es(tp); qp = fminf(q0, EPS * e / fmaxf(pk - e, 1.f)); }
        float b = G * (tp * (1.f + 0.608f * qp) - tv[i]) / tv[i];
        float w = fminf(fmaxf((z[i] - z0) / fmaxf(dzk, 1e-3f), 0.f), 1.f), bs = b - (b - b0) * w, d = w * dzk, s = bs * b < 0.f ? bs / (bs - b) : 1.f, pos, ng;
        if (bs * b >= 0.f) { pos = 0.5f * d * (fmaxf(bs, 0.f) + fmaxf(b, 0.f)); ng = 0.5f * d * (fminf(bs, 0.f) + fminf(b, 0.f)); }
        else { pos = 0.5f * d * (s * fmaxf(bs, 0.f) + (1.f - s) * fmaxf(b, 0.f)); ng = 0.5f * d * (s * fminf(bs, 0.f) + (1.f - s) * fminf(b, 0.f)); }
        if (!sat) pos = 0.f;
        neg += ng; if (pos > 0.f && cape < 25.f) cin = neg;
        cape += pos; if (pos > 0.f) el = b < 0.f ? z[j] + (1.f - w) * dzk + s * d : z[i];
        b0 = b;
    }
    o[0] = cape; o[1] = cape > 0.f ? cin : neg; o[2] = lcl; o[3] = el;
}
__device__ float at(const float* a, const float* z, int nz, long nc, float h) {
    float o = a[0];
    for (int k = 0; k < nz - 1; k++) if (h > z[k * nc]) o = a[k * nc] + (a[(k + 1) * nc] - a[k * nc]) * fminf(fmaxf((h - z[k * nc]) / fmaxf(z[(k + 1) * nc] - z[k * nc], 1e-3f), 0.f), 1.f);
    return o;
}
__device__ void layer(const float* z, const float* u, const float* v, int nz, long nc, float h0, float h1, float& mu, float& mv) {
    float mz = 0.f; mu = mv = 0.f;
    for (int k = 0; k < nz - 1; k++) {
        long i = k * nc, n = i + nc; float d = fmaxf(z[n] - z[i], 1e-3f), a = fminf(fmaxf((h0 - z[i]) / d, 0.f), 1.f), b = fminf(fmaxf((h1 - z[i]) / d, 0.f), 1.f), w = (b - a) * d, c = 0.5f * (a + b);
        mu += w * (u[i] + (u[n] - u[i]) * c); mv += w * (v[i] + (v[n] - v[i]) * c); mz += w;
    }
    mz = fmaxf(mz, 1.f); mu /= mz; mv /= mz;
}

extern "C" __global__ void cape_k(const float* th0, const float* q0, const float* p, const float* tv, const float* z,
                                  float* out, int nz, int nc) {
    int c = blockIdx.x * blockDim.x + threadIdx.x;
    if (c >= nc) return;
    float o[4];
    lift(th0[c], q0[c], z[c], p + c, tv + c, z + c, nz, nc, o);
    out[c] = o[0];
}

// stp.lift for the parcels th0, q0 of the lowest level: CAPE, CIN, LCL, EL one after the other
extern "C" __global__ void lift_k(const float* th0, const float* q0, const float* p, const float* tv, const float* z,
                                  float* out, int nz, int nc) {
    int c = blockIdx.x * blockDim.x + threadIdx.x;
    if (c >= nc) return;
    float o[4]; lift(th0[c], q0[c], z[c], p + c, tv + c, z + c, nz, nc, o);
    for (int k = 0; k < 4; k++) out[c + (long)k * nc] = o[k];
}

// stp.stp, one thread per column
extern "C" __global__ void stp_k(const float* P, const float* TH, const float* Q, const float* TV, const float* Z, const float* U, const float* V,
                                 float* out, int nz, int nn) {
    int c = blockIdx.x * blockDim.x + threadIdx.x;
    if (c >= nn) return;
    long nc = nn; const float *p = P + c, *th = TH + c, *q = Q + c, *tv = TV + c, *z = Z + c, *u = U + c, *v = V + c;
    float a = 0.f, b = 0.f, m = 0.f, lim = p[0] - 1e4f, o[4], w[4];
    for (int k = 0; k < nz - 1; k++) {
        long i = k * nc, n = i + nc; float d = fmaxf(p[i] - p[n], 1e-3f), f = fminf(fmaxf((p[i] - lim) / d, 0.f), 1.f), x = f * d;
        a += x * (th[i] + 0.5f * f * (th[n] - th[i])); b += x * (q[i] + 0.5f * f * (q[n] - q[i])); m += x;
    }
    m = fmaxf(m, 1e-3f); lift(a / m, b / m, z[0], p, tv, z, nz, nc, o);
    const float H[9] = {0.f, 250.f, 500.f, 750.f, 1000.f, 1500.f, 2000.f, 2500.f, 3000.f}; float top = 0.f, best = 0.f, el = 0.f, c0 = 0.f, n0 = 0.f;
    out[c] = 0.f; if (!(o[0] > 0.f) || o[1] <= -200.f || o[2] >= 2000.f) return;
    for (int i = 0; i < 9; i++) {
        lift(at(th, z, nz, nc, H[i]), at(q, z, nz, nc, H[i]), H[i], p, tv, z, nz, nc, w);
        if (w[0] > best) { best = w[0]; el = w[3]; }
        if (w[0] >= 100.f && w[1] >= -250.f) { top = i ? H[i] : 1.f; c0 = w[0]; n0 = w[1]; continue; }
        if (i) {
            float r = fminf(w[0] < 100.f ? (c0 - 100.f) / fmaxf(c0 - w[0], 1e-3f) : 1.f, w[1] < -250.f ? (n0 + 250.f) / fmaxf(n0 - w[1], 1e-3f) : 1.f);
            top = H[i - 1] + fminf(fmaxf(r, 0.f), 1.f) * (H[i] - H[i - 1]);
        }
        break;
    }
    if (top <= 0.f) return;
    float mu, mv, u0, v0, u6, v6; layer(z, u, v, nz, nc, 0.f, 6000.f, mu, mv); layer(z, u, v, nz, nc, 0.f, 500.f, u0, v0); layer(z, u, v, nz, nc, 5500.f, 6000.f, u6, v6);
    float su = u6 - u0, sv = v6 - v0, s = fmaxf(hypotf(su, sv), 0.1f), cx = mu + 7.5f * sv / s, cy = mv - 7.5f * su / s, srh = 0.f;
    for (int k = 0; k < nz - 1; k++) {
        long i = k * nc, n = i + nc; float f = fminf(fmaxf((top - z[i]) / fmaxf(z[n] - z[i], 1e-3f), 0.f), 1.f), ue = u[i] + (u[n] - u[i]) * f, ve = v[i] + (v[n] - v[i]) * f;
        srh += (ue - cx) * (v[i] - cy) - (u[i] - cx) * (ve - cy);
    }
    float bwd = hypotf(at(u, z, nz, nc, 0.5f * el) - u[0], at(v, z, nz, nc, 0.5f * el) - v[0]);
    out[c] = o[0] / 1500.f * fminf(fmaxf((2000.f - o[2]) / 1000.f, 0.f), 1.f) * fmaxf(srh, 0.f) / 150.f
           * (bwd < 12.5f ? 0.f : fminf(bwd / 20.f, 1.5f)) * fminf(fmaxf((200.f + o[1]) / 150.f, 0.f), 1.f);
}

// gust.estimate for one column: v10, theta_s, z above ground, wind speed, theta; land, dbz (NaN = none)
extern "C" __global__ void gust_k(const float* v10, const float* ths, const float* z, const float* v, const float* th, const bool* land, const float* dbz,
                                  float* gust, float* idx, int nz, int nc) {
    int c = blockIdx.x * blockDim.x + threadIdx.x; if (c >= nc) return;
    const float Z[5] = {0.f, 500.f, 1000.f, 2000.f, 3000.f}, T[5] = {0.95f, 0.9f, 0.8f, 0.6f, 0.4f};
    float w = isfinite(v10[c]) ? v10[c] : 0.f, t0 = ths[c], hmix = 3000.f, zp = 0.f, dp = -1.5f, mech = w, full = 0.f, burst = 0.f; bool found = false;
    for (int k = 0; k < nz; k++) {
        long i = (long)k * nc + c; float zk = z[i]; if (zk > 3000.f) break;
        if (!(zk > 0.f) || !isfinite(v[i]) || !isfinite(th[i])) continue;
        float dth = th[i] - t0, d = dth - 1.5f;
        if (!found && d > 0.f) { hmix = zp + fminf(fmaxf(-dp / fmaxf(d - dp, 1e-6f), 0.f), 1.f) * (zk - zp); found = true; }
        if (!found) { zp = zk; dp = d; }
        float ex = fmaxf(v[i] - w, 0.f), e5 = fmaxf(ex, 0.5f), ri = 9.81f / fmaxf(t0, 200.f) * dth * zk / (e5 * e5);
        float sc = 0.6f * fminf(fmaxf((0.5f - ri) / 0.25f, 0.f), 1.f); bool in = zk <= hmix;
        int q = zk < 500.f ? 0 : zk < 1000.f ? 1 : zk < 2000.f ? 2 : 3; float tr = T[q] + (T[q + 1] - T[q]) * (zk - Z[q]) / (Z[q + 1] - Z[q]);
        mech = fmaxf(mech, w + (in ? 1.f : sc) * tr * ex); full = fmaxf(full, tr * ex);
        if (!in && sc > 0.f && ex > 10.f) burst = fmaxf(burst, sc / 0.6f * fminf(ex / 20.f, 1.f));
    }
    float gf = land[c] ? 1.4f : 1.2f, g = fmaxf(w * gf, mech);
    if (dbz[c] >= 40.f) g = fmaxf(g, (w + full) * gf / 1.4f);
    float r = g / fmaxf(w, 2.f), x = 1.f - expf(-fmaxf(r - 1.25f, 0.f) / 0.8f) + 0.15f * burst, kt = g * 1.943844f;
    gust[c] = g; idx[c] = fminf(fmaxf(x, 0.f), 1.f) * fminf(fmaxf((kt - 12.f) / 13.f, 0.f), 1.f);
}
"""
_mod = None


def _k(name):
    global _mod
    if _mod is None:
        _mod = cp.RawModule(code=_SRC)
    return _mod.get_function(name)


def _f(a):
    return cp.ascontiguousarray(cp.asarray(a, dtype=cp.float32))


def _launch(name, args, shape, nz):
    nc = int(shape[0] * shape[1]); out = cp.empty(shape, cp.float32)
    _k(name)(((nc + 127) // 128,), (128,), (*args, out, cp.int32(nz), cp.int32(nc)))
    return out


def surface_cape(th0, q0, p, tv, z):
    """parcel.surface_cape(cp, ...) in one kernel."""
    return _launch("cape_k", (_f(th0), _f(q0), _f(p), _f(tv), _f(z)), th0.shape, p.shape[0])


def lift(th0, q0, p, tv, z):
    """stp.lift(cp, ...) of parcels from the lowest level in one kernel: (4, ny, nx)."""
    nc = int(th0.size); out = cp.empty((4, *th0.shape), cp.float32)
    _k("lift_k")(((nc + 127) // 128,), (128,), (_f(th0), _f(q0), _f(p), _f(tv), _f(z), out, cp.int32(p.shape[0]), cp.int32(nc)))
    return out


def stp(p, th, q, z, u, v):
    """stp.stp(cp, ...) in one kernel."""
    tv = th * (p / 1e5) ** 0.2857 * (1 + 0.608 * q)
    return _launch("stp_k", (_f(p), _f(th), _f(q), _f(tv), _f(z), _f(u), _f(v)), z.shape[1:], z.shape[0])


def surroundings(fields, storm, nb):
    ny, nx = storm.shape; my, mx = -(-ny // nb), -(-nx // nb); weight = cp.where(storm, 0.02, 1.0).astype(cp.float32)
    iy, ix = cp.minimum(cp.arange(my * nb), ny - 1), cp.minimum(cp.arange(mx * nb), nx - 1)
    def blocks(a):
        a = a[..., iy, :][..., ix].reshape(a.shape[:-2] + (my, nb, mx, nb)).mean(axis=(-3, -1))
        for ax in (-2, -1):
            for _ in range(2):
                n = a.shape[ax]; i = cp.arange(n); a = 0.5 * a + 0.25 * (cp.take(a, cp.maximum(i - 1, 0), ax) + cp.take(a, cp.minimum(i + 1, n - 1), ax))
        return a
    def ax(n, m): x = cp.clip((cp.arange(n) + 0.5) / nb - 0.5, 0, m - 1); i = cp.minimum(x.astype(int), max(m - 2, 0)); return i, cp.minimum(i + 1, m - 1), (x - i).astype(cp.float32)
    j0, j1, g = ax(ny, my); i0, i1, f = ax(nx, mx)
    def back(a):
        b = a[..., j0, :] * (1 - g)[:, None] + a[..., j1, :] * g[:, None]; return b[..., i0] * (1 - f) + b[..., i1] * f
    r = max(1, nb // 2); near = storm.astype(cp.float32)
    for k in (0, 1):
        c = cp.cumsum(cp.pad(near, [(r + 1, r) if q == k else (0, 0) for q in (0, 1)], mode="edge"), axis=k); m = c.shape[k]
        near = (cp.take(c, cp.arange(2 * r + 1, m), k) - cp.take(c, cp.arange(0, m - 2 * r - 1), k)) / (2 * r + 1)
    own = cp.where(storm, 0.0, cp.clip(1.0 - 4.0 * near, 0.0, 1.0)).astype(cp.float32); w = blocks(weight)
    return [(f_ * own + back(blocks(f_ * weight) / w) * (1 - own)).astype(cp.float32) for f_ in fields]


def gust(v10, theta_s, z, v, th, land, dbz):
    nz = z.shape[0]; nc = int(v10.size); g, x = cp.empty(v10.shape, cp.float32), cp.empty(v10.shape, cp.float32)
    _k("gust_k")(((nc + 127) // 128,), (128,), (_f(v10), _f(theta_s), _f(z), _f(v), _f(th), cp.ascontiguousarray(land.astype(bool)), _f(dbz), g, x, cp.int32(nz), cp.int32(nc)))
    return g, x
