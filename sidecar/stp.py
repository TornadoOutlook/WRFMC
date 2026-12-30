"""Significant Tornado Parameter for (nz, ny, nx) columns, numpy or cupy: the effective-layer form with the
cap (Thompson et al. 2012)."""
from parcel import G, Lv, cpd, Rd, eps

INFLOW = (0.0, 250.0, 500.0, 750.0, 1000.0, 1500.0, 2000.0, 2500.0, 3000.0)


def _es(xp, tk): return 611.2 * xp.exp(17.67 * (tk - 273.15) / (tk - 29.65))


def _at(xp, a, z, h):
    """a at height h (ny, nx or number) above ground."""
    o = a[0]
    for k in range(z.shape[0] - 1): o = xp.where(h > z[k], a[k] + (a[k + 1] - a[k]) * xp.clip((h - z[k]) / xp.maximum(z[k + 1] - z[k], 1e-3), 0, 1), o)
    return o


def lift(xp, th0, q0, z0, p, tv, z):
    """CAPE, CIN (<= 0, below the level of free convection), LCL and EL (m) of parcels th0 (K), q0 (kg/kg) from height
    z0 (m)."""
    def gam(t, pp):
        e = _es(xp, t); rs = eps * e / xp.maximum(pp - e, 1.0)
        return G * (1 + Lv * rs / (Rd * t)) / (cpd + Lv * Lv * rs * eps / (Rd * t * t))
    n = z.shape[0]; th0 = th0 * xp.ones_like(z[0]); q0 = q0 * xp.ones_like(z[0])
    zero = xp.zeros_like(z[0]); cape, cin, neg, b0, lcl, el = zero, zero, zero, zero, zero + 1e5, zero
    tp = th0 * (p[0] / 1e5) ** 0.2857; sat = xp.zeros(zero.shape, bool); on = z[0] >= z0
    e = _es(xp, tp); lr0 = xp.log(xp.maximum(eps * e / xp.maximum(p[0] - e, 1.0), 1e-9) / xp.maximum(q0, 1e-9))
    b0 = G * (tp * (1 + 0.608 * q0) - tv[0]) / tv[0]
    for k in range(1, n):
        dzk = z[k] - z[k - 1]; td = th0 * (p[k] / 1e5) ** 0.2857; e = _es(xp, td)
        lr = xp.log(eps * e / xp.maximum(p[k] - e, 1.0) / xp.maximum(q0, 1e-9))
        f = xp.where(sat | (lr0 <= 0), 0.0, xp.where(lr > 0, 1.0, lr0 / xp.maximum(lr0 - lr, 1e-9)))
        lcl = xp.where((f < 1) & (lcl > 9e4), z[k - 1] + f * dzk, lcl); lr0 = lr; sat = f < 1; dz = (1 - f) * dzk
        tm = xp.where(f > 0, tp + f * (td - tp), tp); pl = p[k] * (p[k - 1] / p[k]) ** (1 - f)
        te = 0.5 * (tv[k] + tv[k - 1]); hy = lambda t: t / te
        for i in range(2):
            a = pl * (p[k] / pl) ** (i / 2); m = pl * (p[k] / pl) ** (i / 2 + 0.25)
            th_ = tm - gam(tm, a) * hy(tm) * dz / 4; tm = tm - gam(th_, m) * hy(th_) * dz / 2
        tp = xp.where(sat, tm, td); e = _es(xp, tp); qp = xp.where(sat, xp.minimum(q0, eps * e / xp.maximum(p[k] - e, 1.0)), q0)
        b = G * (tp * (1 + 0.608 * qp) - tv[k]) / tv[k]
        # part of the layer above the parcel's start, split where the buoyancy changes sign
        w = xp.clip((z[k] - z0) / xp.maximum(dzk, 1e-3), 0, 1); bs = b - (b - b0) * w; d = w * dzk
        s = xp.where(bs * b < 0, bs / xp.where(bs == b, 1.0, bs - b), 1.0)
        pos = 0.5 * d * (s * xp.maximum(bs, 0) + (1 - s) * xp.maximum(b, 0)); ng = 0.5 * d * (s * xp.minimum(bs, 0) + (1 - s) * xp.minimum(b, 0))
        pos = xp.where((bs * b >= 0), 0.5 * d * (xp.maximum(bs, 0) + xp.maximum(b, 0)), pos); ng = xp.where((bs * b >= 0), 0.5 * d * (xp.minimum(bs, 0) + xp.minimum(b, 0)), ng)
        pos = xp.where(sat, pos, 0)
        neg = neg + ng; cin = xp.where((pos > 0) & (cape < 25), neg, cin); cape = cape + pos
        el = xp.where(pos > 0, xp.where(b < 0, z[k - 1] + (1 - w) * dzk + s * d, z[k]), el); b0 = b
    return cape, xp.where(cape > 0, cin, neg), lcl, el


