"""Showers and thunderstorms in the hours a player sleeps through. Storms present at bedtime are carried on,
new ones follow the large-scale weather."""
import numpy as np
from scipy.ndimage import distance_transform_edt, gaussian_filter, label, map_coordinates

SUB = 300.0
CORE = 8.0              # mm/h (over ~2 km) that make a shower or storm
# h it lives, mm/h in its core, half-length and half-width km (e-folding of a Gaussian), share of light rain around it
# by water
MODE = dict(shower=(0.6, 14.0, 2.4, 1.5, 0.15), storm=(1.2, 55.0, 4.0, 2.4, 0.25), supercell=(3.0, 90.0, 6.5, 3.2, 0.25), system=(6.0, 60.0, 26.0, 5.0, 0.45))
NAMES = dict(shower="showers", storm="local thunderstorms", supercell="supercells", system="a large thunderstorm system")
USUAL = 0.7             # mm/h: mean of the saved states with storms about
MOST = 6.0              # mm/h: mean over the area that new storms bring at most


def winds(z, u, v):
    """Of a mean column (m above ground, m/s): the 0-6 km shear, the mean wind of that layer and where a supercell
    goes (Bunkers)."""
    from stp import _at, _mean, right_mover
    z, u, v = (np.asarray(a, float)[:, None] for a in (z, u, v)); mu, mv = _mean(np, z, u, v, 0.0, 6000.0); cx, cy = right_mover(np, z, u, v)
    du, dv = float((_at(np, u, z, 6000.0) - u[0])[0]), float((_at(np, v, z, 6000.0) - v[0])[0]); sh = float(np.hypot(du, dv)); q = max(sh, 1e-6)
    return dict(shear=sh, dir=(du / q, dv / q), mean=(float(mu[0]), float(mv[0])), right=(float(cx[0]), float(cy[0])))


def found(rate, d, cape, shear):
    L, n = label(gaussian_filter(rate, 900.0 / d) > CORE); out = []
    if n == 0: return out, rate.copy()
    size = np.bincount(L.ravel(), minlength=n + 1); L[(size < max(3, 4e6 / d ** 2))[L]] = 0
    ids = [i for i in np.argsort(-size[1:]) + 1 if size[i] >= max(3, 4e6 / d ** 2)]
    if not ids: return out, rate.copy()
    far, (J, I) = distance_transform_edt(L == 0, return_indices=True); own = np.where(far * d <= 9000.0, L[J, I], 0)
    parts = {}
    for i in ids:
        j, k = np.nonzero(L == i); ln = 3.5 * np.sqrt(max(np.linalg.eigvalsh(np.cov(np.array([j, k], float)))[1], 0.1)) * d / 1e3 if len(j) > 2 else 0.0
        area, top = len(j) * d * d / 1e6, float(rate[j, k].max())
        if min(j.min(), k.min(), rate.shape[0] - 1 - j.max(), rate.shape[1] - 1 - k.max()) <= 1: ln *= 1.5; area *= 1.5
        if ln >= 45.0 and area >= 450.0: m = "system"
        elif cape < 400.0 and top < 40.0 or top < 20.0: m = "shower"
        elif shear >= 18.0 and cape >= 1000.0 and area >= 45.0 and top >= 45.0: m = "supercell"
        else: m = "storm"
        parts.setdefault(m, []).append(i)
    for m, i in parts.items(): out.append((m, np.where(np.isin(own, i), rate, 0.0), len(i)))
    return out, np.where(own > 0, 0.0, rate)


def shares(cape, shear, forced, h, now=()):
    """By water, what kind the new ones are: with little energy showers, without shear cells that rain themselves out,
    with it storms that last, and with hours or under large-scale rain they join into one large system."""
    if cape < 400.0: return dict(shower=1.0)
    s = np.clip((shear - 8.0) / 10.0, 0, 1); big = s * np.clip(0.08 + 0.06 * h + 0.4 * forced + (0.3 if "system" in now else 0.0), 0, 0.7)
    sup = (1 - big) * 0.6 * np.clip((shear - 15.0) / 8.0, 0, 1) * np.clip((cape - 800.0) / 1200.0, 0, 1)
    sh = (1 - big - sup) * np.clip(1.2 - cape / 1200.0, 0.1, 0.9); return dict(shower=sh, storm=1 - big - sup - sh, supercell=sup, system=big)


