"""Wind gusts and a 0-1 gustiness index for (nz, ny, nx) columns, on numpy or cupy arrays. Gusts are eddies
that bring faster air down to the ground: levels inside the mixed layer count fully, levels above it only
where shear keeps the turbulence alive. Storms of 40 dBZ and more mix the lowest 3 km."""
GRAV = 9.81
GF_LAND, GF_SEA = 1.4, 1.2
MIX_DTH = 1.5
RI_ON, RI_OFF = 0.25, 0.5
SHEAR_MAX = 0.6
TRANSFER = ((0.0, 0.95), (500.0, 0.9), (1000.0, 0.8), (2000.0, 0.6), (3000.0, 0.4))
TOP_M = 3000.0
RATIO0, RATIO_SCALE = 1.25, 0.8
BURST, BURST_EXCESS = 0.15, 10.0
WEAK_KT = (12.0, 25.0)
STORM_DBZ = 40.0


def estimate(xp, v10, theta_s, z, v, th, land, refl=None):
    """v10, theta_s, land: (ny, nx); z (m above ground), v (speed), th (theta): (nz, ny, nx) bottom-up model
    levels."""
    v10 = xp.nan_to_num(v10)
    zz = xp.asarray([a for a, _ in TRANSFER], dtype=xp.float32)
    ff = xp.asarray([b for _, b in TRANSFER], dtype=xp.float32)
    hmix = xp.full(v10.shape, TOP_M, dtype=xp.float32)
    found = xp.zeros(v10.shape, bool)
    z_prev = xp.zeros(v10.shape, xp.float32); d_prev = xp.full(v10.shape, -MIX_DTH, xp.float32)
    gf = xp.where(land, GF_LAND, GF_SEA)
    mech = v10.copy(); burst = xp.zeros_like(v10); full = xp.zeros_like(v10)
    nk = z.shape[0]
    for k in range(nk):
        ok = (z[k] > 0) & (z[k] <= TOP_M) & xp.isfinite(v[k]) & xp.isfinite(th[k])
        d = th[k] - theta_s - MIX_DTH
        hit = ok & ~found & (d > 0)
        frac = xp.clip(-d_prev / xp.maximum(d - d_prev, 1e-6), 0, 1)
        hmix = xp.where(hit, z_prev + frac * (z[k] - z_prev), hmix)
        found |= hit
        upd = ok & ~found
        z_prev = xp.where(upd, z[k], z_prev); d_prev = xp.where(upd, d, d_prev)
        excess = xp.where(ok, xp.maximum(v[k] - v10, 0.0), 0.0)
        dth = xp.where(ok, th[k] - theta_s, 0.0)
        ri = GRAV / xp.maximum(theta_s, 200.0) * dth * xp.where(ok, z[k], 0.0) / xp.maximum(excess, 0.5) ** 2
        shear_c = SHEAR_MAX * xp.clip((RI_OFF - ri) / (RI_OFF - RI_ON), 0, 1)
        inside = ok & (z[k] <= hmix)
        c = xp.where(inside, 1.0, xp.where(ok, shear_c, 0.0))
        tr = xp.interp(xp.where(ok, z[k], TOP_M).ravel(), zz, ff).reshape(v10.shape)
        mech = xp.maximum(mech, v10 + c * tr * excess)
        full = xp.maximum(full, tr * excess)
        pulsed = ok & ~inside & (shear_c > 0) & (excess > BURST_EXCESS)
        burst = xp.maximum(burst, xp.where(pulsed, shear_c / SHEAR_MAX * xp.clip(excess / (2 * BURST_EXCESS), 0, 1), 0.0))
    gust = xp.maximum(v10 * gf, mech)
    if refl is not None:
        storm = xp.nan_to_num(refl) >= STORM_DBZ
        gust = xp.where(storm, xp.maximum(gust, (v10 + full) * gf / GF_LAND), gust)
    ratio = gust / xp.maximum(v10, 2.0)
    idx = 1.0 - xp.exp(-xp.maximum(ratio - RATIO0, 0.0) / RATIO_SCALE) + BURST * burst
    kt = gust * 1.943844
    idx = xp.clip(idx, 0, 1) * xp.clip((kt - WEAK_KT[0]) / (WEAK_KT[1] - WEAK_KT[0]), 0, 1)
    return gust, idx
