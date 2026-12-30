"""CAPE, STP and other local map products for the large-scale maps. Each cell gets the column a fresh local
domain would start with there, at sea level and without clouds."""
import numpy as np

import env, parcel, stp
import sounding as SC
from coupling import air_rh, mixed_rh, near_surface_share, qsat, rh_shape, shape_theta, soft_anom, support, w_profile, wind_profile

Z = np.concatenate([[0.0, 10.0, 50.0], np.arange(100.0, 1000.0, 100.0), np.arange(1000.0, 3000.0, 250.0),
                    np.arange(3000.0, 15001.0, 500.0)])


def _stirred(z, length=350.0, top=1200.0, fade=1200.0):
    """Matrix (levels, levels): each level becomes the mean of the air within ~length of it, up to top above the
    ground, less and less over the next fade metres. It stands for what sun and friction make of a column in its first
    hour or two."""
    dz = np.gradient(z); m = np.eye(z.size)
    for k in range(z.size):
        s = length * min(max((top + fade - z[k]) / fade, 0.0), 1.0)
        if s >= 20.0:
            w = (np.exp(-0.5 * ((z - z[k]) / s) ** 2) + np.exp(-0.5 * ((z + z[k]) / s) ** 2)) * dz; m[k] = w / w.sum()
    return m


def _stp(*a):
    """stp.py on the GPU (a chart takes 3 s on the CPU)."""
    try: import cupy as cp, fastdiag
    except ImportError: return stp.stp(np, *a)
    return cp.asnumpy(fastdiag.stp(*(cp.asarray(np.ascontiguousarray(np.broadcast_to(x, a[3].shape)), cp.float32) for x in a)))


def _lift(th0, q0, p, tv, z):
    try: import cupy as cp, fastdiag
    except ImportError: return stp.lift(np, th0, q0, z[0], p, tv, z)
    return cp.asnumpy(fastdiag.lift(*(cp.asarray(np.ascontiguousarray(a), cp.float32) for a in (th0, q0, p, tv, z))))


def _storms(p, th, qv, z, u, v):
    tv = th * (p / 1e5) ** 0.2857 * (1 + 0.608 * qv); tm, qm = stp.mixed(np, th, qv, p); cape, cin, lcl, _ = _lift(tm, qm, p, tv, z)
    cx, cy = stp.right_mover(np, z, u, v); at = lambda a, h: stp._at(np, a, z, h); shr = lambda h: np.hypot(at(u, h) - u[0], at(v, h) - v[0])
    s1, s3 = stp.helicity(np, z, u, v, cx, cy, 1000.0), stp.helicity(np, z, u, v, cx, cy, 3000.0); s6 = shr(6000.0)
    return dict(mlcape=cape, mlcin=np.where(cape > 25, np.clip(-cin, 0, 999), np.nan), lcl=np.minimum(lcl, 6000.0), srh1=s1, srh3=s3, shr1=shr(1000.0), shr6=s6,
                scp=cape / 1000.0 * np.maximum(s3, 0) / 50.0 * np.where(s6 < 10.0, 0.0, np.minimum(s6 / 20.0, 1.0)))


def _levels(p, t, th, qv, rh, u, v, zm):
    """Maps on pressure surfaces; where the ground is higher than the surface, the air at the ground."""
    x = -np.log(p)
    def on(hpa):
        k = np.clip((x < -np.log(hpa * 100.0)).sum(0) - 1, 0, p.shape[0] - 2)[None]; a, b = np.take_along_axis(x, k, 0), np.take_along_axis(x, k + 1, 0); w = np.clip((-np.log(hpa * 100.0) - a) / (b - a), 0, 1)
        return lambda f: ((1 - w) * np.take_along_axis(f, k, 0) + w * np.take_along_axis(f, k + 1, 0))[0]
    u, v = np.broadcast_to(u, p.shape), np.broadcast_to(v, p.shape); a, b, c, d = on(850), on(700), on(500), on(250); tl = lambda tk, q: 2840.0 / (3.5 * np.log(tk) - np.log(np.maximum(q * p / (0.622 + q), 1.0) / 100.0) - 4.805) + 55.0
    the = th * np.exp((3376.0 / tl(t, qv) - 2.54) * qv * (1 + 0.81 * qv))
    cold = t < 273.15; k = np.maximum(np.argmax(cold, 0), 1)[None]; g = lambda f, i: np.take_along_axis(f, i, 0)[0]; w = np.clip((g(t, k - 1) - 273.15) / np.maximum(g(t, k - 1) - g(t, k), 1e-3), 0, 1)
    zf = np.where(cold[0], 0.0, g(zm, k - 1) + w * (g(zm, k) - g(zm, k - 1))); dz = np.maximum(c(zm) - b(zm), 500.0)
    return dict(t850=a(t), the850=a(the), wx850=a(u), wz850=-a(v), rh700=100 * b(rh), thick=c(zm) / 10.0, wx250=d(u), wz250=-d(v), lr75=1000 * (b(t) - c(t)) / dz, frz=zf)


