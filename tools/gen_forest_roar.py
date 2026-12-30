"""The roar of strong wind in a forest some distance away, in three styles. Usage: gen_forest_roar.py
OUTDIR"""
import os, sys
import numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_wind_sounds as W
from gen_wind_sounds import SR, LEN, XF, smooth_noise, bp, lp, hp, svf

rng = W.rng = np.random.default_rng(11)


def _trees(n, G, count, c_lo, c_hi, spread):
    """Many canopies, each its own band of leaf hiss, reached by the shared gust G with its own delay."""
    out = np.zeros(n)
    for _ in range(count):
        d = int(rng.uniform(0, spread) * SR)
        g = np.roll(G, d) * (0.75 + 0.5 * smooth_noise(n, 0.12))
        c = rng.uniform(c_lo, c_hi)
        src = bp(rng.standard_normal(n), c / 1.8, min(c * 2.0, 15000), 1)
        fl = smooth_noise(n, rng.uniform(6, 18), -1, 1)
        out += src / np.std(src) * (1 + (0.1 + 0.3 * g) * fl) * g ** 1.5 * rng.uniform(0.5, 1.0)
    return out / np.std(out)


def _swell(n, rate, surges=True, depth=0.6):
    G = smooth_noise(n, rate, 0, 1) ** 1.2
    if surges:
        tt = 0.5
        while tt < n / SR - 2:
            dur = rng.uniform(4, 9); i0 = int(tt * SR); m = int(dur * SR); x = np.arange(m) / m
            j = min(n, i0 + m); G[i0:j] += (np.sin(np.pi * x) ** 2 * rng.uniform(0.4, 0.9))[:j - i0]
            tt += dur * rng.uniform(0.5, 1.1) + rng.exponential(2.5)
    G = G / np.percentile(G, 99)
    return (1 - depth) + depth * np.clip(G, 0, 1.2)


def a():
    n = int((LEN + XF) * SR) + 2 * SR
    G = _swell(n, 0.12)
    hiss = _trees(n, G, 30, 700, 2500, 4.0)
    hiss = lp(hiss, 1800, 3)
    w = rng.standard_normal(n)
    roar = hp(lp(lfilter_brown(w), 700, 2), 70, 2); roar /= np.std(roar)
    x = 0.65 * hiss + 0.55 * roar * G ** 1.3
    return x[2 * SR:]


def b():
    n = int((LEN + XF) * SR) + 2 * SR
    t = np.arange(n) / SR
    bed = lp(_trees(n, _swell(n, 0.1, False, 0.4), 20, 600, 2000, 3.0), 1400, 2) * 0.35
    x = bed.copy()
    tt = 0.0
    while tt < n / SR - 1:
        dur = rng.uniform(6, 10); i0 = int(tt * SR); m = int(dur * SR)
        s = np.arange(m) / m
        near = np.exp(-((s - rng.uniform(0.55, 0.7)) / 0.18) ** 2)
        env = np.clip(s / 0.75, 0, 1) ** 2.2 * (1 - np.clip((s - 0.7) / 0.3, 0, 1)) ** 1.5
        seg = np.zeros(m)
        # brightness follows the approach: band slices fade in from low to high as it nears
        for lo, hi, need, gain in ((200, 700, 0.0, 1.0), (700, 1800, 0.2, 0.8), (1800, 4000, 0.45, 0.45), (4000, 9000, 0.7, 0.2)):
            src = bp(rng.standard_normal(m), lo, hi, 1); src /= np.std(src)
            seg += src * np.clip((near - need) / (1 - need + 1e-6), 0, 1) ** 1.2 * gain
        fl = 1 + 0.25 * smooth_noise(m, 12, -1, 1) * near
        j = min(n, i0 + m)
        x[i0:j] += (seg * env * fl * rng.uniform(0.7, 1.1))[:j - i0]
        tt += dur * rng.uniform(0.45, 0.75)
    return x[2 * SR:]


def c():
    n = int((LEN + XF) * SR) + 2 * SR
    G = _swell(n, 0.3, True, 0.7)
    hiss = _trees(n, G, 14, 900, 3200, 1.2)
    hiss = hp(lp(hiss, 6500, 2), 300, 2)
    w = rng.standard_normal(n)
    sway = bp(w, 120, 600, 1); sway = sway / np.std(sway) * G ** 2
    x = hiss + 0.3 * sway
    # creaking trunks: short resonant groans with a gliding pitch, in the strong gusts
    tt = rng.uniform(0.5, 2)
    while tt < n / SR - 2:
        m = int(rng.uniform(0.4, 1.2) * SR); i0 = int(tt * SR)
        f0 = rng.uniform(90, 220); glide = 2 ** (rng.uniform(-0.4, 0.4) * np.linspace(0, 1, m))
        exc = (rng.random(m) < rng.uniform(80, 200) / SR).astype(float)
        cr = np.zeros(m); ph = 0.0
        for k in range(1, 5):
            cr += np.sin(2 * np.pi * np.cumsum(f0 * k * glide) / SR) / k
        cr *= lp(exc, 40, 1) * 40
        cr *= np.sin(np.pi * np.arange(m) / m) ** 2
        cr = bp(cr, 80, 2500, 1)
        g0 = G[min(n - 1, i0)]
        if g0 > 0.6:
            x[i0:i0 + m] += cr / (np.std(cr) + 1e-9) * 0.25 * g0
        tt += rng.exponential(2.5) + 0.5
    # branches clacking: short damped knocks 500-1500 Hz
    hits = np.flatnonzero(rng.random(n) < (0.8 * G ** 3) / SR)
    k = np.arange(int(0.05 * SR)) / SR
    for i in hits:
        f = rng.uniform(500, 1500)
        knock = np.sin(2 * np.pi * f * k) * np.exp(-k * rng.uniform(60, 140)) * rng.uniform(0.3, 1.0)
        j = min(n, i + len(k)); x[i:j] += knock[:j - i] * 0.5
    return x[2 * SR:]


def lfilter_brown(w):
    from scipy.signal import lfilter
    return lfilter([1.0], [1.0, -0.985], w)


if __name__ == "__main__":
    W.OUT = sys.argv[1] if len(sys.argv) > 1 else "."
    os.makedirs(W.OUT, exist_ok=True)
    for nm in sys.argv[2:] or ["forest_roar_a", "forest_roar_b", "forest_roar_c"]:
        W.write(nm, globals()[nm[-1]]())
