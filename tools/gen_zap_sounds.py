"""The crack and sizzle of a lightning strike close by, played over the thunder."""
import os, subprocess, sys
import numpy as np
from scipy.signal import butter, sosfilt

SR = 44100
OUT = sys.argv[1] if len(sys.argv) > 1 else "."
N = int(sys.argv[2]) if len(sys.argv) > 2 else 4


def bp(y, lo, hi, order=4):
    return sosfilt(butter(order, [lo, hi], "bandpass", fs=SR, output="sos"), y)


def zap(rng):
    T = 1.2
    n = int(T * SR)
    t = np.arange(n) / SR
    y = np.zeros(n)
    # the crack: an N-wave, then a tear of short clicks with a jagged envelope
    nw = int(0.0012 * SR)
    y[:nw] += np.linspace(1, -1, nw)
    tear_len = rng.uniform(0.03, 0.08)
    for _ in range(rng.integers(25, 60)):
        i = int(rng.uniform(0, tear_len) ** 1.4 / tear_len ** 0.4 * SR)
        w = int(rng.uniform(0.0002, 0.0012) * SR)
        a = rng.uniform(0.3, 1.0) * np.exp(-i / SR / tear_len)
        if i + w < n:
            y[i:i + w] += a * np.linspace(1, -1, w)
    tear = bp(rng.normal(0, 1, n), 1500, 12000) * np.exp(-t / (tear_len * 0.6)) * 0.6
    y += tear
    # sizzle: hissing noise, buzzing at a wandering 90-260 Hz, decaying
    dec = rng.uniform(0.3, 0.8)
    f0 = rng.uniform(90, 260)
    fm = f0 * (1 + 0.15 * np.cumsum(rng.normal(0, 1, n)) / np.sqrt(n))
    ph = 2 * np.pi * np.cumsum(fm) / SR
    buzz = 0.5 + 0.5 * np.sign(np.sin(ph)) * np.abs(np.sin(ph)) ** 0.3
    hiss = bp(rng.normal(0, 1, n), 2000, 8000)
    on = np.clip((t - 0.01) / 0.03, 0, 1)
    sizzle = hiss * (0.35 + 0.65 * buzz) * np.exp(-t / dec) * on * rng.uniform(0.25, 0.45)
    # crackle in the sizzle: sparse pops
    pops = np.zeros(n)
    k = rng.poisson(40 * dec)
    idx = (rng.exponential(dec * 0.6, k) * SR).astype(int)
    idx = idx[idx < n - 40]
    for i in idx:
        pops[i:i + 30] += rng.uniform(0.1, 0.5) * np.exp(-i / SR / dec) * np.hanning(30) * rng.choice([-1, 1])
    y += sizzle + bp(pops, 1000, 14000, 2)
    # a little body under the crack
    y += 0.4 * bp(rng.normal(0, 1, n), 80, 400, 2) * np.exp(-t / 0.06)
    end = int(min(T, 0.05 + 5 * dec) * SR)
    y = y[:end]
    y[-int(0.05 * SR):] *= np.linspace(1, 0, int(0.05 * SR))
    return y / np.max(np.abs(y)) * 0.89


def write(name, y):
    raw = os.path.join(OUT, name + ".f32")
    y.astype("<f4").tofile(raw)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "f32le", "-ar", str(SR), "-ac", "1", "-i", raw,
                    "-c:a", "libvorbis", "-q:a", "5", os.path.join(OUT, name + ".ogg")], check=True)
    os.remove(raw)


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    rng = np.random.default_rng(20261206)
    for i in range(1, N + 1):
        write(f"strike_zap{i}", zap(rng))
        print("strike_zap%d" % i)