def derive(drv, base, s, north=0.0, heat=None, sun=0.0, inland=0.0, ground=0.0, place=None):
    ZS = np.concatenate([Z, np.arange(15500.0, 21001.0, 500.0)]); z = ZS[:, None, None]
    an = soft_anom(drv.theta_scale * s["theta"])[None]; an = an * shape_theta(ZS)[:, None, None] * near_surface_share(z, inland, an)
    an = an + north * shape_theta(ZS)[:, None, None]
    th = (np.interp(ZS, base["z"], base["theta"])[:, None, None] if place is None else place["column"](ZS)) + an
    rh0 = float(np.mean(base["rh_s"])) if place is None else place["rh"]
    ex = np.ones_like(th)
    for k in range(1, ZS.size):
        ex[k] = ex[k - 1] - 9.81 / 1004.5 * (ZS[k] - ZS[k - 1]) / (0.5 * (th[k] + th[k - 1]))
    zg = np.clip(np.broadcast_to(np.asarray(ground, float), th.shape[1:]), 0.0, 5500.0); za = Z[:, None, None] * np.ones_like(zg); zm = za + zg
    k = np.clip(np.searchsorted(ZS, zm, side="right") - 1, 0, ZS.size - 2); w = (zm - ZS[k]) / (ZS[k + 1] - ZS[k]); at = lambda a: (1 - w) * np.take_along_axis(a, k, 0) + w * np.take_along_axis(a, k + 1, 0)
    th, ex = at(th), at(ex); z = za
    p = 1e5 * ex ** 3.5; t = th * ex
    rh = np.minimum(SC.rh_texture(zm, mixed_rh(air_rh(rh0, s) * rh_shape(z) * SC.dry_layer(zm, env.now["cap"]), z, t, p)), 0.97)
    qv = rh * qsat(t, p); qv = qv / (1.0 + (qv / (1.08 * env.qv_cap())) ** 6) ** (1 / 6)
    if heat is not None:
        t = t + (heat + sun) * np.clip((2300.0 - z) / 1500.0, 0.0, 1.0); th = t / ex; qv = np.minimum(qv, 0.97 * qsat(t, p))
    tv = t * (1 + 0.608 * qv); rho = p / (287.0 * tv)
    cape = parcel.surface_cape(np, th[0], qv[0], p, tv, Z)
    le = np.log(np.maximum(qv[0] * p[0] / (0.622 + qv[0]), 1e-3) / 611.2)
    td = 243.5 * le / (17.67 - le)
    u, v = wind_profile(s, zm, z)
    k10, k15 = 1, int(np.argmin(np.abs(Z - 1500.0)))
    w15 = w_profile(Z[k15], Z[k15], s["w"], s["w_ek"])
    pw = (0.5 * (qv[1:] * rho[1:] + qv[:-1] * rho[:-1]) * np.diff(Z)[:, None, None]).sum(axis=0)
    stir = _stirred(Z[1:]); held = 0.9 * support(s) if "ps" in s else 0.0
    def mixed(a): a = np.broadcast_to(a, tv.shape)[1:]; m = np.tensordot(stir, a, 1); return m + held * (a - m)
    lay = (p[1:], mixed(th), mixed(qv), np.broadcast_to(z[1:], tv[1:].shape), mixed(u), mixed(v)); more = _storms(*lay)
    more.update(_levels(p, t, th, qv, np.minimum(qv / qsat(t, p), 1.0), u, v, zm)); k3 = int(np.argmin(np.abs(Z - 3000.0)))
    return dict(more, rh2=100 * np.minimum(qv[0] / qsat(t[0], p[0]), 1.0), lr3=(t[0] - t[k3]) / 3.0, t2=t[0], td2=td, cape=cape, pw=pw, rain=s["rain"], w15=w15,
                wx=u[k10], wz=-v[k10], cwx=u[k15], cwz=-v[k15],
                stp=_stp(*lay))

