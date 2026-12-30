"""Column shape of the world atmosphere, fitted to 2023 radiosonde soundings from five US stations (KOUN,
KDDC, KILX, KTOP, KFWD)."""
import numpy as np

G, CP = 9.80665, 1004.5
Z_TROP = 11300.0                # m; module state, set per build
T_TROP = 213.0


def trop_for(t_sl):
    """Tropopause height (m) and temperature (K) for sea-level temperature t_sl (K), from the radiosonde fit."""
    c = t_sl - 273.15
    z = float(np.clip(10900.0 + 150.0 * (c - 10.0), 9000.0, 14300.0))
    t = float(np.clip(-52.0 - 0.45 * (c - 5.0), -68.0, -48.0)) + 273.15
    return z, t


def set_column(t_sl):
    global Z_TROP, T_TROP
    Z_TROP, T_TROP = trop_for(t_sl)
    return Z_TROP, T_TROP


def warp_jet(z):
    z = np.asarray(z, dtype=float)
    pk = max(Z_TROP - 800.0, 8500.0)
    up = 7500.0 + (z - 7500.0) * 3000.0 / (pk - 7500.0)
    return np.where(z > 7500.0, up, z)


def upper_troposphere(z, theta, exner):
    """Replace the column above 8 km by a straight temperature lapse to (Z_TROP, T_TROP) and a 1.5 K/km warming
    stratosphere (kink smoothed over ~200 m). Returns theta, exner."""
    k8 = int(np.searchsorted(z, 8000.0))
    t = theta * exner
    t8 = t[k8]; z8 = z[k8]
    lap = float(np.clip((t8 - T_TROP) / max(Z_TROP - z8, 500.0), 4.5e-3, 8.5e-3))
    s, w = 1.5e-3, 200.0
    d = (z - Z_TROP) / w
    sp = np.where(d > 30, d, np.log1p(np.exp(np.minimum(d, 30))))
    tn = t8 - lap * (z - z8) + (lap + s) * w * (sp - np.log1p(np.exp(-(Z_TROP - z8) / w)))
    ex = exner.copy()
    for k in range(k8 + 1, z.size):
        ex[k] = ex[k - 1] * np.exp(-G / CP * (z[k] - z[k - 1]) / (0.5 * (tn[k] + tn[k - 1])))
    th = theta.copy()
    th[k8:] = tn[k8:] / ex[k8:]
    return th, ex


MID_PERIOD = 36 * 3600.0


EML = None


def mid_lapse(seed, t_s, t_sl):
    k = int(np.floor(t_s / MID_PERIOD)); f = t_s / MID_PERIOD - k
    a, b = (float(np.random.default_rng([seed & 0xFFFFFFFF, q & 0xFFFFFFFF, 0x1A95E]).standard_normal()) for q in (k, k + 1))
    x = a * np.cos(0.5 * np.pi * f) + b * np.sin(0.5 * np.pi * f)
    return 1e-3 * float(np.clip(6.4 + 0.05 * np.clip(t_sl - 288.0, -5.0, 15.0) + (0.9 * x if EML is None else 0.45 * x + EML), 4.9, 8.4))


def cap_ramp(z, cap):
    """Theta added by the capping inversion: 3 K x cap over 1.15-1.40 km (thin enough for T to rise through it)."""
    return 3.0 * cap * np.clip((np.asarray(z) - 1150.0) / 250.0, 0.0, 1.0)


def dry_layer(z_msl, cap):
    """RH multiplier: a dry layer just above the cap (elevated mixed-layer air), depth ~1.5 km, stronger with the
    cap."""
    d = min(0.3 * max(cap, 0.0), 0.45)
    return 1.0 - d * np.exp(-((np.asarray(z_msl, dtype=float) - 2100.0) / 700.0) ** 2)


# Texture
TEX_DZ = 25.0
TEX_Z = np.arange(0.0, 20000.0 + TEX_DZ, TEX_DZ)
TEX_PERIOD = 12 * 3600.0
TEX = None
_TEX_CACHE = {}


def _smooth(a, sig_m):
    from scipy.ndimage import gaussian_filter1d
    return gaussian_filter1d(a, sig_m / TEX_DZ, mode="nearest")


def _tex_set(seed, k):
    rng = np.random.default_rng([seed & 0xFFFFFFFF, k & 0xFFFFFFFF, 0x7E7])
    z = TEX_Z; n = z.size
    ztop = max(Z_TROP - 400.0, 6000.0)
    dth = np.zeros(n); lrh = np.zeros(n)
    for _ in range(int(rng.integers(1, 9))):
        zb = rng.uniform(2000.0, ztop - 300.0); d = rng.uniform(100.0, 350.0); L = rng.uniform(1200.0, 2000.0)
        S = (6.5e-3 + rng.uniform(-1.0e-3, 3.0e-3)) * d / 0.82          # theta step, K (exner ~0.82 mid-troposphere)
        box = ((z >= zb) & (z < zb + d)).astype(float)
        ramp = ((z >= zb + d) & (z < zb + d + L)).astype(float)
        dth += S / d * _smooth(box, 30.0) - S / L * ramp
        # moist under the layer, dry above it (the layer caps the moisture)
        lrh += 0.35 * _smooth(((z > zb - 400.0) & (z < zb)).astype(float), 40.0)
        lrh -= 0.6 * _smooth(((z >= zb + d) & (z < zb + d + rng.uniform(300.0, 900.0))).astype(float), 40.0)
    dth += _smooth(rng.standard_normal(n), 120.0) * 1.0e-3 / 0.12
    # moist and dry slabs with sharp edges
    edges = np.cumsum(rng.exponential(750.0, 60)); vals = rng.normal(0.0, 0.5, 61)
    lrh += _smooth(vals[np.searchsorted(edges, z)], 50.0)
    # wind wiggles, ~600 m
    w = lambda: _smooth(rng.standard_normal(n), 340.0)
    du, dv = w(), w()
    sel = (z > 1000.0) & (z < 10000.0)
    r = np.sqrt(np.mean(du[sel] ** 2 + dv[sel] ** 2) / 2.0)
    du *= 2.1 / r; dv *= 2.1 / r
    return dict(dth=dth, lrh=lrh, du=du, dv=dv)


