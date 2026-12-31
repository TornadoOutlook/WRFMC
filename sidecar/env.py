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
            quality=(-1.0, -1.0, 4.0),     # see QUALITY; -1: what the graphics card has room for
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


QUALITY = {0: "Full", 1: "Balanced", 2: "Light", 3: "Compact", 4: "Small"}
GRIDS = {0: (352, 360, 60), 1: (160, 150, 40), 2: (128, 120, 40), 3: (144, 144, 40), 4: (112, 114, 40)}
LIGHT = dict(dx=1200.0, dts=(12.0, 9.0, 6.0), cadence=36.0)
COMPACT = dict(dx=900.0, dts=(6.0, 5.0, 4.0), cadence=30.0)
STEPS = {2: LIGHT, 3: COMPACT, 4: COMPACT}
FINEST_FIRST = (0, 1, 3, 4, 2)
AUTO = ((20.0, 0), (9.5, 1), (7.5, 3), (0.0, 4))        # GB of graphics memory a card has, the quality it starts with
AUTO_SLOW = ((14.5, 0),) + AUTO[1:]                     # the same at the speed of real life, where a 16 GB card holds Full


def grid(e, q):
    """Outer cells, inner cells and levels of parsed settings in quality q."""
    o, i, nz = GRIDS[q]
    if q == 2:
        return o, min(max(int(e["inner"] / 2) // 15 * 15, 90), i), nz
    if q > 2:
        return o, i, nz
    o = min(int(e["outer"]), o)
    return o, min(int(e["inner"]), i, 3 * (o - INNER_ROOM) // 15 * 15), nz


def need_gb(e, q):
    """Graphics memory a quality takes at its highest, with the programs and CUDA itself (a line through measured runs
    of 1 to 15 million cells)."""
    o, i, nz = grid(e, q)
    return 1.2 + 0.87e-6 * (o * o + i * i) * nz


def share_gb(total):
    """What the weather may take of a card with total GB, so that the game keeps the rest. (Full takes up to 2.5 GB more
    after a teleport than need_gb says.)"""
    return float(np.interp(total, (6.0, 8.0, 10.0, 12.0, 16.0, 24.0, 32.0), (2.3, 3.8, 5.0, 6.5, 11.5, 15.0, 20.0)))


def least_gb(e):
    """Graphics memory that has to be free for the smallest quality to run at all."""
    return min(need_gb(e, n) for n in QUALITY) + 0.6


def choose(e, total, free, without=(), realtime=False):
    """The quality to run on a card with total GB, free GB of them free; the graphics memory it may take (GB); and why.
    without: the qualities that turned out too much for the card."""
    q = int(e["quality"]); share = share_gb(total)
    if q >= 0 and q not in without and need_gb(e, q) <= free - 0.3:
        return q, min(max(share, 1.25 * need_gb(e, q)), free - 0.3), ""
    first = FINEST_FIRST.index(next(k for gb, k in (AUTO_SLOW if realtime else AUTO) if total >= gb))
    left = FINEST_FIRST[max(first, FINEST_FIRST.index(q) if q >= 0 else 0):]
    left = [n for n in left if n not in without] or left[-1:]
    room = min(share, free - 0.7)
    k = next((n for n in left if need_gb(e, n) <= room), min(left, key=lambda n: need_gb(e, n)))
    if q < 0:
        return k, room, f"the card has {np.ceil(total - 0.05):.0f} GB, {free:.1f} GB of them free"
    return k, room, f"{QUALITY[q]} needs about {need_gb(e, q):.1f} GB of graphics memory, the card has room for {free - 0.3:.1f} GB"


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
