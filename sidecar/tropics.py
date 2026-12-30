"""Tropical weather for the large-scale model: a belt of rising, rainy air that follows the sun, and easterly
waves that bring wet days every 3 to 5 days. Both depend only on the seed and the date."""
import numpy as np

DAY = 86400.0


class Tropics:
    def __init__(self, seed, n, L, lat, y0, dry=0.0, land=0.0):
        """lat, y0: a latitude and its outer y; dry, land: 0..1 on the outer grid."""
        r = np.random.default_rng((int(seed) * 5231 + 77) & 0xFFFFFFFF); self.n, self.L, self.dx = n, L, L / n
        half = 0.5 * L; d = (np.arange(n) * self.dx - y0 + half) % L - half; self.p = (lat + d / 111.2e3)[:, None]        # degrees north
        self.edge = np.sin(0.5 * np.pi * np.clip((half - np.abs(d)) / 500e3, 0, 1))[:, None] ** 2
        self.x = np.arange(n)[None] * self.dx; self.y = np.arange(n)[:, None] * self.dx; self.dry, self.land = dry, land
        # waves: number round the world, m/s to the west, phase, strength, days in which it swells and fades, its
        # phase
        self.waves = [(k, c * r.uniform(0.92, 1.08), r.uniform(0, 2 * np.pi), a, r.uniform(9, 17), r.uniform(0, 2 * np.pi)) for k, c, a in
                      ((3, 8.0, 0.8), (4, 7.2, 1.0), (4, 6.4, 0.7), (5, 6.2, 0.7))]
        # clusters of storms: 400-1600 km, carried west a little slower than the waves, each lasting a day or two
        self.cl = []
        for _ in range(26):
            k = 5.0 + 15.0 * r.uniform() ** 1.6; q = r.uniform(0, 2 * np.pi)
            self.cl.append((round(k * np.cos(q)), round(k * np.sin(q)), r.uniform(0, 2 * np.pi), r.choice([-1, 1]) * r.uniform(0.6, 1.6)))
        q = 2 * np.pi / L; self.cx = [np.exp(1j * q * a * self.x) for a, *_ in self.cl]; self.cy = [np.exp(1j * q * b * self.y) for _, b, *_ in self.cl]

    @staticmethod
    def sun(doy): return float(np.cos(2 * np.pi * (doy - 222) / 365.25))            # the sea's warmth, 10 August

    def fields(self, t, doy):
        p, L, q = self.p, self.L, 2 * np.pi / self.L; s = self.sun(doy); mid = 8.0 + 4.0 * s + 3.0 * s * self.land; wid = 5.0
        belt = np.exp(-0.5 * ((p - mid) / np.where(p > mid, wid, 6.0)) ** 2) * self.edge
        A = 2.1 + 0.7 * s; c = 11.0 + 3.0 * s; m = np.exp(-0.5 * ((p - c) / 5.5) ** 2) * self.edge * (0.5 + 0.5 * np.tanh((27.0 - p) / 2.0))
        z = np.zeros((1, self.n), complex); vz = np.zeros((1, self.n)); rise = np.zeros((1, self.n))
        for k, cp, ph, a, per, ph2 in self.waves:
            a = a * (1.0 + 0.6 * np.sin(2 * np.pi * t / (per * DAY) + ph2)); e = a * np.exp(1j * (q * k * (self.x + cp * t) + ph)); z = z + e / (q * k); vz = vz + np.real(e); rise = rise + a * np.cos(q * k * (self.x + cp * t) + ph + 0.5)
        ps = A * m * np.imag(z); sh = np.array([-0.25, 1.0])[:, None, None]       # v = d psi / dx = A m Re(e): from the south behind the trough
        v = A * m * vz; u = -np.gradient(ps, self.dx, axis=0)
        g = sum(np.real(cx * cy * np.exp(1j * (f + o * 2 * np.pi * t / (1.5 * DAY) + q * a * 5.5 * t))) for (a, b, f, o), cx, cy in zip(self.cl, self.cx, self.cy)) / np.sqrt(len(self.cl) / 2)
        x = 0.65 * rise + 0.7 * g; many = 0.92 * np.exp(1.4 * x - 0.5 * 1.4 ** 2 * (0.65 ** 2 * 1.5 + 0.7 ** 2)); many = 8.0 * np.tanh(many / 8.0)
        wet = belt * (1.0 - 0.85 * np.clip(self.dry * self.land, 0, 1)); up = 5.5e-3 * wet
        return dict(psi=sh * ps, u=sh * u, v=sh * v, w=up * many - 1.5e-3 * belt, rain=0.30 * wet * many, hum=0.11 * m * np.tanh(1.1 * x))