def set_texture(seed, t_s=0.0):
    """Texture for world seed at model time t_s (s). Call after set_column."""
    global TEX
    k = int(np.floor(t_s / TEX_PERIOD)); f = t_s / TEX_PERIOD - k
    sets = []
    for kk in (k, k + 1):
        key = (seed, kk, round(Z_TROP))
        if key not in _TEX_CACHE:
            if len(_TEX_CACHE) > 8:
                _TEX_CACHE.clear()
            _TEX_CACHE[key] = _tex_set(seed, kk)
        sets.append(_TEX_CACHE[key])
    a, b = np.cos(0.5 * np.pi * f), np.sin(0.5 * np.pi * f)
    TEX = {n: a * sets[0][n] + b * sets[1][n] for n in sets[0]}
    return TEX


def _fade(z, z0, z1):
    return np.clip((np.asarray(z, dtype=float) - z0) / (z1 - z0), 0.0, 1.0)


def theta_texture(z, theta):
    """Integrates the perturbed lapse from the ground up (column above the layers unchanged apart from what the
    stability floor removes)."""
    if TEX is None:
        return theta
    z = np.asarray(z, dtype=float)
    zc = 0.5 * (z[1:] + z[:-1]); dz = np.diff(z)
    g0 = np.diff(theta) / dz
    # perturbation averaged over each model layer (the grid is coarser than the texture)
    cum = np.concatenate([[0.0], np.cumsum(TEX["dth"]) * TEX_DZ])
    zz = np.concatenate([[TEX_Z[0] - TEX_DZ / 2], TEX_Z + TEX_DZ / 2])
    gp = (np.interp(z[1:], zz, cum) - np.interp(z[:-1], zz, cum)) / dz
    gp *= _fade(zc, 1500.0, 2000.0) * (1.0 - _fade(zc, Z_TROP - 200.0, Z_TROP + 200.0))
    g = np.where(zc > 1500.0, np.maximum(g0 + gp, np.minimum(g0, 1.0e-3)), g0)
    d = np.interp(TEX_Z, z, np.concatenate([[0.0], np.cumsum(g * dz)]) - (theta - theta[0]))
    return theta + np.interp(z, TEX_Z, d - _smooth(d, 600.0)) * _fade(z, 1200.0, 2000.0)


def rh_texture(z_msl, rh, cap=0.9):
    """RH with the moist/dry slabs (log multiplier) applied above ~1 km."""
    if TEX is None:
        return rh
    m = np.interp(z_msl, TEX_Z, TEX["lrh"]) * _fade(z_msl, 800.0, 1800.0)
    out = rh * np.exp(m)
    return np.where(m > 0, np.minimum(out, np.maximum(rh, cap)), out)


def wind_texture(z_msl):
    """(du, dv) wiggles at z_msl, faded in over 0.3-1.5 km."""
    if TEX is None:
        return 0.0, 0.0
    f = _fade(z_msl, 300.0, 1500.0)
    return np.interp(z_msl, TEX_Z, TEX["du"]) * f, np.interp(z_msl, TEX_Z, TEX["dv"]) * f


def column(z, t_mean, seed, t_s, cap, steeper):
    """The world's own column over sea-level temperature t_mean (K) at heights z: theta, exner. cap, steeper: the
    player's lid and lapse settings (env.py). Sets the tropopause and the texture."""
    lr = mid_lapse(seed, t_s, t_mean); hi = 3.4e-3 + 0.6e-4 * min(max(t_mean - 283.0, 0.0), 20.0)
    lapse = (9.76e-3 - lr) / 0.86
    steep = min(steeper * 1e-3, max(lapse - 1.4e-3, 0.0))
    theta = (t_mean + np.clip(z - 1400.0, 0, 4600.0) * lapse + np.clip(z - 6000.0, 0, 5000.0) * hi
             - np.clip(z - 1400.0, 0, 6600.0) * steep
             + cap_ramp(z, cap * min(max(1.0 + 0.4 * (lr * 1e3 - 6.0), 0.4), 1.8)))
    exner = np.empty_like(z); exner[0] = 1.0
    for k in range(1, z.size):
        exner[k] = exner[k - 1] - 9.81 / 1004.5 * (z[k] - z[k - 1]) / (0.5 * (theta[k] + theta[k - 1]))
    set_column(t_mean)
    theta, exner = upper_troposphere(z, theta, exner)
    set_texture(seed, t_s)
    theta = theta_texture(z, theta)
    for k in range(1, z.size):
        exner[k] = exner[k - 1] - 9.81 / 1004.5 * (z[k] - z[k - 1]) / (0.5 * (theta[k] + theta[k - 1]))
    return theta, exner
