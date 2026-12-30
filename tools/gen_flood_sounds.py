"""Three loops of flood water: flood_stream (shallow water close by), flood_torrent (wild water) and
flood_rumble (a flood from afar). Usage: gen_flood_sounds.py OUTDIR"""
import os, sys
import numpy as np
from scipy.signal import lfilter
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_wind_sounds as W
from gen_wind_sounds import SR, LEN, XF, smooth_noise, bp, lp, hp
rng = W.rng = np.random.default_rng(23)


def unit(x): return x / (np.std(x) + 1e-12)
def soft(a, ka, b, kb): x = unit(unit(a) * ka + unit(b) * kb); return np.tanh(x / 2.5) * 2.5
def noise(n): return rng.standard_normal(n)
def brown(n): return lfilter([1.0], [1.0, -0.985], noise(n))


def bubbles(n, rate, lo, hi, big):
    """Air bubbles closing under water: short rising tones, the small ones many and high, the big ones few and low."""
    out = np.zeros(n)
    dens = np.clip(smooth_noise(n, 1.2, 0, 1), 0, 1) * 1.6 + 0.2
    for i in np.flatnonzero(rng.random(n) < rate * dens / SR):
        f = lo * (hi / lo) ** (rng.random() ** big); dur = min(0.12, 14 / f + 0.008); m = int(dur * SR); j = min(n, i + m)
        t = np.arange(m) / SR; rise = rng.uniform(0.05, 0.35)
        s = np.sin(2 * np.pi * f * (t + rise * t * t / (2 * dur))) * np.exp(-t * 4.5 / dur) * np.minimum(1, t / 0.0015)
        out[i:j] += (s * (lo / f) ** 0.45 * rng.lognormal(0, 0.3))[:j - i]
    return out


def splashes(n):
    """Little plops and laps of water without a pitch."""
    out = np.zeros(n)
    for i in np.flatnonzero(rng.random(n) < 60 / SR):
        m = int(rng.uniform(0.02, 0.09) * SR); j = min(n, i + m); t = np.arange(m) / m; c = rng.uniform(350, 1400)
        out[i:j] += (unit(bp(noise(m), c / 1.6, c * 2.2, 1)) * np.minimum(1, t / 0.15) * (1 - t) ** 2 * rng.lognormal(0, 0.5))[:j - i]
    return out


def wash(n, bands, depth, rate):
    x = np.zeros(n)
    for lo, hi, g in bands: x += unit(bp(noise(n), lo, hi, 1)) * g * (1 - depth + 2 * depth * smooth_noise(n, rng.uniform(0.6, 1.5) * rate, 0, 1))
    return x


def stream(n):
    return soft(wash(n, ((250, 600, .5), (600, 1400, .55), (1400, 3200, .4), (3200, 7000, .2)), 0.35, 2.5), 1.0, unit(bubbles(n, 160, 300, 1500, 1.0)) + 1.2 * unit(splashes(n)), 0.28)


def torrent(n):
    x = unit(lp(brown(n), 260, 2)) * 0.6 + wash(n, ((120, 350, .8), (350, 900, .8), (900, 2200, .5), (2200, 5000, .25), (5000, 10000, .1)), 0.3, 3)
    slap = np.zeros(n)
    for i in np.flatnonzero(rng.random(n) < 2.2 / SR):
        m = int(rng.uniform(0.25, 0.8) * SR); j = min(n, i + m); t = np.arange(m) / m; c = rng.uniform(300, 1100)
        slap[i:j] += (unit(bp(noise(m), c / 2, min(c * 4, 9000), 1)) * np.minimum(1, t / 0.12) * (1 - t) ** 2 * rng.uniform(0.4, 1.2))[:j - i]
    return unit(x) + 0.6 * slap + unit(bubbles(n, 40, 160, 900, 1.2)) * 0.1


def rumble(n):
    x = unit(hp(lp(brown(n), 150, 2), 32, 2)) * (0.75 + 0.5 * smooth_noise(n, 0.4, 0, 1)) + 0.4 * unit(bp(noise(n), 120, 420, 1)) * (0.7 + 0.6 * smooth_noise(n, 1.0, 0, 1))
    k = np.zeros(n); tt = 0.2
    while tt < n / SR - 1:
        for _ in range(rng.integers(1, 6)):
            i = int(tt * SR); m = int(0.22 * SR); t = np.arange(m) / SR; j = min(n, i + m); f = rng.uniform(55, 130)
            k[i:j] += ((np.sin(2 * np.pi * f * t) + 0.5 * np.sin(2 * np.pi * f * 2.3 * t)) * np.exp(-t * rng.uniform(18, 35)) * np.minimum(1, t / 0.004) * rng.uniform(0.4, 1.3))[:max(0, j - i)]
            tt += rng.uniform(0.07, 0.3)
        tt += rng.exponential(0.9)
    return x + 1.1 * lp(k, 420, 2)


if __name__ == "__main__":
    W.OUT = sys.argv[1]; os.makedirs(W.OUT, exist_ok=True)
    for f in (stream, torrent, rumble): W.write("flood_" + f.__name__, f(int((LEN + XF) * SR) + 2 * SR)[2 * SR:])
