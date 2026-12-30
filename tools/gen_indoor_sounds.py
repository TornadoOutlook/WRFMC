"""Weather sounds as heard from inside a house: rain and hail on the roof, muffled thunder. Usage:
gen_indoor_sounds.py SOUNDS_DIR"""
import os, subprocess, sys, tempfile
import numpy as np
from scipy.signal import butter, sosfilt, fftconvolve

SR = 44100
LEN = 30.0
XF = 3.0
OUT = sys.argv[1] if len(sys.argv) > 1 else "."
rng = np.random.default_rng(11)


def smooth_noise(n, rate_hz, lo=0.0, hi=1.0):
    k = int(n / SR * rate_hz) + 3
    pts = rng.uniform(lo, hi, k)
    t = np.arange(n) / SR * rate_hz
    i = t.astype(int); f = t - i; f = 0.5 - 0.5 * np.cos(np.pi * f)
    return pts[i] * (1 - f) + pts[i + 1] * f


def filt(x, f, kind, order=2):
    return sosfilt(butter(order, f, kind, fs=SR, output="sos"), x)


def lp(x, f, o=2): return filt(x, f, "low", o)
def hp(x, f, o=2): return filt(x, f, "high", o)
def bp(x, f1, f2, o=2): return filt(x, [f1, f2], "band", o)


def loopify(x):
    n = int(LEN * SR); m = int(XF * SR)
    body = x[:n].copy(); tail = x[n:n + m]
    w = 0.5 - 0.5 * np.cos(np.linspace(0, np.pi, m))
    body[:m] = body[:m] * w + tail * (1 - w)
    return body


def total():
    return int((LEN + XF) * SR) + 2 * SR


def ring(f0, decay, dur, n_modes=3, spread=1.6):
    """A small struck resonance (sum of decaying modes)."""
    t = np.arange(int(dur * SR)) / SR
    y = np.zeros_like(t)
    for k in range(n_modes):
        f = f0 * spread ** k * rng.uniform(0.93, 1.07)
        y += np.sin(2 * np.pi * f * t + rng.uniform(0, 6.28)) * np.exp(-t / (decay / (1 + 0.6 * k))) / (1 + k)
    return y


def scatter(n, rate, make, amp=lambda: 1.0):
    """Place grains from make() at Poisson times (rate: per second, scalar or per-sample array)."""
    out = np.zeros(n + 4 * SR)
    r = np.broadcast_to(np.asarray(rate, float), (n,))
    hits = np.nonzero(rng.random(n) < r / SR)[0]
    for i in hits:
        g = make() * amp()
        out[i:i + len(g)] += g
    return out[:n]


def wind_indoor():
    """Wind on the house heard from inside."""
    n = total()
    w = rng.standard_normal(n)
    y = hp(lp(w, 260, 1), 70, 2)
    y = lp(y, 1500, 2)
    y /= np.std(y)
    # hold the short-term level (50 ms) nearly constant, then lay the slow swells on top
    env = np.sqrt(lp(y * y, 6, 1).clip(1e-3))
    y = y / env ** 0.8
    swell = lp(0.75 + 0.25 * smooth_noise(n, 0.12, -1.0, 1.0), 1.0)
    # the brighter part opens a little in the swells, as it does in a gust
    y = y + 0.35 * (swell - 0.75) / 0.25 * hp(y, 400, 1)
    return (y * swell)[2 * SR:]


def wind_creak():
    n = total()
    out = np.zeros(n)
    t = 1.0
    while t < n / SR - 3:
        i = int(t * SR)
        kind = rng.random()
        if kind < 0.6:
            # creak: stick-slip of timber, a train of tiny clicks whose rate glides (heard as a groaning pitch)
            dur = rng.uniform(0.3, 1.1); m = int(dur * SR)
            f0 = rng.uniform(90, 260); glide = rng.uniform(-0.6, 0.8)
            ph = np.cumsum(f0 * 2 ** (glide * np.linspace(0, 1, m) + 0.15 * np.sin(np.linspace(0, 9, m))) / SR)
            clicks = (np.diff(np.floor(ph), prepend=0) > 0).astype(float) * rng.uniform(0.5, 1.0, m)
            env = np.sin(np.pi * np.linspace(0, 1, m)) ** 0.7
            body = fftconvolve(clicks * env, ring(rng.uniform(300, 700), 0.012, 0.06, 3, 2.3))[:m]
            out[i:i + m] += body / (np.abs(body).max() + 1e-9) * rng.uniform(0.3, 0.8)
        else:
            # a gust thump against the wall
            m = int(0.5 * SR)
            th = lp(rng.standard_normal(m), 120, 3) * np.exp(-np.arange(m) / SR / 0.12)
            out[i:i + m] += th / np.abs(th).max() * rng.uniform(0.4, 0.8)
        t += rng.exponential(4.5) + 2.0
    out = lp(out, 2500, 2)
    return out[2 * SR:]


