"""Seamless wind loops: a low base, a howl, a gale, buffeting at the ear and rustling leaves."""
import os, subprocess, sys
import numpy as np
from scipy.signal import butter, sosfilt, lfilter

SR = 44100
LEN = 30.0
XF = 3.0
OUT = sys.argv[1] if len(sys.argv) > 1 else "."
rng = np.random.default_rng(7)


def smooth_noise(n, rate_hz, lo=0.0, hi=1.0):
    """Slow random curve (cosine-interpolated control points)."""
    k = int(n / SR * rate_hz) + 3
    pts = rng.uniform(lo, hi, k)
    t = np.arange(n) / SR * rate_hz
    i = t.astype(int); f = t - i; f = 0.5 - 0.5 * np.cos(np.pi * f)
    return pts[i] * (1 - f) + pts[i + 1] * f


def bp(x, f1, f2, order=2):
    return sosfilt(butter(order, [f1, f2], "band", fs=SR, output="sos"), x)


def lp(x, f, order=2):
    return sosfilt(butter(order, f, "low", fs=SR, output="sos"), x)


def loopify(x):
    n = int(LEN * SR); m = int(XF * SR)
    body = x[:n].copy(); tail = x[n:n + m]
    w = 0.5 - 0.5 * np.cos(np.linspace(0, np.pi, m))
    body[:m] = body[:m] * w + tail * (1 - w)
    return body


def norm(x, peak=0.7):
    return x / np.max(np.abs(x)) * peak


def hp(x, f, order=2):
    return sosfilt(butter(order, f, "high", fs=SR, output="sos"), x)


def base():
    # airy rush, not a rumble: the low end (< 120 Hz) is cut, the body sits at 200-1500 Hz
    n = int((LEN + XF) * SR) + SR
    w = rng.standard_normal(n)
    brown = lfilter([1.0], [1.0, -0.98], w)
    b = hp(lp(brown, 1200), 120, 3)
    m = bp(w, 250, 2500)
    x = b / np.std(b) * 0.6 + m / np.std(m) * 0.35 + bp(w, 2000, 6000) * 0.04
    # gentle internal breathing so the loop is not static (client adds the real gusts)
    x *= 0.75 + 0.25 * smooth_noise(n, 0.4)
    x -= lp(x, 25)
    return x[SR:]


def svf(w, fc, q):
    """Band output of a state-variable filter with a time-varying centre (numba-free, plain loop)."""
    f = 2 * np.sin(np.pi * fc / SR); d = 1.0 / q
    lowv = band = 0.0; out = np.empty(len(w))
    for i in range(len(w)):
        high = w[i] - lowv - d * band
        band += f[i] * high; lowv += f[i] * band
        out[i] = band
    return out / np.std(out)


def howl():
    n = int((LEN + XF) * SR) + SR
    w = rng.standard_normal(n)
    y = np.zeros(n)
    # two time-varying resonators, centres wandering 280-620 and 700-1300 Hz
    for lo, hi, q, g in ((280, 620, 40.0, 1.0), (700, 1300, 55.0, 0.45)):
        y += g * svf(w, smooth_noise(n, 0.25, lo, hi), q)
    y *= smooth_noise(n, 0.3, 0.15, 1.0) ** 2
    y += 0.15 * bp(w, 300, 1200)
    return y[SR:]


