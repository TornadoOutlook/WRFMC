"""Continents of the large-scale weather. Version 1 is one fixed continent: mountains in the west, dry plains
in their lee, a warm sea in the south. Version 2 builds a different world from plates for every seed."""
import numpy as np

KM = 1e3


def _rand(seed, stream, n):
    """n uniforms in (0, 1) from splitmix64: the mod draws the same ones (synop/Land.java must stay the twin of this
    file)."""
    with np.errstate(over="ignore"):
        z = np.uint64(int(seed) & 0xFFFFFFFFFFFFFFFF) * np.uint64(0x9E3779B97F4A7C15) + np.uint64(stream) * np.uint64(0xD1342543DE82EF95) + (np.arange(1, n + 1, dtype=np.uint64)) * np.uint64(0x9E3779B97F4A7C15)
        z = (z ^ (z >> np.uint64(30))) * np.uint64(0xBF58476D1CE4E5B9); z = (z ^ (z >> np.uint64(27))) * np.uint64(0x94D049BB133111EB); z ^= z >> np.uint64(31)
    return ((z >> np.uint64(12)).astype(float) + 0.5) / 2.0 ** 52


class Land:
    def __init__(self, seed, L=8192e3, n=512):
        self.L, self.n, self.dx = L, n, L / n
        c = np.arange(n) * self.dx; w = lambda a: (a + L / 2) % L - L / 2
        X, Y = np.meshgrid(w(c), w(c)); X, Y = X / KM, Y / KM
        k = np.fft.fftfreq(n, 1.0 / n); l = np.arange(n // 2 + 1); kk = np.hypot(k[:, None], l[None]); kk[0, 0] = 1
        def noise(i, lo, hi, p):
            q = _rand(seed, i, 2 * kk.size).reshape((2,) + kk.shape)
            a = ((kk >= lo) & (kk <= hi)) * kk ** p * np.sqrt(-2 * np.log(q[0])) * np.exp(2j * np.pi * q[1])
            f = np.fft.irfft2(a, s=(n, n)); return f / f.std()
        j = 2 * _rand(seed, 9, 16) - 1; g2 = lambda p, a: np.exp(-(p / a) ** 2); sm = lambda a, b, v: (lambda t: t * t * (3 - 2 * t))(np.clip((v - a) / (b - a), 0, 1))
        q = lambda x, y, a, b: np.exp(-(w((X - x) * KM) / KM / a) ** 2 - (w((Y - y) * KM) / KM / b) ** 2)
        far = lambda x, y, a, b: 1.0 - np.sqrt((w((X - x) * KM) / KM / a) ** 2 + (w((Y - y) * KM) / KM / b) ** 2)
        rag, crest, along, table = noise(5, 24, 200, -1.5), noise(6, 14, 120, -1.1), noise(7, 3, 12, -1.0), noise(8, 4, 18, -1.4)
        rdg = np.exp(-np.abs(crest) / 0.45)
        # coasts: a large continent and a smaller one, a warm gulf in the south, great lakes, all with ragged edges
        s = np.maximum(far(100 + 150 * j[0], 500 + 100 * j[1], 2350, 2000), 0.8 * far(4150 + 200 * j[2], -500 + 500 * j[3], 950, 1500))
        s = s + 0.16 * noise(1, 3, 90, -1.9) + 0.35 * q(-1050, 300, 450, 1500) - 1.5 * q(350 + 200 * j[4], -1750 + 60 * j[5], 950, 520) + 0.45 * q(0, -250, 800, 550)
        s = s + 0.035 * rag * g2(s, 0.35)
        lake = q(850 + 200 * j[8], 850 + 150 * j[9], 420, 170); s = np.where((s > 0.1) & (lake * (1 + 0.9 * rag) > 0.95), -0.012, s)
        main = s > 0
        arc = np.hypot(X - 900 - 150 * j[10], Y + 2350) - 850; isl = 1.15 * g2(arc, 70) * g2(np.arctan2(Y + 2350, X - 900 - 150 * j[10]) - 0.25, 1.1) * sm(-0.2, 0.6, np.sin(9 * np.arctan2(Y + 2350, X - 900 - 150 * j[10]) + 3 * j[11])) * (0.75 + 0.35 * rag)
        for k_ in range(7): isl = np.maximum(isl, (1 - 0.09 * k_) * q(-2300 - 150 * k_ + 200 * j[12], -1900 + 95 * k_ + 200 * j[13], 55, 55) * (1 + 0.2 * rag))
        s = np.where(~main & (isl > 0.55), 0.10 * (isl - 0.55), s)
        ridge = -1050 + 120 * j[6] + 170 * np.sin(2 * np.pi * (Y / 2700 + j[7])); d = X - ridge; ns = 1 / (1 + np.exp(-(Y + 1500) / 150)) / (1 + np.exp((Y - 2300) / 200))
        hi = 0.55 + 0.45 * sm(-1.0, 1.0, along); wid = 190 + 90 * sm(-1.2, 1.2, table)
        hills = 60 + 260 * sm(0.0, 0.5, s) + 90 * noise(3, 4, 100, -1.3)
        m = ns * (g2(d, wid) * hi * (900 + 3000 * rdg) + 0.6 * g2(d + 520, 110) * hi * (500 + 2600 * rdg) + 1500 * np.where(d < 0, g2(d, 420), np.clip(1 - d / 900, 0, 1) ** 1.2) * (0.85 + 0.15 * hi))
        de = X - (1350 + 100 * j[14]) - 0.45 * (Y - 200); m = m + g2(de, 150) * g2(Y - 200, 900) * (150 + 1300 * rdg) * hi
        m = m + g2(w((X - 4250 - 200 * j[2]) * KM) / KM + 0.3 * Y, 200) * (500 + 2600 * rdg) * hi * (np.abs(w((X - 4150) * KM) / KM) < 1400)
        m = m + 700 * sm(0.5, 1.6, table) * sm(0.15, 0.5, s) * (1 - q(0, -250, 750, 600))
        m = m + rdg * 0.30 * np.maximum(m - 300, 0) + np.where(main, 0, 1500 * np.clip(isl - 0.55, 0, 1) / 0.45 * (1 + rdg))
        shore = 1 - np.exp(-np.maximum(s, 0) / 0.05)
        self.elev = np.minimum(np.where(s > 0, 5 + shore * np.maximum(m + hills, 20.0), -np.minimum(4000.0, 60 + 9000 * np.maximum(-s, 0))).astype(np.float32), 4200)
        lnd = 1 / (1 + np.exp(-s / 0.015))
        self.dry = lnd * ns * np.exp(-(np.where(d < 0, d / 500, np.maximum(d - 250, 0) / 330)) ** 2) * np.clip(1.15 - (Y + 200) / 3200, 0.35, 1.1)
        self.lnd = lnd; self.inner = lnd * np.clip(np.maximum(s, 0) / 0.35, 0, 1)
        self.cool = (1 - lnd) / (1 + np.exp((d + 250) / 120)) * np.exp(-((X + 1700) / 800) ** 2 - ((Y - 300) / 1300) ** 2)
        self.ridge = lnd * ns * np.exp(-(d / 260) ** 2)
        self._humidity(Y / 2500, noise(4, 5, 28, -1.6))

    def _humidity(self, north, patches):
        """Humidity the ground gives the air (log of the RH factor) and how fast (1/s)."""
        north = np.clip(north, -0.6, 1); lnd = self.lnd
        self.src = (1 - lnd) * (0.30 - 0.12 * north - 0.2 * self.cool) + lnd * (0.36 + 0.10 * patches) - 1.30 * self.dry
        self.rate = ((1 - lnd) / 1.3 + lnd / 6.0 + self.dry / 0.7) / 86400.0

    def at(self, a, x, y):
        gx, gy = np.asarray(x) / self.dx, np.asarray(y) / self.dx
        i, k = np.floor(gx).astype(int), np.floor(gy).astype(int); f, g = gx - i, gy - k; n = self.n; i0, i1, k0, k1 = i % n, (i + 1) % n, k % n, (k + 1) % n
        return (1 - f) * (1 - g) * a[k0, i0] + f * (1 - g) * a[k0, i1] + (1 - f) * g * a[k1, i0] + f * g * a[k1, i1]

    def heat(self, x, y, date):
        """K the air near the ground is warmer or colder than the same air over the sea, for season and time of
        day."""
        if date is None: return np.zeros(np.shape(x))
        se = np.cos(2 * np.pi * (date.timetuple().tm_yday - 200) / 365.25)
        i, d, _ = self.at(self.inner, x, y), self.at(self.dry, x, y), self.at(self.lnd, x, y)
        return -5.0 * self.at(self.cool, x, y) + i * 0.8 + d * (1.5 + 1.5 * se) + self.season(x, y, date) + self.sun(x, y, date)

    cur = None                   # Land2: the sea's currents, K

    def current(self, x, y):
        """K the sea is warmer (+) or colder than usual at its latitude: warm currents along the east coasts, cold
        ones along the west coasts, eddies between them. Strongest at 25-45 N."""
        if self.cur is None: return np.zeros(np.shape(x))
        p = np.abs(self.lat + ((np.asarray(y, float) + self.L / 2) % self.L - self.L / 2) / 111.2e3)
        return self.at(self.cur, x, y) * (0.35 + 0.65 * np.exp(-((p - 35.0) / 16.0) ** 2))

    lat = 45.0                   # degrees north of the middle; set by the owner
    climate = 1
    start = (1600.0, 1600.0)

    def set_climate(self, c):
        import re
        m = re.fullmatch(r"(\d+)(?:n(\d+)s(\d+))?", str(c)); self.climate = int(m[1]) if m else 1
        self.start = (max(1600.0, float(m[2])), max(1600.0, float(m[3]))) if m and m[2] else (1600.0, 1600.0)

    def far(self, y):
        """Share of the climate by latitude: 0 to 1600 km from the middle, 1 from 2400 km; Land.far."""
        y = np.asarray(y, float); n, s = self.start; w = lambda a: 800e3 if a == 1600 else 500e3
        s = np.clip(np.where(y > 0, (y - n * 1e3) / w(n), (-y - s * 1e3) / w(s)), 0, 1); return s * s * (3 - 2 * s)

    def _lat_of_season(self, y):
        """Degrees north that decide how far summer and winter lie apart."""
        if self.climate < 2: return self.lat
        from place import latitude
        s = self.far(y); return (1 - s) * self.lat + s * np.minimum(latitude(self.lat + np.asarray(y, float) / 111.2e3), 60.0)

    def season(self, x, y, date, sea=False):
        """K the air at sea level is warmer than in the mean of the year: at 45 N 13 K far inland in mid July (as in
        the Dakotas), 4.5 K at sea, in mid August; less towards the equator. sea: over the water itself."""
        if date is None: return np.zeros(np.shape(x))
        t = 2 * np.pi * date.timetuple().tm_yday / 365.25; c = lambda day: np.cos(t - 2 * np.pi * day / 365.25)
        lat = self._lat_of_season(y)
        if sea: return lat * 0.10 * c(228)
        l = self.at(self.lnd, x, y); return lat * (0.10 * ((1 - l) * c(228) + l * c(203)) + (0.06 * l + 0.19 * self.at(self.inner, x, y)) * c(200))

    def sun(self, x, y, date):
        """The part of heat() that comes and goes with the time of day: a deep warm layer in the afternoon, a shallow
        cool one at night."""
        c = np.cos(2 * np.pi * (date.hour + date.minute / 60.0 - 15.5) / 24); d, l = self.at(self.dry, x, y), self.at(self.lnd, x, y)
        return c * np.where(c > 0, 3.5 * l + 1.5 * d, 1.5 * l + 2.5 * d)


def _blur(a, r):
    """Three periodic running means over 2 r + 1 cells in both directions."""
    for _ in range(3):
        for ax in (0, 1):
            b = np.concatenate([np.take(a, range(-r - 1, 0), ax), a, np.take(a, range(r), ax)], ax); c = np.cumsum(b, ax)
            n = a.shape[ax]; a = (np.take(c, range(2 * r + 1, 2 * r + 1 + n), ax) - np.take(c, range(n), ax)) / (2 * r + 1)
    return a


class Land2(Land):
    """Version 2: another world for every seed."""
    # a tenth value, the ruggedness, only changes the ground of the game (Steer.rugged)
    SLIDERS = ("land", "size", "mountains", "islands", "lakes", "basins", "volcanoes", "plains", "peaks")
    LO, HI, STD = (0, 40, 0, 0, 0, 0, 0, 0, 0), (85, 250, 200, 200, 300, 200, 200, 200, 200), (0, 100, 100, 100, 100, 100, 100, 100, 100)

    def __init__(self, seed, L=8192e3, n=512, p=None):
        p = self.STD if p is None or len(p) < len(self.STD) else tuple(min(h, max(l, int(v))) for v, l, h in zip(p, self.LO, self.HI)); self.p = p
        lp, sz, mo, isn, lk, ba, vo, pn, pk = (v / 100.0 for v in p)
        self.L, self.n, self.dx = L, n, L / n
        km = self.dx / KM; l_ = L / KM; w = lambda a: (a + l_ / 2) % l_ - l_ / 2
        g2 = lambda p, a: np.exp(-(p / a) ** 2); sm = lambda a, b, v: (lambda t: t * t * (3 - 2 * t))(np.clip((v - a) / (b - a), 0, 1))
        k = np.fft.fftfreq(n, 1.0 / n); l = np.arange(n // 2 + 1); kk = np.hypot(k[:, None], l[None]); kk[0, 0] = 1
        def noise(i, lo, hi, p):
            q = _rand(seed, i, 2 * kk.size).reshape((2,) + kk.shape)
            a = ((kk >= lo) & (kk <= hi)) * kk ** p * np.sqrt(-2 * np.log(q[0])) * np.exp(2j * np.pi * q[1])
            f = np.fft.irfft2(a, s=(n, n)); return f / f.std()
        r = _rand(seed, 29, 160); c = np.arange(n) * km; X, Y = np.meshgrid(c, c)
        N = min(20, max(3, int((7 + int(r[0] * 7)) / sz ** 0.7 + 0.5))); share = lp if lp >= 0.05 else 0.27 + 0.15 * r[1]; big = r[2]
        wx, wy = noise(11, 2, 40, -1.6), noise(12, 2, 40, -1.6); Xw, Yw = X + 170 * wx, Y + 170 * wy
        px, py = l_ * r[10:10 + N], l_ * r[30:30 + N]; an = 2 * np.pi * r[50:50 + N]; sp = 0.3 + 0.7 * r[70:70 + N]; vx, vy = sp * np.cos(an), sp * np.sin(an); cr = 2 * r[90:90 + N] - 1
        D = np.stack([np.hypot(w(Xw - px[i]), w(Yw - py[i])) for i in range(N)]); D -= D.min(0)
        W = np.exp(-D / 75); W /= W.sum(0); V = np.exp(-D / (260 * np.sqrt(sz))); V /= V.sum(0)
        band = np.zeros((n, n)); wide = np.zeros((n, n))
        for i in range(N):
            for q in range(i):
                ex, ey = w(px[q] - px[i]), w(py[q] - py[i]); e = np.hypot(ex, ey) + 1e-9; conv = ((vx[i] - vx[q]) * ex + (vy[i] - vy[q]) * ey) / e
                if conv <= 0.05: continue
                f = min(1.0, conv / 0.7); o = 0.5 + 0.5 * np.sign(cr[i] - cr[q])
                band += 4 * W[i] * W[q] * f * (0.5 + W[i] * o + W[q] * (1 - o)); wide += 4 * V[i] * V[q] * f
        band, wide = np.minimum(band, 1.2), np.minimum(wide, 1.2)
        rag, crest, along, table = noise(5, 24, 200, -1.5), noise(6, 14, 120, -1.1), noise(7, 3, 12, -1.0), noise(8, 4, 18, -1.4); rdg = np.exp(-np.abs(crest) / 0.45)
        # continents: light plates, free noise (long waves: few large ones), and colliding edges, which are seldom
        # deep under water
        h = 0.80 * (V * cr[:, None, None]).sum(0) + (0.60 + 0.35 * big) * noise(1, max(1.0, 1 / sz), 4 / sz, -1.2) + (0.27 - 0.13 * big) * (0.5 + 0.5 * isn) * noise(2, 5, 90, -1.7) + 0.35 * band + 0.035 * rag
        pan = min(1.0, max(0.0, (sz - 2.0) / 0.5)) * min(1.0, max(0.0, 1 - isn / 0.3))
        if pan > 0: h = h + 0.9 * pan * (np.cos(2 * np.pi * (X / l_ - r[130])) + np.cos(2 * np.pi * (Y / l_ - r[131])))
        t = np.sort(h.ravel())[int((1 - share) * h.size)]; s = 0.45 * (h - t); main = s > 0
        isl = np.where(main, 0, np.sqrt(isn) * band * sm(-0.4, 0.8, along) * (0.75 + 0.4 * rag))
        z = _rand(seed, 30, 512); va = _rand(seed, 31, 3600)
        for i in range(min(8, int((2 + int(3 * r[3])) * (0.5 * isn + 0.5 * vo) + 0.5))):
            hx, hy, a = l_ * z[i], l_ * z[8 + i], 2 * np.pi * z[16 + i]
            for q in range(7): isl = np.maximum(isl, np.where(main, 0, (1 - 0.09 * q) * g2(w(X - hx - 150 * q * np.cos(a)), 55) * g2(w(Y - hy - 150 * q * np.sin(a)), 55) * (1 + 0.2 * rag)))
        s = np.where(~main & (isl > 0.55), 0.10 * (isl - 0.55), s)
        hi = 0.55 + 0.45 * sm(-1.0, 1.0, along); lake = (lk > 0) & (s > 0.10) & (table < -1.3 + 0.3 * lk) & (rag > max(0.0, 2.0 - 0.7 * lk) + 0.5 * wide); s = np.where(lake, -0.012, s)
        old = sm(0.7, 1.3, noise(9, 2, 7, -0.8)) * g2(noise(10, 2, 14, -1.2), 0.22)
        m = mo * (band * hi * (900 + 3200 * rdg) + 1300 * wide * (1 - 0.35 * r[4]) * (0.75 + 0.25 * hi) + old * (150 + 1300 * rdg) * hi + 700 * sm(0.5, 1.6, table) * sm(0.1, 0.4, s))
        low = 1 - np.minimum(1, 1.5 * band); flat_ = low * sm(1.6 - 0.8 * pn, 2.2 - 0.8 * pn, noise(13, 1, 7, -1.0)) if pn > 0 else 0.0 * low
        m = m * (1 - 0.85 * flat_) - 550 * ba * low * sm(0.6, 1.5, noise(14, 2, 9, -1.0)) * sm(0.08, 0.25, s)
        # volcanoes along the ranges and alone on the plains, and lone massifs
        def cone(x, y, rad, top, rough):
            w_ = int(3 * rad / km) + 1; i, j = int(x / km), int(y / km); ii, jj = np.arange(i - w_, i + w_ + 1), np.arange(j - w_, j + w_ + 1); at_ = np.ix_(jj % n, ii % n)
            m[at_] += top * np.exp(-((ii[None] * km - x) ** 2 + (jj[:, None] * km - y) ** 2) / rad ** 2) * (1 - rough + 1.3 * rough * rdg[at_])
        for i in range(int(600 * vo)):
            x, y = l_ * va[3 * i], l_ * va[3 * i + 1]
            if band[int(y / km), int(x / km)] > 0.55 and main[int(y / km), int(x / km)]: cone(x, y, 24 + 14 * va[3 * i + 2], 900 + 1500 * va[3 * i + 2], 0.0)
        for i in range(int(6 * vo)): cone(l_ * z[24 + i], l_ * z[36 + i], 24 + 16 * z[48 + i], 1500 + 1800 * z[60 + i], 0.0)
        for i in range(int(10 * pk)): cone(l_ * z[432 + i], l_ * z[452 + i], 30 + 45 * z[472 + i], 1100 + 1700 * z[492 + i], 0.6)
        m = m + rdg * 0.30 * np.maximum(m - 300, 0) + np.where(main, 0, 1500 * np.clip(isl - 0.55, 0, 1) / 0.45 * (1 + rdg))
        hills = 60 + (260 * sm(0.0, 0.4, s) + 90 * noise(3, 4, 100, -1.3)) * (1 - 0.6 * flat_); shore = 1 - np.exp(-np.maximum(s, 0) / 0.04)
        el = np.minimum(np.where(s > 0, 5 + shore * np.maximum(m + hills, 20.0), -np.minimum(4000.0, 60 + 9000 * np.maximum(-s, 0))), 1e5); el = np.where(el > 3000, 3000 + 1400 * (1 - np.exp(-(el - 3000) / 1400)), el)
        # the start: low ground inland, high ground 500-1100 km to the west, sea 500-1300 km to the south and
        # southeast
        land = (el > 0).astype(float); high = _blur(np.clip((el - 700) / 900, 0, 1), 6); sea = _blur(1 - land, 10); near = _blur(land, 8); broad = _blur(land, 24); flat = _blur(np.clip((el - 450) / 500, 0, 1), 6)
        ro = lambda a, dx, dy: np.roll(a, (-int(round(dy / km)), -int(round(dx / km))), (0, 1))
        sc = (np.maximum(ro(high, -600, 0), ro(high, -900, 0)) + 0.5 * ro(high, -750, 450) + 0.5 * ro(high, -750, -350) + np.maximum(ro(sea, 0, -750), ro(sea, 200, -1050)) + 0.7 * ro(sea, 500, -800)
              + 0.6 * ro(near, 0, 500) + 0.5 * ro(near, 500, 100) - 2.0 * flat - 9 * np.clip(0.98 - near, 0, 1) + 1.5 * np.minimum(broad, 0.7) - 9 * (el < 40))
        at = int(np.argmax(sc)); iy, ix = divmod(at, n); self.score = float(sc.ravel()[at]); mv = lambda a: np.roll(a, (-iy, -ix), (0, 1))
        el, s, rdg, band = mv(el), mv(s), mv(rdg), mv(band); y = w(c)[:, None] + 0 * X; self.elev = el.astype(np.float32)
        # climate: air dried over land and mountains on its way from the west (from the east in the tropics), and from
        # the south towards the northeast
        lnd = 1 / (1 + np.exp(-s / 0.012)); hp = np.maximum(el, 0); ls = np.exp(-km * lnd * (1 / 1500 + (hp / 1800) ** 2 / 250)); ga = 1 - np.exp(-km * (1 - lnd) / 350)
        def march(step):
            q = np.ones(n); out = np.zeros((n, n))
            for i in range(2 * n): q = step(q, i % n, out)
            return out
        def west(q, i, o): q = (q + (1 - q) * ga[:, i]) * ls[:, i]; o[:, i] = q; return q
        def east(q, i, o): i = n - 1 - i; q = (q + (1 - q) * ga[:, i]) * ls[:, i]; o[:, i] = q; return q
        def south(q, i, o):
            if i % 2: q = np.roll(q, 1)
            q = (q + (1 - q) * ga[i]) * ls[i]; o[i] = q; return q
        tr = 1 - sm(-1900, -1100, y); hum = 1 - (1 - 0.7 * ((1 - tr) * march(west) + tr * march(east))) * (1 - 0.95 * march(south)); hum = _blur(hum, 4)
        self.dry = np.clip(lnd * (1 - sm(0.28, 0.72, hum)) * np.clip(1.15 - (y + 200) / 3200, 0.35, 1.1), 0, 1.1)
        shade = np.zeros((n, n)); q = np.zeros(n)
        for i in range(2 * n): c_ = n - 1 - i % n; q = np.maximum(q * np.exp(-km / 550), lnd[:, c_]); shade[:, c_] = q
        self.cool = _blur((1 - lnd) * np.maximum(shade - 0.2, 0) / 0.8, 3) * (1 - lnd) * g2(y - 300, 1300)
        def side(step, reach):
            q = np.zeros(n); o = np.zeros((n, n))
            for i in range(2 * n): c_ = step * i % n; q = np.maximum(q * np.exp(-km * (1 - lnd[:, c_]) / reach), lnd[:, c_]); o[:, c_] = q
            return o
        big_ = np.clip(4 * _blur(lnd, 30) - 0.2, 0, 1); wa_, co_ = _blur(side(1, 900) * big_, 3), _blur(side(-1, 500) * big_, 3); sea_ = 1 - lnd
        cu = 5.5 * wa_ - 5.0 * co_ + (0.5 + 0.9 * wa_) * mv(noise(15, 8, 36, -1.9)) + 0.9 * mv(noise(16, 3, 10, -1.0))
        self.cur = np.clip(cu - (cu * sea_).sum(1, keepdims=True) / np.maximum(sea_.sum(1, keepdims=True), 1.0), -5.0, 5.0)                       # the latitude's mean stays
        self.lnd = lnd; self.inner = lnd * np.clip(2.2 * (_blur(lnd, 12) - 0.5), 0, 1); self.ridge = lnd * np.clip(band * mv(hi), 0, 1)
        self._humidity(y / 2500, mv(noise(4, 5, 28, -1.6)))

