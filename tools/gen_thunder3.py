"""Thunder, one sound per flash: every part of the lightning channel sends a short N-wave, heard when it
arrives."""
import sys, os
import numpy as np
from scipy.signal import butter, sosfilt
import gen_thunder_sounds as G
SR, C = G.SR, G.C
ED = [30, 80, 160, 320, 640, 1280, 2560, 5120, 12000]
# distances (m, negative = in-cloud flash at that offset), loudness dB, onset s, share of the energy per band %
CL = {
 "bang":  ([30, 45, 60, 80, 100, 130],          -2.5, 0,   [15, 19, 20, 17, 13, 9, 5, 2]),
 "close": ([150, 180, 220, 260, 310, 370],      -4.5, 0,   [15, 19, 21, 18, 14, 8, 4, 1]),
 "near":  ([500, 620, 750, 900, 1100, 1300],    -6.5, 0,   [18, 23, 25, 19, 10.5, 3.5, .9, .1]),
 "mid":   ([1700, 2000, 2400, 2800, 3200, 3700], -11, .06, [24, 29, 27, 14, 5, .9, .1, .01]),
 "far":   ([4500, 5200, 6000, 6900, 7800, 8800], -14.5, .7, [36, 36, 20, 6.5, 1.4, .1, .003, .001]),
 "vfar":  ([10500, 12500, 15000, -11000, -13000, -16000], -17, 1.5, [46, 37, 14, 2.7, .3, .01, .001, .001]),
 "roll":  ([-300, -900, -1600, -2400, -3300, -4300], -12, .35, [31, 33, 24, 9.5, 2.3, .2, .005, .001]),
}


def render(rng, segs, D, cg):
    obs = np.array([D, 0, 1.7]); p1 = np.array([s[0] for s in segs]); p2 = np.array([s[1] for s in segs]); w = np.array([s[2] for s in segs])
    r1 = np.linalg.norm(p1 - obs, axis=1); r2 = np.linalg.norm(p2 - obs, axis=1); r = (r1 + r2) / 2; t0 = r.min() / C
    # stretches of the channel differ in strength: hot straight parts give the peals
    m = len(segs); g = np.interp(np.arange(m), np.arange(0, m + 25, 25), rng.normal(0, 0.55, len(np.arange(0, m + 25, 25))))
    A = w * np.linalg.norm(p2 - p1, axis=1) * np.exp(g) / np.maximum(r, 25)
    mid = (p1 + p2) / 2; hx = np.hypot(mid[:, 0] - D, mid[:, 1]); el = np.arctan2(mid[:, 2], hx); th = 0.12 * np.clip(hx / 8000, 0, 1)
    A *= 0.15 + 0.85 * np.where(el < th, np.exp(-(th - el) / 0.03), 1)
    n = int((min(24, (r.max()) / C - t0) + 5) * SR); N = 1 << int(np.ceil(np.log2(n))); f = np.fft.rfftfreq(N, 1 / SR); spec = np.zeros(len(f), complex)
    # return strokes over 1/4 s run together into one clap; each is a new set of shocks, so no comb tone
    st = [(0, 1.0)]
    if cg:
        t = 0
        for _ in range(rng.integers(1, 4)): t += rng.uniform(.03, .11); st.append((t, rng.uniform(.2, .55)))
    else: st += [(rng.uniform(.1, .9), rng.uniform(.3, .7)) for _ in range(3)]
    edges = np.geomspace(r.min() * .999, r.max() * 1.001, 14); taus = (.0005, .0011, .0024, .005)
    k = np.clip((np.abs(r1 - r2) / C / .0012).astype(int) + 1, 1, 40)
    for b in range(13):
        ix = np.flatnonzero((r >= edges[b]) & (r < edges[b + 1]))
        if not len(ix): continue
        rb = np.sqrt(edges[b] * edges[b + 1]); km = rb / 1000
        att = 10 ** (-km * (4 * (f / 1000) ** 1.6 + 2.5 * (f / 1000) ** .8) / 20)
        for tau in taus:
            imp = np.zeros(N); j = np.repeat(ix, k[ix])
            for dt, a in st:
                u = rng.random(len(j)); at = (r1[j] + u * (r2[j] - r1[j])) / C - t0 + dt + .02 + rng.exponential(.002 + .004 * km, len(j))
                q = (at * SR).astype(int); ok = q < n
                np.add.at(imp, q[ok], (a * A[j] / np.sqrt(k[j]) * rng.lognormal(0, .7, len(j)) * rng.choice([-1, 1], len(j)))[ok])
            kk = G.nwave(tau * (rb / 100) ** .25); spec += np.fft.rfft(imp) * np.fft.rfft(kk, N) * att
    x = np.fft.irfft(spec, N)[:n]
    # echoes from hills and cloud
    m = int((2 + 2.5 * min(1, abs(D) / 6000)) * SR); e = sosfilt(butter(1, 900 if abs(D) < 2000 else 350, "low", fs=SR, output="sos"), rng.normal(0, 1, m))
    e *= np.exp(-6.9 * np.arange(m) / m) * np.minimum(1, np.arange(m) / (.08 * SR)); e /= np.sqrt((e ** 2).sum())
    wet = np.fft.irfft(np.fft.rfft(x, N) * np.fft.rfft(e, N), N)[:n]; return x + (.35 + .4 * min(1, abs(D) / 6000)) * wet


