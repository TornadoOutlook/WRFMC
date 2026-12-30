"""Hail at the ground: largest stone (mm) and fall rate (mm/h of water). The largest stone is the one whose
fall speed matches the strongest updraft nearby; stones then melt on their way down through the warm layer."""
D_MAX = 120.0          # mm, the largest stones there are
MELT_MM_PER_KM = 2.5
VT_FLUX = 8.0
HAIL_SHARE = 0.4
COLD_W = 15.0          # m/s, updraft needed for hail over freezing ground
MIN_MM = 5.0


def _neigh_max(xp, a):
    m = a.copy()
    for dj in (-1, 0, 1):
        for di in (-1, 0, 1):
            if dj or di:
                m = xp.maximum(m, xp.roll(xp.roll(a, dj, 0), di, 1))
    return m


def ground_hail(xp, wc, t, qg, rho, zh, zsfc):
    """wc, t, qg, rho, zh: (nz, ny, nx) at mass levels (w at the centres, K, kg/kg, kg/m3, m above sea); zsfc: (ny,
    nx) ground height. Returns (dmm, rate), 0 where there is no hail."""
    nz = t.shape[0]
    wmax = _neigh_max(xp, xp.maximum(wc, 0).max(axis=0))
    d_aloft = xp.minimum(10.0 * (wmax / 9.0) ** 1.25, D_MAX)
    # the freezing level: the top of the warm layer from the ground up
    nwarm = xp.cumprod(t >= 273.15, axis=0).sum(axis=0)
    k0 = xp.clip(nwarm, 0, nz - 1)[None]
    zfrz = xp.where(nwarm > 0, xp.take_along_axis(zh, k0, 0)[0] - zsfc, 0.0)
    d_aloft = xp.where((t[0] < 274.15) & (wmax < COLD_W), 0.0, d_aloft)
    d = d_aloft - MELT_MM_PER_KM * xp.maximum(zfrz, 0) / 1000.0
    # ice falling through the freezing level (just above it), mm/h of water
    k1 = xp.clip(nwarm, 0, nz - 1)[None]
    flux = (xp.take_along_axis(rho, k1, 0)[0] * xp.maximum(xp.take_along_axis(qg, k1, 0)[0], 0)
            * VT_FLUX * 3600.0 * HAIL_SHARE)
    survive = xp.clip(d / xp.maximum(d_aloft, 1e-3), 0, 1) ** 3
    rate = xp.minimum(flux * survive, 300.0)
    ok = (d >= MIN_MM) & (rate > 0.05)
    return xp.where(ok, d, 0.0).astype(xp.float32), xp.where(ok, rate, 0.0).astype(xp.float32)


if __name__ == "__main__":
    import numpy as np
    nz, ny, nx = 40, 5, 5
    zh = np.linspace(50, 15000, nz)[:, None, None] * np.ones((1, ny, nx))
    zs = np.zeros((ny, nx))
    rho = 1.2 * np.exp(-zh / 8500)
    for tsfc, wpk, qgm, name in ((300, 45, 4e-3, "supercell, warm"), (290, 30, 3e-3, "supercell, cool"),
                                 (295, 12, 2e-3, "ordinary storm"), (285, 6, 1e-3, "showers"),
                                 (272, 20, 2e-3, "cold, freezing at ground")):
        t = tsfc - 0.0065 * zh
        w = np.zeros_like(zh); w[:, 2, 2] = wpk * np.exp(-((zh[:, 2, 2] - 6000) / 3000) ** 2)
        qg = np.zeros_like(zh); qg[:, 2, 2] = qgm
        d, r = ground_hail(np, w, t, qg, rho, zh, zs)
        print(f"{name:26s} w {wpk:3d} m/s  freezing {(tsfc-273.15)/6.5:4.1f} km  ->  {d[2,2]:5.1f} mm  {r[2,2]:6.1f} mm/h"
              f"  (neighbour {d[2,3]:.1f} mm, far {d[0,0]:.1f})")
