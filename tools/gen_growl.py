"""Long thunder of 15 to 28 s from channels 9 to 20 km long that run away from the listener."""
import sys
from concurrent.futures import ProcessPoolExecutor
import numpy as np
from scipy.ndimage import uniform_filter1d
import gen_thunder_sounds as G, gen_thunder3 as T
import scipy.fft; np.fft.rfft, np.fft.irfft = scipy.fft.rfft, scipy.fft.irfft
SR = G.SR
WANT = [15, 17, 19, 22, 25, 28]                                        # s louder than -25 dB below the peak
CL = {"peal": ([800, 1100, 1500, 2000, 2700, 3500], -8.5, .02, [22, 27, 26, 16, 7, 1.8, .3, .03]),
      "growl": ([-400, -1000, -1800, -2800, -4000, -5500], -12, .8, [34, 34, 22, 8, 1.8, .15, .004, .001])}

def leg(rng, segs, p, a, L, h, w0, w1, br=.012):
    """A wandering in-cloud stretch of L metres in direction a, its strength going from w0 to w1."""
    hd = np.array([np.cos(a), np.sin(a)]); d = np.array([hd[0], hd[1], 0.]); s = 0.
    while s < L:
        d = d + rng.normal(0, .4, 3) + np.array([hd[0], hd[1], (h - p[2]) / 3000]) * .5; d /= np.linalg.norm(d)
        q = p + d * 12.; segs.append((p, q, w0 + (w1 - w0) * s / L)); p = q; s += 12.
        if rng.random() < br: leg(rng, segs, p.copy(), a + rng.normal(0, 1.2), rng.uniform(300, 1500), h, .5 * w0, .3 * w0, 0)

def channel(rng, cls, want):
    far = 343. * want * rng.uniform(.95, 1.25)
    if cls == "growl":
        segs = []; h = rng.uniform(4000, 6500); k = rng.uniform(.6, 1)
        leg(rng, segs, np.array([0., 0., h]), np.pi + rng.normal(0, .25), far * 1.25, h, .7, 1.6)
        leg(rng, segs, np.array([0., 0., h]), rng.normal(0, .5), far * .3 * k, h, .7, .7); return segs
    segs = [s for s in G.channel_cg(rng) if s[2] != .55]
    top = max((s[1] for s in segs), key=lambda p: p[2]).copy()
    leg(rng, segs, top, np.pi + rng.normal(0, .3), far * 1.3, rng.uniform(4000, 6000), .8, 2.2); return segs

def env(y):
    n = int(.25 * SR); return np.sqrt((y[:len(y) // n * n].reshape(-1, n) ** 2).mean(1))

def one(job):
    cls, i, seed = job; Ds, target, on, prof = CL[cls]; D = Ds[i]; rng = np.random.default_rng(seed)
    y = T.render(rng, channel(rng, cls, WANT[i]), abs(D), cls == "peal")
    if on > .1: m = int(on * SR); y[:m] *= np.sin(np.linspace(0, np.pi / 2, m)) ** 2
    y = T.shape(y, prof); n = int(1.2 * SR); e = np.sqrt(np.maximum(uniform_filter1d(y ** 2, n), 0) + 1e-12)
    y = y * (e / e.max() + .02) ** -.35
    y = T.level(y, target, 2.5 if cls == "growl" else 5)
    e = env(y); ix = np.flatnonzero(e > e.max() * 10 ** (-42 / 20)); y = y[:min(len(y), int((ix[-1] + 1) * .25 * SR))]
    m = min(len(y) // 3, 4 * SR); y[-m:] *= np.linspace(1, 0, m) ** 1.5
    e = env(y); db = 20 * np.log10(e / e.max() + 1e-9); a = np.flatnonzero(db > -25); L = (a[-1] - a[0]) * .25
    gap = max([0] + [len(g) for g in "".join("x" if v < -32 else " " for v in db[a[0]:a[-1]]).split()]) * .25
    sw = np.std(np.diff(db[a[0]:a[-1]:4]))
    return cls, i, abs(L - WANT[i]) + 3 * gap + 2 * max(0, 2 - sw), L, sw, y

if __name__ == "__main__":
    G.OUT = sys.argv[1]; best = {}
    with ProcessPoolExecutor(6) as ex:
        for r in ex.map(one, [(c, i, 7000 + 1000 * (c == "peal") + 50 * i + k) for c in CL for i in range(6) for k in range(3)]):
            if r[:2] not in best or r[2] < best[r[:2]][2]: best[r[:2]] = r
    for (c, i), r in sorted(best.items()):
        print(c, i + 1, "long %.1f s, swell %.1f dB/s" % r[3:5], flush=True)
        G.write(f"thunder_{c}{i + 1}", r[5]); G.write(f"thunder_{c}_in{i + 1}", T.inside(r[5], np.random.default_rng(i)))