def drop(kind):
    """One drop on the roof: a short tick from the roof surface, low-passed by the ceiling."""
    if kind == "hail":
        d = int(0.08 * SR)
        click = rng.standard_normal(d) * np.exp(-np.arange(d) / SR / 0.004)
        click = hp(click, 600) + ring(rng.uniform(1100, 2600), 0.01, 0.08, 3, 1.7) * 0.6
        thud = lp(rng.standard_normal(d), 300) * np.exp(-np.arange(d) / SR / 0.02) * 0.8
        return click + thud
    d = int(0.04 * SR)
    tick = rng.standard_normal(d) * np.exp(-np.arange(d) / SR / rng.uniform(0.002, 0.006))
    return bp(tick, rng.uniform(500, 1200), rng.uniform(2500, 5000), 1) + ring(rng.uniform(700, 1600), 0.005, 0.04, 2, 1.8) * 0.3


def pat():
    """One raindrop on roof boards, heard from below: a dull knock and a trace of the tap itself. Bursts of noise, not
    tones: thousands of short tones, however damped, add up to bubbling water."""
    d = int(0.05 * SR); t = np.arange(d) / SR; w = rng.standard_normal(d)
    knock = bp(w, 160, rng.uniform(450, 900), 1) * np.exp(-t / rng.uniform(0.004, 0.009)); tap = bp(w, 700, rng.uniform(2500, 4500), 1) * np.exp(-t / rng.uniform(0.0012, 0.003))
    y = (knock / np.sqrt(np.sum(knock ** 2)) + rng.uniform(0.35, 0.8) * tap / np.sqrt(np.sum(tap ** 2))) * np.minimum(1, t / 0.0006)
    r = 1 + 5 * np.sqrt(rng.random())
    return lp(y, 4500 / r ** 0.5, 1) / r * np.clip(rng.lognormal(0, 0.6), 0, 3)


def rain_roof(heavy):
    n = total(); den = smooth_noise(n, 0.25, 0.8, 1.1)
    pool = [pat() for _ in range(3000)]
    drops = scatter(n, (8000 if heavy else 2600) * den, lambda: pool[rng.integers(len(pool))]); drops /= np.std(drops)
    # the rain outside, through walls and roof: a soft even wash
    w = rng.standard_normal(n); wash = lp(hp(lp(w, 1100, 1), 250, 1), 3500, 1); wash /= np.std(wash)
    y = drops + (0.8 if heavy else 0.6) * wash * den
    return hp(lp(y, 5000, 1), 110, 1)[2 * SR:]


def rain_roof_dull():
    n = total(); den = smooth_noise(n, 0.25, 0.8, 1.1)
    def thud():
        d = int(0.12 * SR); t = np.arange(d) / SR
        y = lp(rng.standard_normal(d), rng.uniform(110, 240), 2) * np.exp(-t / rng.uniform(0.012, 0.03)) * np.minimum(1, t / 0.004)
        return y / np.sqrt(np.sum(y ** 2)) * np.clip(rng.lognormal(0, 0.6), 0, 3)
    pool = [thud() for _ in range(2000)]
    y = scatter(n, 350 * den, lambda: pool[rng.integers(len(pool))]); y /= np.std(y)
    w = lp(rng.standard_normal(n), 220, 2); y += 0.5 * w / np.std(w) * den
    return hp(lp(y, 380, 2), 55, 1)[2 * SR:]


def rain_outside():
    """Rain falling outside, heard in the house through a door or a hallway: an even, softened rush, no single
    drops."""
    n = total(); den = smooth_noise(n, 0.3, 0.82, 1.08); w = rng.standard_normal(n)
    y = lp(hp(lp(w, 900, 1), 180, 1), 4200, 2); y /= np.std(y); s = hp(lp(rng.standard_normal(n), 5000, 1), 1200, 1)
    return ((y + 0.35 * s / np.std(s)) * den)[2 * SR:]


def hail_roof():
    n = total()
    den = smooth_noise(n, 0.2, 0.5, 1.0)
    y = scatter(n, 140 * den, lambda: drop("hail"), lambda: rng.uniform(0.15, 1.0) ** 1.5)
    y /= np.std(y)
    y = y + 0.08 * lp(rng.standard_normal(n), 900) * den
    return lp(y, 7000, 2)[2 * SR:]


def room_ir():
    m = int(0.45 * SR)
    t = np.arange(m) / SR
    ir = rng.standard_normal(m) * np.exp(-t / 0.09)
    ir = lp(ir, 1400, 2)
    ir[0] = 0
    ir *= 0.35 / np.sqrt(np.sum(ir ** 2))
    ir[0] = 1.0
    return ir


