"""Surface-based CAPE for (nz, ny, nx) columns, numpy or cupy. Used by the large-scale maps; the local maps
use fastdiag."""
G = 9.81
Lv, cpd, Rd, eps = 2.5e6, 1004.0, 287.0, 0.622


def surface_cape(xp, th0, q0, p, tv, z):
    """Lowest-level parcel (th0 K, q0 kg/kg): dry adiabat to saturation, then the pseudo-adiabat. p Pa, tv K, z m."""
    es = lambda tk: 611.2 * xp.exp(17.67 * (tk - 273.15) / (tk - 29.65))
    def gam(t, pp):
        rs = eps * es(t) / xp.maximum(pp - es(t), 1.0)
        return G * (1 + Lv * rs / (Rd * t)) / (cpd + Lv * Lv * rs * eps / (Rd * t * t))
    tp = th0 * (p[0] / 1e5) ** 0.2857
    sat = xp.zeros(tp.shape, bool); cape = xp.zeros_like(tp)
    b0 = xp.zeros_like(tp)
    lr0 = xp.log(xp.maximum(eps * es(tp) / xp.maximum(p[0] - es(tp), 1.0), 1e-9) / xp.maximum(q0, 1e-9))
    for k in range(1, p.shape[0]):
        dzk = z[k] - z[k - 1]
        tdry = th0 * (p[k] / 1e5) ** 0.2857
        lr = xp.log(eps * es(tdry) / xp.maximum(p[k] - es(tdry), 1.0) / xp.maximum(q0, 1e-9))
        f = xp.where(sat | (lr0 <= 0), 0.0, xp.where(lr > 0, 1.0, lr0 / xp.maximum(lr0 - lr, 1e-9)))
        lr0 = lr; sat = f < 1; dz = (1 - f) * dzk
        tm = xp.where(f > 0, tp + f * (tdry - tp), tp)
        pl = p[k] * (p[k - 1] / p[k]) ** (1 - f)
        te = 0.5 * (tv[k] + tv[k - 1])
        for i in range(2):
            p0 = pl * (p[k] / pl) ** (i / 2); pm = pl * (p[k] / pl) ** (i / 2 + 0.25)
            tk = tm - gam(tm, p0) * tm / te * dz / 4; tm = tm - gam(tk, pm) * tk / te * dz / 2
        tp = xp.where(sat, tm, tdry)
        rsk = eps * es(tp) / xp.maximum(p[k] - es(tp), 1.0)
        qp = xp.where(sat, xp.minimum(q0, rsk), q0)
        b = G * (tp * (1 + 0.608 * qp) - tv[k]) / tv[k]
        cape += xp.where(sat, 0.5 * (xp.maximum(b0 + f * (b - b0), 0) + xp.maximum(b, 0)) * dz, 0); b0 = b
    return cape
