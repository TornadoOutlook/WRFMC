"""Thunder from a physical model of the lightning channel (Few 1969, Ribner & Roy 1982)."""
import os, subprocess, sys
import numpy as np
from scipy.signal import butter, sosfilt

SR = 44100
C = 343.0
OUT = sys.argv[1] if len(sys.argv) > 1 else "."


def channel_cg(rng):
    """Cloud-to-ground: ground point at the origin, up to the base, then a long in-cloud stretch, plus branches."""
    segs = []
    p = np.zeros(3); d = np.array([0.0, 0.0, 1.0]); ls = 6.0
    base = rng.uniform(1300, 2300)
    main = [p.copy()]
    while p[2] < base:
        d = d + rng.normal(0, 0.45, 3) + np.array([0, 0, 0.35])
        d /= np.linalg.norm(d)
        q = p + d * ls
        segs.append((p, q, 1.0)); p = q; main.append(p.copy())
    # in-cloud: wanders sideways and up 2-6 km (the long tail of the rumble)
    L = rng.uniform(2000, 6000); s = 0.0
    hdir = rng.normal(0, 1, 2); hdir /= np.linalg.norm(hdir)
    d = np.array([hdir[0], hdir[1], 0.6]); d /= np.linalg.norm(d)
    while s < L:
        d = d + rng.normal(0, 0.4, 3) + np.array([hdir[0], hdir[1], 0.15 if p[2] < 6000 else -0.2]) * 0.4
        d /= np.linalg.norm(d)
        q = p + d * 10.0
        segs.append((p, q, 0.55)); p = q; s += 10.0
    # downward branches off the main channel (shorter, weaker)
    for _ in range(rng.integers(4, 10)):
        q0 = main[rng.integers(len(main) // 5, len(main))].copy()
        bl = rng.uniform(100, 700); s = 0.0
        d = rng.normal(0, 1, 3); d[2] = -abs(d[2]) - 0.5; d /= np.linalg.norm(d)
        while s < bl and q0[2] > 5:
            d = d + rng.normal(0, 0.5, 3) + np.array([0, 0, -0.2])
            d /= np.linalg.norm(d)
            q = q0 + d * 6.0
            segs.append((q0, q, 0.3)); q0 = q; s += 6.0
    return segs


def channel_ic(rng):
    """Intra-cloud: a branching, mostly horizontal channel 4-8 km up, centred on the origin."""
    segs = []
    h = rng.uniform(4000, 7500)
    L = rng.uniform(4000, 12000)
    for k in range(rng.integers(2, 5)):
        p = np.array([0.0, 0.0, h]) + rng.normal(0, 300, 3)
        a = rng.uniform(0, 2 * np.pi); d = np.array([np.cos(a), np.sin(a), 0.0]); s = 0.0
        hd = d[:2].copy()
        leg = L * rng.uniform(0.3, 0.7)
        while s < leg:
            d = d + rng.normal(0, 0.4, 3) + np.array([hd[0], hd[1], (h - p[2]) / 3000]) * 0.5
            d /= np.linalg.norm(d)
            q = p + d * 12.0
            segs.append((p, q, 0.7)); p = q; s += 12.0
    return segs


def nwave(tau):
    n = max(3, int(2 * tau * SR))
    t = np.arange(n) / SR
    return 1.0 - t / tau


def render(segs, D, rng, strokes, dur_max=22.0):
    obs = np.array([D, 0.0, 1.7])
    p1 = np.array([s[0] for s in segs]); p2 = np.array([s[1] for s in segs]); w = np.array([s[2] for s in segs])
    r1 = np.linalg.norm(p1 - obs, axis=1); r2 = np.linalg.norm(p2 - obs, axis=1)
    r = 0.5 * (r1 + r2)
    t0 = r.min() / C - 0.05
    ta = r1 / C - t0; tb = r2 / C - t0
    lo = np.minimum(ta, tb); hi = np.maximum(ta, tb) + 1.0 / SR
    seglen = np.linalg.norm(p2 - p1, axis=1)
    E = w * seglen * rng.lognormal(0, 0.6, len(segs))
    mid = 0.5 * (p1 + p2)
    hx = np.hypot(mid[:, 0] - obs[0], mid[:, 1] - obs[1])
    elev = np.arctan2(mid[:, 2], hx)
    th_c = 0.12 * np.clip(hx / 8000.0, 0, 1)
    shadow = np.where(elev < th_c, np.exp(-(th_c - elev) / 0.03), 1.0)
    A = E / np.maximum(r, 30.0) * (0.15 + 0.85 * shadow)
    keep = lo < dur_max
    n = int(min(dur_max, hi[keep].max() + 0.4) * SR) + int(4.0 * SR)
    nfft = 1 << int(np.ceil(np.log2(n + SR)))
    f = np.fft.rfftfreq(nfft, 1 / SR)
    spec = np.zeros(len(f), complex)
    edges = np.geomspace(max(30.0, r.min() * 0.999), r.max() * 1.001, 28)
    for b in range(len(edges) - 1):
        sel = keep & (r >= edges[b]) & (r < edges[b + 1])
        if not sel.any():
            continue
        rb = np.sqrt(edges[b] * edges[b + 1])
        # two N-wave lengths per bin (thin and thick channel parts)
        tsplit = rng.random(sel.sum()) < 0.5
        for part, mult in ((tsplit, 0.7), (~tsplit, 1.8)):
            idx = np.flatnonzero(sel)[part]
            if len(idx) == 0:
                continue
            diff = np.zeros(nfft + 1)
            i1 = (lo[idx] * SR).astype(int); i2 = np.maximum(i1 + 1, (hi[idx] * SR).astype(int))
            v = A[idx] / (i2 - i1)
            np.add.at(diff, i1, v); np.add.at(diff, i2, -v)
            imp = np.cumsum(diff)[:nfft]
            tau = 0.0018 * mult * (rb / 100.0) ** 0.25
            k = np.zeros(nfft); kk = nwave(tau); k[:len(kk)] = kk * (2e-3 / tau)
            km = rb / 1000.0
            alpha_db = km * (5.0 * (f / 1000.0) ** 1.6 + 4.0 * (f / 1000.0) ** 0.8 * min(1.0, km / 3.0))
            spec += np.fft.rfft(imp) * np.fft.rfft(k) * 10 ** (-alpha_db / 20)
    # return strokes: the same channel, re-heated
    comb = np.zeros(len(f), complex)
    for dt, a in strokes:
        comb += a * np.exp(-2j * np.pi * f * dt)
    x = np.fft.irfft(spec * comb, nfft)[:n]
    # diffuse echoes (terrain, cloud base): decaying low-passed noise convolved in, longer and stronger far away
    t60 = 1.5 + 2.5 * min(1.0, D / 8000.0)
    m = int(t60 * SR)
    tail = rng.normal(0, 1, m) * np.exp(-6.9 * np.arange(m) / m)
    tail = sosfilt(butter(2, 900 if D < 2000 else 300, "low", fs=SR, output="sos"), tail)
    tail /= np.sqrt(np.sum(tail ** 2))
    wet = np.fft.irfft(np.fft.rfft(x, nfft) * np.fft.rfft(tail, nfft), nfft)[:n]
    mixw = 0.25 + 0.35 * min(1.0, D / 6000.0)
    y = x / (np.sqrt(np.mean(x ** 2)) + 1e-12) * (1 - mixw) + wet / (np.sqrt(np.mean(wet ** 2)) + 1e-12) * mixw
    y = sosfilt(butter(2, 22, "high", fs=SR, output="sos"), y)
    # trim: start at the first arrival, end when the tail is -50 dB
    env = np.sqrt(np.convolve(y ** 2, np.ones(2048) / 2048, "same"))
    pk = env.max()
    st = max(0, np.argmax(env > pk * 0.02) - int(0.03 * SR))
    above = np.flatnonzero(env > pk * 10 ** (-50 / 20))
    en = min(len(y), above[-1] + 1) if len(above) else len(y)
    y = y[st:en]
    fo = min(len(y), int(0.5 * SR))
    y[-fo:] *= np.linspace(1, 0, fo)
    return y


def kweight(y):
    """What a normal speaker (and the ear) keeps of it: the K-weighting high-pass, steeper below 70 Hz."""
    y = sosfilt(butter(2, 70, "high", fs=SR, output="sos"), y)
    return y + 0.35 * sosfilt(butter(1, 1500, "high", fs=SR, output="sos"), y)


def loudness(y, win=0.4):
    """Loudest 400 ms of the weighted signal, dB re full scale."""
    e = np.cumsum(np.concatenate([[0.0], kweight(y) ** 2])); n = min(len(y), int(win * SR))
    return 10 * np.log10(max(float((e[n:] - e[:-n]).max()) / n, 1e-12))


def band_gain(y, lo, hi, db):
    b = sosfilt(butter(1, [lo, hi], "band", fs=SR, output="sos"), y)
    return y + (10 ** (db / 20) - 1) * b


def slow_compress(y, ratio, win=0.25):
    """Lift the rolls after the first clap: level toward the loudest part with the given ratio (envelope over win
    s)."""
    n = int(win * SR); k = np.hanning(n); k /= k.sum()
    nf = 1 << int(np.ceil(np.log2(len(y) + n)))
    env = np.sqrt(np.maximum(np.fft.irfft(np.fft.rfft(y ** 2, nf) * np.fft.rfft(k, nf), nf)[n // 2:n // 2 + len(y)], 0))
    env = np.maximum(env, env.max() * 10 ** (-32 / 20))
    return y * (env / env.max()) ** (1 / ratio - 1)


def master(y, D, target):
    """Shape for playback and bring every file to the same loudness; the game sets the level by distance. Far thunder
    is nearly all below 80 Hz, which speakers do not reproduce: lift 80-320 Hz, and the saturation adds harmonics."""
    far = float(np.clip(np.log(max(D, 100) / 600) / np.log(16000 / 600), 0, 1))
    y = sosfilt(butter(2, 32, "high", fs=SR, output="sos"), y)
    y = band_gain(y, 80, 320, 5 + 8 * far)
    if D < 1200:
        y = band_gain(y, 1200, 6000, 6)
    y = slow_compress(y, 1.35 + 0.25 * far)
    y = y / (np.abs(y).max() + 1e-12)
    lo, hi = 0.2, 40.0
    for _ in range(18):
        d = np.sqrt(lo * hi)
        if loudness(0.95 * np.tanh(y * d) / np.tanh(d)) < target: lo = d
        else: hi = d
    y = 0.95 * np.tanh(y * hi) / np.tanh(hi)
    return y * 10 ** (min(0.0, target - loudness(y)) / 20)


def tear(rng, D):
    """The ripping, cloth-tearing crackle of a very close channel just before and into the main clap."""
    dur = rng.uniform(0.25, 0.7); n = int(dur * SR); x = np.zeros(n)
    t = 0.0
    while t < dur:
        i = int(t * SR); m = min(n - i, int(rng.uniform(0.0006, 0.003) * SR))
        if m > 2:
            x[i:i + m] += rng.choice([-1, 1]) * np.linspace(1, -1, m) * rng.lognormal(0, 0.7) * (0.15 + 0.85 * (t / dur) ** 2)
        t += rng.exponential(0.010 * (1.15 - t / dur))
    return sosfilt(butter(1, 700, "high", fs=SR, output="sos"), x), dur


def boom(rng, strokes):
    """A strike within ~150 m: not thunder but an explosion."""
    n = int(1.6 * SR); t = np.arange(n) / SR; y = np.zeros(n)
    for dt, a in strokes:
        i = int(dt * SR); m = n - i; tt = t[:m]
        nw = nwave(0.0008); y[i:i + len(nw)] += 1.6 * a * nw[:m]
        blast = sosfilt(butter(2, [150, 5000], "band", fs=SR, output="sos"), rng.normal(0, 1, m))
        y[i:] += a * 0.9 * blast / np.abs(blast).max() * np.exp(-tt / rng.uniform(0.04, 0.08))
        body = sum(np.sin(2 * np.pi * f * tt + rng.uniform(0, 6.3)) for f in rng.uniform(32, 110, 6)) / 3
        y[i:] += a * 1.3 * body * np.minimum(1, tt / 0.004) * np.exp(-tt / rng.uniform(0.18, 0.32))
    return y


def strokes_for(rng, cg):
    if not cg:
        return [(0.0, 1.0)] + [(rng.uniform(0.05, 0.4), rng.uniform(0.2, 0.5)) for _ in range(rng.integers(0, 3))]
    st = [(0.0, 1.0)]; t = 0.0
    for _ in range(rng.integers(1, 5)):
        t += rng.uniform(0.035, 0.12); st.append((t, rng.uniform(0.3, 0.7)))
    return st


CLASSES = {
    "bang":    [("boom", 30), ("boom", 50), ("boom", 70), ("boom", 90), ("boom", 110), ("boom", 140)],
    "close":   [("rip", 90), ("cg", 130), ("rip", 180), ("cg", 220), ("rip", 260), ("cg", 320)],
    "near":    [("cg", 550), ("cg", 700), ("cg", 850), ("cg", 1000), ("cg", 1150), ("cg", 650)],
    "mid":     [("cg", 1800), ("cg", 2200), ("cg", 2600), ("cg", 3000), ("cg", 3400), ("cg", 2000)],
    "far":     [("cg", 5000), ("cg", 5800), ("cg", 6600), ("cg", 7400), ("cg", 8200), ("cg", 6000)],
    "vfar":    [("cg", 11000), ("cg", 13000), ("cg", 15000), ("ic", 12000), ("ic", 14000), ("ic", 16000)],
    "roll":    [("ic", 300), ("ic", 1200), ("ic", 2200), ("ic", 3200), ("ic", 4200), ("ic", 5200)],
}
TARGET = -13.0   # loudest 400 ms of every file, dBFS weighted
TARGETS = {"bang": -2.0, "close": -6.0, "near": -9.5}


def write(name, y):
    raw = os.path.join(OUT, name + ".f32")
    y.astype("<f4").tofile(raw)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "f32le", "-ar", str(SR), "-ac", "1", "-i", raw,
                    "-c:a", "libvorbis", "-q:a", "5", os.path.join(OUT, name + ".ogg")], check=True)
    os.remove(raw)


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    png = "--png" in sys.argv
    out = {}
    only = [a.split("=", 1)[1] for a in sys.argv if a.startswith("--only=")]
    for cls, items in CLASSES.items():
        if only and cls not in only[0].split(","):
            continue
        for i, (kind, D) in enumerate(items):
            rng = np.random.default_rng(1000 + 17 * i + 101 * list(CLASSES).index(cls))
            segs = channel_ic(rng) if kind == "ic" else channel_cg(rng)
            y = render(segs, D, rng, strokes_for(rng, kind != "ic"))
            if kind == "boom":
                st = strokes_for(rng, True)
                b = boom(rng, st)
                tr, dur = tear(rng, D); tr = tr[:int(0.12 * SR)]
                ry = y / np.abs(y).max()
                lead = len(tr); z = np.zeros(lead + max(len(b), len(ry)))
                z[:lead] += 0.35 * tr / np.abs(tr).max()
                z[lead:lead + len(b)] += b / np.abs(b).max()
                z[lead + int(0.05 * SR):lead + int(0.05 * SR) + len(ry)][:len(ry)] += 0.55 * ry[:len(z) - lead - int(0.05 * SR)]
                y = z
            if kind == "rip":
                x, dur = tear(rng, D)
                pk = np.abs(y).max(); lead = int(0.75 * len(x))
                y = np.concatenate([np.zeros(lead), y]); y[:len(x)] += 0.45 * pk * x / np.abs(x).max()
            slant = np.hypot(D, 5500) if kind == "ic" else D
            y = master(y, slant, TARGETS.get(cls, TARGET))
            nm = f"thunder_{cls}{i + 1}"
            write(nm, y); out[nm] = y
            print(nm, kind, D, f"{len(y) / SR:.1f}s  loud {loudness(y):.1f} peak {np.abs(y).max():.2f}  >150Hz {10 * np.log10(np.mean(sosfilt(butter(4, 150, 'high', fs=SR, output='sos'), y) ** 2)):.1f}", os.path.getsize(os.path.join(OUT, nm + ".ogg")) // 1024, "KB", flush=True)
    if png:
        import matplotlib; matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        fig, ax = plt.subplots(len(out), 2, figsize=(14, 1.6 * len(out)))
        for j, (nm, y) in enumerate(out.items()):
            t = np.arange(len(y)) / SR
            ax[j, 0].plot(t, y, lw=0.3); ax[j, 0].set_ylabel(nm, fontsize=7); ax[j, 0].set_xlim(0, 22)
            ax[j, 1].specgram(y, NFFT=4096, Fs=SR, noverlap=2048, cmap="magma", vmin=-120)
            ax[j, 1].set_ylim(0, 2000)
        plt.tight_layout(); plt.savefig(os.path.join(OUT, "thunder.png"), dpi=70)
