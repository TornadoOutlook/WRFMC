"""The player's changes to the large-scale environment (Climate and Model tabs of the mod's settings). Neutral
values change nothing; the wind limit always applies."""
import math

import numpy as np

# key: (neutral, lowest, highest)
KEYS = dict(temp=(0.0, -15.0, 15.0),       # K, surface, sea and air column
            dew=(0.0, -8.0, 8.0),          # K of surface dew point (as humidity; saturation limits it)
            lapse=(0.0, -2.0, 2.5),        # K/km steeper, 1.4-8 km
            cap=(1.0, 0.0, 2.5),           # x the lid at 1.0-1.4 km
            wind=(1.0, 0.0, 2.5),          # x the wind up to 1 km
            jet=(1.0, 0.0, 2.5),           # x the wind from 6 km up
            lat=(45.0, 30.0, 65.0),
            land=(0.0, 0.0, 1.0),
            outer=(256.0, 160.0, 352.0),
            quality=(0.0, 0.0, 2.0),
            inner=(255.0, 150.0, 360.0))
SIZE_KEYS = ("outer", "inner", "quality", "land")
INNER_ROOM = 2 * 20 + 32
V_ON, V_MAX = 55.0, 75.0
NEUTRAL = {k: v[0] for k, v in KEYS.items()}
now = dict(NEUTRAL)


def parse(d):
    """Clamped settings from a HELLO/CONFIG "env" object; missing or broken entries are neutral."""
    out = dict(NEUTRAL)
    for k, (_, lo, hi) in KEYS.items():
        try:
            v = float(d[k])
        except (KeyError, TypeError, ValueError):
            continue
        if math.isfinite(v):
            out[k] = min(max(v, lo), hi)
            if k in ("lat", "quality", "land"):
                out[k] = float(round(out[k]))
    out["outer"] = float(int(round(out["outer"] / 16.0)) * 16)
    out["inner"] = float(min(int(round(out["inner"] / 15.0)) * 15, int(3 * (out["outer"] - INNER_ROOM)) // 15 * 15))
    return out


GRIDS = {0: (352, 360, 60), 1: (160, 150, 40), 2: (128, 120, 40)}
LIGHT = dict(dx=1200.0, dts=(12.0, 9.0, 6.0), cadence=36.0)


def grid(e):
    """Outer cells, inner cells and levels of parsed settings."""
    o, i, nz = GRIDS[int(e["quality"])]
    if e["quality"] == 2:
        return o, min(max(int(e["inner"] / 2) // 15 * 15, 90), i), nz
    o = min(int(e["outer"]), o)
    return o, min(int(e["inner"]), i, 3 * (o - INNER_ROOM) // 15 * 15), nz


def same_but_size(a, b):
    """True when two parsed settings differ in nothing but the grid sizes."""
    return all(a[k] == b[k] for k in KEYS if k not in SIZE_KEYS)


def outer_params(lat, belts=False):
    r = math.radians(lat); r45 = math.radians(45.0)
    f0 = 1.0e-4 * math.sin(r) / math.sin(r45)
    du = float(np.interp(lat, [30.0, 37.0, 45.0, 55.0, 65.0], [20.0, 17.0, 16.0, 14.0, 12.5]))
    if belts:
        return dict(f0=f0, beta=1.6e-11, lam=4.3e5, U1=26.0, U2=10.0, drag_days=0.6, rad_days=4.0, moist=0.56)
    return dict(f0=f0, beta=1.6e-11 * math.cos(r) / math.cos(r45), lam=5.0e5 * math.sqrt(1.0e-4 / f0), U1=10.0 + du, U2=10.0)


def wind_factor(z):
    return now["wind"] + (now["jet"] - now["wind"]) * np.clip((np.asarray(z) - 1000.0) / 5000.0, 0.0, 1.0)


def limit(u, v):
    """Soft limit on the large-scale wind. The outer model has no upper bound (89-149 m/s at 11 km in saved worlds),
    and the local grids (10 s step per km of cell) go unstable when |u|+|v| nears 140 m/s."""
    sp = np.hypot(u, v); r = V_MAX - V_ON
    f = np.where(sp > V_ON, (V_ON + r * np.tanh((sp - V_ON) / r)) / np.maximum(sp, 1e-6), 1.0)
    return u * f, v * f


def wind(u, v, z):
    """Boosted and limited wind at height z above ground."""
    if now["wind"] != 1.0 or now["jet"] != 1.0:
        f = wind_factor(z); u, v = u * f, v * f
    return limit(u, v)


def humidity():
    return math.exp(0.062 * now["dew"])


def qv_cap():
    return 0.018 * min(max(math.exp(0.062 * (max(now["dew"], 0.0) + max(now["temp"], 0.0))), 1.0), 1.5)