def shape(y, prof):
    """Bring the band shares to the profile with a smooth curve."""
    pr = np.array(prof, float) / np.sum(prof); c = [np.sqrt(a * b) for a, b in zip(ED, ED[1:])]
    for _ in range(3):
        N = len(y); F = np.fft.rfft(y); f = np.fft.rfftfreq(N, 1 / SR); P = np.abs(F) ** 2
        s = np.array([P[(f >= a) & (f < b)].sum() for a, b in zip(ED, ED[1:])]); g = np.clip(.5 * np.log(pr / (s / s.sum() + 1e-9)), -4, 4)
        y = np.fft.irfft(F * np.exp(np.interp(np.log(np.maximum(f, 1)), np.log(c), g)), N)
    return sosfilt(butter(2, 30, "high", fs=SR, output="sos"), y)


def level(y, target, dmax):
    y = y / np.abs(y).max(); lo, hi = .1, dmax
    for _ in range(16):
        d = np.sqrt(lo * hi); lo, hi = (d, hi) if G.loudness(.95 * np.tanh(y * d) / np.tanh(d)) < target else (lo, d)
    y = .95 * np.tanh(y * hi) / np.tanh(hi); return y * 10 ** (min(0, target - G.loudness(y)) / 20)


def make(cls, i):
    Ds, target, on, prof = CL[cls]; D = Ds[i]; rng = np.random.default_rng(9000 + 100 * list(CL).index(cls) + i); cg = D > 0
    y = render(rng, G.channel_cg(rng) if cg else G.channel_ic(rng), abs(D), cg)
    if on: m = int(on * SR); y[:m] *= np.sin(np.linspace(0, np.pi / 2, m)) ** 2
    if D > 0 and D < 400:
        x, _ = G.tear(rng, D); x = x[-int(rng.uniform(.08, .3) * SR):]; x *= np.linspace(0, 1, len(x)) ** 1.5
        t = np.arange(int(.9 * SR)) / SR; dec = rng.uniform(.05, .1) * (1 + D / 400)
        b = sosfilt(butter(1, [60, 5000], "band", fs=SR, output="sos"), rng.normal(0, 1, len(t))) * (np.exp(-t / dec) + .15 * np.exp(-t / (3.5 * dec)))
        pk = np.abs(y).max(); z = np.zeros(len(x) + len(y)); z[len(x):] = y; z[:len(x)] += .22 * pk * x / np.abs(x).max()
        z[len(x) + int(.02 * SR):][:len(b)] += pk * (1.5 if D < 140 else .9) * b / np.abs(b).max(); y = z
    y = shape(y, prof); y = level(y, target, 7 if D > 0 and D < 1400 else 2.5)
    n = int(.1 * SR); e = np.sqrt(np.convolve(y ** 2, np.ones(n) / n, "same")); end = min(len(y), np.flatnonzero(e > e.max() * 10 ** (-42 / 20))[-1]); y = y[:end]
    m = min(len(y) // 2, 2 * SR); y[-m:] *= np.linspace(1, 0, m) ** 1.5; return y


def inside(y, rng):
    """A closed house: about -6 dB per octave from 200 Hz up, and the room's short dull reverb. No rattles, no
    crack."""
    f1 = lambda x, a: sosfilt(butter(1, a, "low", fs=SR, output="sos"), x)
    z = f1(f1(y, 220), 700); m = int(.4 * SR); ir = f1(rng.normal(0, 1, m), 500) * np.exp(-np.arange(m) / SR / .08); ir /= np.sqrt((ir ** 2).sum())
    N = len(z) + m; z = np.concatenate([z, np.zeros(m)]) + .5 * np.fft.irfft(np.fft.rfft(z, N) * np.fft.rfft(ir, N), N); return z / np.abs(z).max() * min(.95, np.abs(y).max())


if __name__ == "__main__":
    G.OUT = sys.argv[1]
    for cls in (sys.argv[2].split(",") if len(sys.argv) > 2 else CL):
        for i in range(6):
            y = make(cls, i); G.write(f"thunder_{cls}{i + 1}", y); G.write(f"thunder_{cls}_in{i + 1}", inside(y, np.random.default_rng(i)))