def _life(x):
    """Strength of a storm at the part x of its life: grows in the first fifth, holds, dies away."""
    return np.where((x < 0) | (x > 1), 0.0, np.clip(x / 0.2, 0, 1) * np.clip((1 - x) / 0.45, 0, 1))


FULL = 1 - 0.5 * 0.2 - 0.5 * 0.45


class Cell:
    def __init__(s, rng, mode, x, y, t0, v, shear):
        lf, top, a, b, light = MODE[mode]; f = np.exp(rng.normal(0, 0.35, 3)); s.mode, s.t0, s.life, s.light = mode, t0, lf * f[0], light
        s.top = min(top * f[1], 2.0 * top); s.a, s.b = a * f[2], b * f[2] ** 0.5; s.x, s.y = x, y
        s.v = (v[0] + rng.normal(0, 1.0), v[1] + rng.normal(0, 1.0)); sp = max(np.hypot(*s.v), 0.1)
        # a cell is drawn out along its way; a large system lies across the shear, its light rain behind it
        s.e = (s.v[0] / sp, s.v[1] / sp) if mode != "system" else (-shear[1], shear[0]); s.ph = rng.uniform(0, 6.283, 4); s.k = rng.uniform(0.7, 1.3, 4)

    def water(s): return 2 * np.pi * s.a * s.b * s.top * s.life * FULL * (0.72 if s.mode == "system" else 1.0) / (1 - s.light)      # km2 mm

    def stamp(s, F, t, d):
        """Its rain at t (h) added to F (mm/h). x, y in km from the south-west corner."""
        g = float(_life((t - s.t0) / s.life))
        if g <= 0: return
        km = d / 1e3; x, y = s.x + s.v[0] * 3.6 * (t - s.t0), s.y + s.v[1] * 3.6 * (t - s.t0); big = s.mode == "system"
        w = 5 * s.b if big else 1.8 * s.b; R = 2.6 * max(s.a * (1 if big else 1.8), w) + (0.8 * w if big else 0)
        i0, i1 = max(0, int((x - R) / km)), min(F.shape[1], int((x + R) / km) + 1); j0, j1 = max(0, int((y - R) / km)), min(F.shape[0], int((y + R) / km) + 1)
        if i1 <= i0 or j1 <= j0: return
        Y, X = np.meshgrid((np.arange(j0, j1) + 0.5) * km - y, (np.arange(i0, i1) + 0.5) * km - x, indexing="ij"); p = X * s.e[0] + Y * s.e[1]; q = -X * s.e[1] + Y * s.e[0]
        if big:
            sg = 1.0 if (-s.v[0] * s.e[1] + s.v[1] * s.e[0]) >= 0 else -1.0; q = q * sg
            q = q + 0.25 * s.a * (p / s.a) ** 2 + 2.0 * np.sin(p / 7.0 * s.k[0] + s.ph[0]); row = 0.72 + 0.55 * np.sin(p / 3.3 * s.k[1] + s.ph[1]) * np.sin(p / 5.1 * s.k[2] + s.ph[2])
            core = row * np.exp(-0.5 * (p / s.a) ** 2 - 0.5 * (q / s.b) ** 2); br = np.exp(-0.5 * (p / s.a) ** 2 - 0.5 * ((q + 0.8 * w) / w) ** 2); la, lb = s.a, w
        else:
            core = np.exp(-0.5 * (p / s.a) ** 2 - 0.5 * (q / s.b) ** 2); la, lb = 1.8 * s.a, 1.8 * s.b; br = np.exp(-0.5 * ((p - 0.7 * s.a) / la) ** 2 - 0.5 * (q / lb) ** 2)
        F[j0:j1, i0:i1] += g * s.top * (core + br * s.light / (1 - s.light) * (0.72 if big else 1.0) * s.a * s.b / (la * lb))