def decode(path):
    raw = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-f", "f32le", "-ac", "1", "-ar", str(SR), "-"],
                         check=True, capture_output=True).stdout
    return np.frombuffer(raw, np.float32).astype(np.float64)


def thunder_in(x, cls):
    """Through walls and closed windows: little above ~300 Hz, the room's short reverb, and for the close classes the
    panes buzz along with the low end."""
    y = lp(lp(x, 380, 2), 900, 2) * 1.0 + 0.06 * lp(x, 2500, 2)
    if cls in ("close", "bang", "near"):
        env = lp(np.abs(lp(x, 150, 2)), 30, 1)
        env /= env.max() + 1e-9
        g = {"bang": 0.5, "close": 0.35, "near": 0.18}[cls]
        r = rng.uniform(14, 22)
        tt = np.arange(len(x)) / SR
        knocks = (np.sin(2 * np.pi * r * tt + 3 * np.sin(2 * np.pi * 1.3 * tt)) > 0.97).astype(float)
        rattle = fftconvolve(knocks * np.clip(env - 0.25, 0, None) ** 1.5, ring(1600, 0.008, 0.05, 3, 1.8))[:len(x)]
        y += g * rattle / (np.abs(rattle).max() + 1e-9) * np.abs(y).max()
    y = fftconvolve(y, room_ir())[:len(y) + int(0.3 * SR)]
    return y


def clink():
    """One stone on a pane: a hard tick, then the pane's inharmonic modes ringing briefly (2-6 kHz) and a thin
    buzz."""
    d = int(0.18 * SR)
    t = np.arange(d) / SR
    tick = hp(rng.standard_normal(d) * np.exp(-t / 0.0015), 2500)
    f0 = rng.uniform(1900, 3400)
    modes = np.zeros(d)
    for r, a in ((1.0, 1.0), (1.59, 0.7), (2.14, 0.5), (2.65, 0.35), (3.32, 0.2)):
        f = f0 * r * rng.uniform(0.97, 1.03)
        modes += a * np.sin(2 * np.pi * f * t + rng.uniform(0, 6.28)) * np.exp(-t / rng.uniform(0.02, 0.05) / r ** 0.5)
    buzz = bp(rng.standard_normal(d), 300, 900) * np.exp(-t / 0.03) * 0.25
    return tick * 0.8 + modes * 0.6 + buzz


def hail_glass():
    n = total()
    den = smooth_noise(n, 0.25, 0.5, 1.0)
    y = scatter(n, 32 * den, clink, lambda: rng.uniform(0.1, 1.0) ** 1.6)
    y /= np.std(y)
    y = y + 0.05 * bp(rng.standard_normal(n), 1500, 6000) * den
    return y[2 * SR:]


def write(name, y, peak=0.7):
    y = y / (np.abs(y).max() + 1e-12) * peak
    with tempfile.NamedTemporaryFile(suffix=".f32", delete=False) as f:
        f.write(y.astype(np.float32).tobytes()); raw = f.name
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "f32le", "-ar", str(SR), "-ac", "1", "-i", raw,
                    "-c:a", "libvorbis", "-q:a", "5", os.path.join(OUT, name + ".ogg")], check=True)
    os.unlink(raw)
    print(name, f"{len(y) / SR:.1f}s rms {20 * np.log10(np.std(y) + 1e-12):.1f} dBFS",
          os.path.getsize(os.path.join(OUT, name + ".ogg")) // 1024, "KB", flush=True)


if __name__ == "__main__":
    only = set(sys.argv[2:])
    jobs = {"wind_indoor": wind_indoor, "wind_creak": wind_creak, "rain_roof": lambda: rain_roof(False),
            "rain_roof_heavy": lambda: rain_roof(True), "rain_roof_dull": rain_roof_dull, "rain_outside": rain_outside, "hail_roof": hail_roof,
            "hail_glass": hail_glass}
    for nm, fn in jobs.items():
        if not only or nm in only:
            y = loopify(fn())
            lev = {"rain_roof": 0.062, "rain_roof_heavy": 0.105, "rain_roof_dull": 0.08, "rain_outside": 0.07}.get(nm)
            write(nm, y, 0.7 if lev is None else min(0.9, float(lev * np.abs(y).max() / np.std(y))))
    if not only or "thunder" in only:
        for cls in ("close", "near", "mid", "far", "vfar", "roll", "bang"):
            for k in range(1, 7):
                src = os.path.join(OUT, f"thunder_{cls}{k}.ogg")
                x = decode(src)
                # keep the outdoor file's peak so levels set in code mean the same thing
                write(f"thunder_{cls}_in{k}", thunder_in(x, cls), float(min(0.95, np.abs(x).max())))
