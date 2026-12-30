"""Koeppen-Geiger climate zones of an ArWen world (rules and numbers 1-30 of Beck et al. 2018). Temperatures
come from the world's climate; how the yearly rain spreads over the months is set by where a place lies."""
from datetime import datetime

import numpy as np

import place

NAMES = ("Af Am Aw BWh BWk BSh BSk Csa Csb Csc Cwa Cwb Cwc Cfa Cfb Cfc Dsa Dsb Dsc Dsd Dwa Dwb Dwc Dwd Dfa Dfb Dfc Dfd ET EF").split()
MID = [datetime(2026, m, 15) for m in range(1, 13)]


def rain_year(l, x, y):
    """mm a year, Steer.rainYear."""
    wet = 700 + 500 * np.clip((-np.asarray(y) - 100e3) / 1000e3, -0.5, 1)
    return np.maximum(90, wet * (1 - 0.95 * np.minimum(1, l.at(l.dry, x, y))) + 450 * l.at(l.ridge, x, y))


def sea_wind(l):
    if getattr(l, "_seaw", None) is None:
        n = l.n; km = l.dx / 1000; land = np.clip(l.lnd, 0, 1); hp = np.maximum(l.elev, 0.0)
        keep = np.exp(-km * land * (1 / 500 + (hp / 1800) ** 2 / 150)); gain = 1 - np.exp(-km * (1 - land) / 300); q = np.zeros(n); o = np.zeros((n, n))
        for i in range(2 * n): j = i % n; q = (q + (1 - q) * gain[:, j]) * keep[:, j]; o[:, j] = q
        l._seaw = o
    return l._seaw


def rain_months(l, lat, x, y):
    """(12, ...) share of the year's rain in each month."""
    p = place.latitude(lat + np.asarray(y, float) / 111.2e3)
    w = l.at(sea_wind(l), x, y); inner = l.at(l.inner, x, y); ramp = lambda a, b: np.clip((p - a) / (b - a), 0, 1)
    trop = 1 - ramp(20, 28); summer = trop * (0.15 + 0.75 * ramp(4, 13)) + (1 - trop) * (0.12 + 0.45 * inner)
    dry = np.exp(-0.5 * ((p - 36.5) / 5.5) ** 2) * np.clip((w - 0.25) / 0.35, 0, 1)
    a = summer * (1 - np.clip(1.3 * w, 0, 1) * (1 - trop)) * (1 - dry) - 0.88 * dry
    c = np.cos(2 * np.pi * (np.arange(12) - 6.3) / 12).reshape((12,) + (1,) * np.ndim(p))
    return (1 + a * c) / 12


def classify(t, r):
    """Zone 1-30 from monthly means (C) and rain (mm), (12, ...)."""
    hot, cold, mat, yr = t.max(0), t.min(0), t.mean(0), np.maximum(r.sum(0), 1.0); s, w = r[3:9], np.concatenate([r[:3], r[9:]])
    ps = s.sum(0) / yr; th = 2 * mat + np.where(ps > 0.7, 28, np.where(ps < 0.3, 0, 14)); dry = r.min(0); mon10 = (t > 10).sum(0)
    B = yr < 10 * th; BW = yr < 5 * th; A = ~B & (cold >= 18); E = ~B & ~A & (hot <= 10); C = ~B & ~A & ~E & (cold > 0); D = ~B & ~A & ~E & (cold <= 0)
    ds = (s.min(0) < 40) & (s.min(0) < w.max(0) / 3); dw = w.min(0) < s.max(0) / 10
    both = ds & dw; ds &= ~(both & (ps > 0.5)); dw &= ~(both & (ps <= 0.5))
    z = np.zeros(hot.shape, np.uint8); z[A] = 3; z[A & (dry >= 100 - yr / 25)] = 2; z[A & (dry >= 60)] = 1
    z[B] = np.where(BW, 4, 6)[B] + (mat < 18)[B]
    a, b = hot >= 22, mon10 >= 4; k = np.where(a, 0, np.where(b, 1, 2)); z[C] = (np.where(ds, 8, np.where(dw, 11, 14)) + k)[C]
    k = np.where(a, 0, np.where(b, 1, np.where(cold < -38, 3, 2))); z[D] = (np.where(ds, 17, np.where(dw, 21, 25)) + k)[D]
    z[E] = np.where(hot > 0, 29, 30)[E]
    return z


def months(l, lat, x, y):
    """Monthly departures from the year's mean at land places (K)."""
    f = l.at(l.lnd, x, y); return np.stack([f * l.season(x, y, d) + (1 - f) * l.season(x, y, d, sea=True) for d in MID])


def chart(l, lat, x, y, e):
    """Zones on a wide map; x east, y north, e height of the land (m). 0: sea."""
    x, y = np.asarray(x, float), np.asarray(y, float); mean = place.sea_level_t(l, lat, x, y) - 6.0e-3 * np.maximum(e, 0.0)
    return np.where(e > 0, classify(mean + months(l, lat, x, y), rain_months(l, lat, x, y) * rain_year(l, x, y)), 0).astype(np.uint8)


def local(l, lat, meta, h, tsl, lapse, rain=None):
    """The same on the domain's own ground: h (rows south) as sent for the elevation map, water negative; tsl (K) and
    lapse (K/m) of the game's terrain on the root's cells (rows north); rain: the terrain's own mm a year, as h."""
    n, d, c = int(meta["n"]), float(meta["dx"]), 25; g = np.linspace(0, n - 1, c); X, Y = np.meshgrid(meta["x0"] + (g + 0.5) * d, -(meta["z0"] + (g + 0.5) * d))
    def up(a, m):
        q = np.linspace(0, a.shape[0] - 1, m); i = np.minimum(q.astype(int), a.shape[0] - 2); f = (q - i).astype(np.float32); a = a.astype(np.float32)
        b = a[i] * (1 - f[:, None]) + a[i + 1] * f[:, None]; return b[:, i] * (1 - f) + b[:, i + 1] * f
    mean = up(tsl[::-1] - 273.15, n) + up(lapse[::-1], n) * np.maximum(h, 0.0)
    t = np.stack([mean + up(m, n) for m in months(l, lat, X, Y)]); mm = up(rain_year(l, X, Y), n) if rain is None or rain.shape != h.shape else np.maximum(rain.astype(np.float32), 1.0); r = np.stack([up(m, n) * mm for m in rain_months(l, lat, X, Y)])
    return np.where(h > 0, classify(t, r), 0).astype(np.uint8)