def mixed(xp, th, q, p, depth=1e4):
    """Mean theta and vapour of the lowest 100 hPa."""
    a = b = m = xp.zeros_like(p[0]); lim = p[0] - depth
    for k in range(p.shape[0] - 1):
        d = xp.maximum(p[k] - p[k + 1], 1e-3); f = xp.clip((p[k] - lim) / d, 0, 1); w = f * d
        a = a + w * (th[k] + 0.5 * f * (th[k + 1] - th[k])); b = b + w * (q[k] + 0.5 * f * (q[k + 1] - q[k])); m = m + w
    m = xp.maximum(m, 1e-3); return a / m, b / m


def _mean(xp, z, u, v, h0, h1):
    mu = mv = mz = xp.zeros_like(z[0])
    for k in range(z.shape[0] - 1):
        d = xp.maximum(z[k + 1] - z[k], 1e-3); a = xp.clip((h0 - z[k]) / d, 0, 1); b = xp.clip((h1 - z[k]) / d, 0, 1); w = (b - a) * d; c = 0.5 * (a + b)
        mu = mu + w * (u[k] + (u[k + 1] - u[k]) * c); mv = mv + w * (v[k] + (v[k + 1] - v[k]) * c); mz = mz + w
    mz = xp.maximum(mz, 1.0); return mu / mz, mv / mz


def right_mover(xp, z, u, v):
    """Bunkers et al. 2000: 0-6 km mean wind, 7.5 m/s to the right of the shear between 0-0.5 and 5.5-6 km."""
    mu, mv = _mean(xp, z, u, v, 0.0, 6000.0); a, b = _mean(xp, z, u, v, 0.0, 500.0); c, d = _mean(xp, z, u, v, 5500.0, 6000.0)
    su, sv = c - a, d - b; s = xp.maximum(xp.hypot(su, sv), 0.1); return mu + 7.5 * sv / s, mv - 7.5 * su / s


def helicity(xp, z, u, v, cx, cy, top):
    """Storm-relative helicity (m2/s2) from the ground to top (m)."""
    o = xp.zeros_like(z[0])
    for k in range(z.shape[0] - 1):
        f = xp.clip((top - z[k]) / xp.maximum(z[k + 1] - z[k], 1e-3), 0, 1); ue, ve = u[k] + (u[k + 1] - u[k]) * f, v[k] + (v[k + 1] - v[k]) * f
        o = o + (ue - cx) * (v[k] - cy) - (u[k] - cx) * (ve - cy)
    return o


def parts(xp, p, th, q, z, u, v):
    """p Pa, th K, q kg/kg, u east, v north m/s at heights z (m above ground, rising, lowest near the ground); any
    southern-hemisphere turn is not known here."""
    tv = th * (p / 1e5) ** 0.2857 * (1 + 0.608 * q)
    tm, qm = mixed(xp, th, q, p); cape, cin, lcl, _ = lift(xp, tm, qm, z[0], p, tv, z)
    open_ = xp.ones(z[0].shape, bool); top = xp.zeros_like(z[0]); best = xp.zeros_like(z[0]); elm = xp.zeros_like(z[0])
    for i, h in enumerate(INFLOW):
        c, n, _, el = lift(xp, _at(xp, th, z, h), _at(xp, q, z, h), max(h, 0.0), p, tv, z)
        elm = xp.where(open_ & (c > best), el, elm); best = xp.where(open_, xp.maximum(best, c), best)
        ok = (c >= 100) & (n >= -250)
        if i:
            r = xp.minimum(xp.where(c < 100, (c0 - 100) / xp.maximum(c0 - c, 1e-3), 1.0), xp.where(n < -250, (n0 + 250) / xp.maximum(n0 - n, 1e-3), 1.0))
            top = xp.where(open_ & ~ok, INFLOW[i - 1] + xp.clip(r, 0, 1) * (h - INFLOW[i - 1]), top)
        open_ = open_ & ok; top = xp.where(open_, max(h, 1.0), top); c0, n0 = c, n
    cx, cy = right_mover(xp, z, u, v); esrh = xp.where(top > 0, helicity(xp, z, u, v, cx, cy, top), 0.0)
    h = 0.5 * elm; bwd = xp.where(top > 0, xp.hypot(_at(xp, u, z, h) - u[0], _at(xp, v, z, h) - v[0]), 0.0)
    return dict(mlcape=cape, mlcin=cin, mllcl=lcl, top=top, esrh=esrh, bwd=bwd)


def stp(xp, p, th, q, z, u, v):
    d = parts(xp, p, th, q, z, u, v)
    o = (d["mlcape"] / 1500.0 * xp.clip((2000.0 - d["mllcl"]) / 1000.0, 0, 1) * xp.maximum(d["esrh"], 0) / 150.0
         * xp.where(d["bwd"] < 12.5, 0.0, xp.minimum(d["bwd"] / 20.0, 1.5)) * xp.clip((200.0 + d["mlcin"]) / 150.0, 0, 1))
    return o.astype(xp.float32)