def leaves():
    """A shared gust swell (0.1-0.4 Hz) reaches each tree with its own delay, so the sound rises and falls like surf
    instead of crackling."""
    n = int((LEN + XF) * SR) + 2 * SR
    t = np.arange(n) / SR
    # shared gust swell: slow wander plus a few longer surges
    G = smooth_noise(n, 0.22, 0.0, 1.0) ** 1.3
    tt = 1.0
    while tt < n / SR - 2:
        dur = rng.uniform(3.0, 7.0); i0 = int(tt * SR); m = int(dur * SR); x = np.arange(m) / m
        sh = np.sin(np.pi * x) ** 2 * rng.uniform(0.3, 0.7)
        j = min(n, i0 + m); G[i0:j] += sh[:j - i0]
        tt += dur + rng.exponential(5.0)
    G = 0.3 + 0.7 * np.clip(G / np.percentile(G, 99), 0, 1)
    out = np.zeros(n)
    trees = 7
    for k in range(trees):
        d = int(rng.uniform(0.0, 1.6) * SR)
        g = np.roll(G, d) * (0.8 + 0.4 * smooth_noise(n, 0.15))            # this tree's share of the gust
        c = rng.uniform(1200, 3500); lo, hi = c / 1.9, min(c * 2.2, 14000)
        src = bp(rng.standard_normal(n), lo, hi, 1)
        src = src + 0.5 * lp(hp(rng.standard_normal(n), hi, 1), 12000, 1)
        # leaf contacts: dense 1-3 ms grains, rate grows with the gust -> smoother hiss when it blows harder
        rate = 120 + 900 * g
        hits = rng.random(n) < rate / SR
        imp = np.zeros(n); imp[hits] = rng.uniform(0.2, 1.0, hits.sum()) ** 2
        ker = np.hanning(int(rng.uniform(0.001, 0.003) * SR))
        gr = np.convolve(imp, ker, "same")
        gr = gr / (np.mean(gr) + 1e-9)
        tex = 0.55 + 0.45 * np.clip(gr, 0, 4) / 2
        # flutter: leaves flapping at 8-25 Hz, deeper in the gusts
        fl = smooth_noise(n, rng.uniform(8, 25), -1, 1)
        am = 1 + (0.15 + 0.35 * g) * fl
        out += src / np.std(src) * tex * am * g ** 1.6 * rng.uniform(0.6, 1.0)
    body = bp(rng.standard_normal(n), 250, 900, 1) * G ** 2 * 0.12
    x = hp(lp(out, 9000, 2), 220, 2) + body * np.std(out) / max(np.std(body), 1e-9) * 0.12
    return x[2 * SR:]


def gale():
    """Storm-force wind: a moaning howl that swoops up and down by half an octave and more (air forced past edges and
    gaps), a thin whistle riding above it, over a hard rush. Swells in surges every few seconds."""
    n = int((LEN + XF) * SR) + SR
    w = rng.standard_normal(n)
    surge = smooth_noise(n, 0.35, 0.0, 1.0) ** 1.5
    moan = svf(w, 190 * 2 ** (1.1 * smooth_noise(n, 0.2, -0.5, 0.5) + 0.6 * surge), 70.0)
    moan2 = svf(w, 300 * 2 ** (1.0 * smooth_noise(n, 0.17, -0.5, 0.5) + 0.6 * surge), 60.0)
    whis = svf(w, 1400 * 2 ** (0.8 * smooth_noise(n, 0.3, -0.5, 0.5) + 0.5 * surge), 110.0)
    rush = bp(w, 300, 4000); rush /= np.std(rush)
    y = (moan + 0.6 * moan2) * (0.25 + 0.75 * surge) + 0.25 * whis * smooth_noise(n, 0.5, 0.0, 1.0) ** 3 * surge \
        + 0.3 * rush * (0.4 + 0.6 * surge)
    return y[SR:]


def ear():
    """Wind buffeting the ear (like wind on a microphone): irregular low thumps and flutter, 20-300 Hz, in bursts a
    few tenths of a second long, with soft clipping on the strongest ones."""
    n = int((LEN + XF) * SR) + SR
    w = rng.standard_normal(n)
    low = lp(hp(w, 20, 2), 260, 3); low /= np.std(low)
    # intermittent: a fast random envelope (5-12 Hz eddies) gated by slower bursts
    fast = smooth_noise(n, 9.0, 0.0, 1.0) ** 2
    burst = np.clip(smooth_noise(n, 1.6, -0.6, 1.0), 0, 1) ** 1.5
    x = low * (0.15 + fast * burst * 1.6)
    x = np.tanh(x * 0.9)
    x += 0.08 * bp(w, 400, 1500) * burst
    return x[SR:]


def write(name, x):
    x = norm(loopify(x))
    raw = os.path.join(OUT, name + ".f32")
    x.astype("<f4").tofile(raw)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "f32le", "-ar", str(SR), "-ac", "1", "-i", raw,
                    "-c:a", "libvorbis", "-q:a", "4", os.path.join(OUT, name + ".ogg")], check=True)
    os.remove(raw)
    print(name, os.path.getsize(os.path.join(OUT, name + ".ogg")) // 1024, "KB")


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    which = sys.argv[2:] or ["wind_base", "wind_leaves", "wind_howl", "wind_gale", "wind_ear"]
    for nm in which:
        write(nm, globals()[nm.split("_")[1]]())