class Night:

    def __init__(s, rate, d, env, level, trend, seed):
        s.n, s.d, s.env, s.rng = rate.shape[0], d, env, np.random.default_rng(abs(int(seed)) % 2 ** 63); s.L = s.n * d / 1e3; s.cells = []; s.count = {}
        s.old, s.rest = found(rate, d, env["cape"], env["shear"]); s.kinds = {m: k for m, _, k in s.old}
        s.level, s.trend = level, trend

    def way(s, m):
        """m/s."""
        a, b = s.env["mean"], s.env["right"]; k, q = dict(supercell=(1.0, 0.5), system=(0.9, 0.1)).get(m, (0.95, 0.15)); return k * a[0] + q * (b[0] - a[0]), k * a[1] + q * (b[1] - a[1])

    def add(s, m, x, y, t0, v): s.count[m] = s.count.get(m, 0) + 1; s.cells.append(Cell(s.rng, m, x, y, t0, v, s.env["dir"]))

    def carried(s, t, feed=1.0):
        F = np.zeros((s.n, s.n))
        for m, r, _ in s.old:
            life = MODE[m][0] * (1.0 if m == "shower" else 0.4 + 0.6 * min(feed, 1.0)) * (1.3 if s.trend > 0.1 else 0.7 if s.trend < -0.3 else 1.0)
            a = np.exp(-(t / life) ** 1.5)
            if a < 0.02: continue
            v = s.way(m); J, I = np.mgrid[0:s.n, 0:s.n].astype(float); k = t * 3600.0 / s.d
            o = map_coordinates(r, [J - v[1] * k, I - v[0] * k], order=1, mode="constant", cval=0.0) if t > 0 else r
            b = (2.0 + 2.5 * t) * 1e3 * min(t / 0.5, 1.0) / s.d; F += a * (gaussian_filter(o, b, mode="constant") if b > 0.3 else o)
        return F

    def step(s, t0, t1, cape, forced, sun, more=0.0):
        e = s.env; sh = shares(cape, e["shear"], forced, 0.5 * (t0 + t1), s.kinds if t0 < 6 else ()); feed = cape / max(e["cape"], 200.0)
        lv = min(s.level, USUAL); lv += (s.level - lv) * np.exp(-t0 / 2.0)
        want = lv * np.exp(s.trend * 1.5 * (1 - np.exp(-t0 / 1.5))) * min(feed, 2.0) + 0.03 * min(cape / 1000.0, 3.0)
        want = 0.0 if cape < 60.0 else float(min(want * (0.45 + 0.55 * sun) * (1 + 1.5 * forced) + more, MOST)); H = t1 - t0
        for m, q in sh.items():
            if q * want <= 0.002: continue
            v = s.way(m); M = 25.0 if m != "system" else 60.0; lf = MODE[m][0]; dx, dy = v[0] * 3.6 * lf, v[1] * 3.6 * lf
            x0, x1 = -M - max(dx, 0), s.L + M - min(dx, 0); y0, y1 = -M - max(dy, 0), s.L + M - min(dy, 0); A = (x1 - x0) * (y1 - y0)
            one = MODE[m]; one = 2 * np.pi * one[2] * one[3] * one[1] * lf * FULL * (0.72 if m == "system" else 1.0) / (1 - one[4]) * 1.25; a = q * want * A / one       # born an hour
            for _ in range(s.rng.poisson(a * H)): s.add(m, s.rng.uniform(x0, x1), s.rng.uniform(y0, y1), s.rng.uniform(t0, t1), v)
            if t0 <= 0:
                for _ in range(s.rng.poisson(a * lf)):
                    b, x, y = s.rng.uniform(-lf, 0), s.rng.uniform(x0, x1), s.rng.uniform(y0, y1); g = 0.0 if m != "system" else 25.0
                    if not (-g < x - 3.6 * v[0] * b < s.L + g and -g < y - 3.6 * v[1] * b < s.L + g): s.add(m, x, y, b, v)
        F = np.zeros((s.n, s.n)); k = max(1, int(round(H * 3600.0 / SUB))); ts = t0 + (np.arange(k) + 0.5) * H / k; old = np.zeros_like(F)
        for t in ts:
            old += s.carried(t, feed) / k
            for c in s.cells: c.stamp(F, t, s.d)
        s.cells = [c for c in s.cells if c.t0 + c.life > t1];
        return old + F / k
