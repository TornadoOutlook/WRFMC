"""Couples the large-scale model (synoptic.py) to the local ArWen domains: turns its fields at the player into
vertical profiles of wind, temperature and humidity, and feeds the outer edges."""
import copy
import io, os, threading, time
from datetime import datetime

import numpy as np

import env
from synoptic import Synoptic
import sounding as SC

DAY = 86400.0
VERSION = 3


def shape_theta(z):
    """Vertical shape of the outer temperature anomaly (1 in the troposphere, 0 in the stratosphere)."""
    zt = SC.Z_TROP
    return np.interp(z, [0.0, zt - 4300.0, zt - 300.0, 1e6], [1.0, 1.0, 0.0, 0.0])


def w_profile(z_msl, z_agl, w_mid, w_ek):
    """Vertical motion profile: QG ascent peaking at 5 km, Ekman pumping ramped in over the lowest km."""
    zt = SC.Z_TROP - 1300.0  # 10 km at the default tropopause
    wq = w_mid * np.where(z_msl < zt, np.sin(np.pi * np.clip(z_msl, 0, zt) / zt), 0.0)
    return wq + w_ek * np.clip(z_agl / 1000.0, 0.0, 1.0) * np.where(z_msl < zt, 1.0, 0.0)


JET_Z = [0.0, 1000.0, 2500.0, 5000.0, 7500.0, 9500.0, 10500.0, 12000.0, 14000.0, 20000.0]
JET_G = [-0.2, -0.15, 0.0, 0.35, 1.0, 1.45, 1.55, 1.25, 0.85, 0.6]
T_ON, T_MAX = 22.0, 36.0
WARM_ADV = 0.4 / 3600.0


_JET = None


def jet_shape(z):
    global _JET
    if _JET is None:
        from scipy.interpolate import PchipInterpolator
        _JET = PchipInterpolator(JET_Z, JET_G, extrapolate=False)
    zz = np.clip(SC.warp_jet(z), JET_Z[0], JET_Z[-1])
    return _JET(zz)


def friction(land, ridge, hour, x, y, t, seed, L=8192e3):
    """How the ground slows and turns the wind of the lowest km, for wind_profile()."""
    h = float(hour) % 24.0; r = lambda a, b: float(np.clip((h - a) / (b - a), 0.0, 1.0))
    night = (1.0 - r(5.5, 9.0) if h < 12.0 else r(18.0, 25.0)) if h >= 1.0 else r(-7.0, 1.0); noon = float(np.clip(1.0 - abs(h - 14.0) / 4.0, 0.0, 1.0))
    land = np.asarray(land, float); n, d = night * land, noon * land; sea = 1.0 - land
    rng = np.random.default_rng((int(seed) * 6007 + 41) & 0xFFFFFFFF); x, y = np.asarray(x, float), np.asarray(y, float); q = 2 * np.pi / L; f = []
    for _ in range(3):
        g = 0.0
        for _ in range(8):
            k = 2 * np.pi * rng.uniform(); m = rng.uniform(4.0, 11.5); g = g + np.cos(q * (round(m * np.cos(k)) * x + round(m * np.sin(k)) * y) + rng.uniform(0, 2 * np.pi) + t * 2 * np.pi / (rng.choice([-1, 1]) * rng.uniform(1.2, 3.0) * 86400.0))
        f.append(0.5 * g)
    b, j, s = f; k = 1.0 - 0.45 * sea
    return dict(fr_slow=0.55 - 0.22 * sea + 0.07 * n - 0.08 * d + 0.06 * ridge + 0.05 * s, fr_deep=350.0 - 120.0 * n + 80.0 * d - 60.0 * sea,
                fr_back=k * (22.0 + 8.0 * n - 4.0 * d + 8.0 * ridge + 13.0 * b), fr_top=1200.0 - 450.0 * n,
                fr_jet=0.10 * j * (1.0 - 0.4 * sea), fr_night=0.17 * n * (1.0 + 0.4 * j))


def wind_profile(s, z_msl, z_agl):
    """Wind profile from an outer sample (scalars, or (ny, nx) maps with z broadcast against them)."""
    u1, v1, u2, v2 = s["u1"], s["v1"], s["u2"], s["v2"]
    du, dv = u1 - u2, v1 - v2
    t = np.hypot(du, dv); r = T_MAX - T_ON
    k = np.where(t > T_ON, (T_ON + r * np.tanh((t - T_ON) / r)) / np.maximum(t, 1e-6), 1.0)
    g = jet_shape(z_msl)
    wa = np.clip(s.get("adv_theta", 0.0) / WARM_ADV, -0.5, 1.0)
    ph = np.radians(-20.0 + 40.0 * wa) * 0.5 * (1.0 + np.cos(np.pi * np.clip(np.asarray(z_msl, dtype=float) / (SC.Z_TROP - 1300.0), 0.0, 1.0)))
    cr, sr = np.cos(ph), np.sin(ph)
    u = u2 + (du * cr - dv * sr) * k * g
    v = v2 + (du * sr + dv * cr) * k * g
    za = np.asarray(z_agl, dtype=float)
    sc = 1.0 - 0.5 * np.exp(-za / 350.0)
    sc = sc + 0.25 * np.maximum(wa, 0.0) * np.exp(-((za - 800.0) / 400.0) ** 2)
    a = np.radians(45.0 + 25.0 * wa) * np.clip(1.0 - za / 1200.0, 0.0, 1.0) ** 1.3
    if "fr_back" in s:
        sc = 1.0 - s["fr_slow"] * np.exp(-za / s["fr_deep"]) + (0.25 * np.maximum(wa, 0.0) + s["fr_jet"]) * np.exp(-((za - 800.0) / 400.0) ** 2) \
            + s["fr_night"] * np.exp(-((za - 450.0) / 280.0) ** 2)
        a = np.radians(s["fr_back"]) * np.clip(1.0 - za / s["fr_top"], 0.0, 1.0) ** 1.3 \
            + np.radians(30.0 * wa) * np.clip(1.0 - za / 3000.0, 0.0, 1.0)                 # thermal wind: warm advection veers up to 3 km
    ca, sa = np.cos(a), np.sin(a)
    tu, tv = SC.wind_texture(z_msl)                       # ~600 m wiggles (sounding.py texture)
    return env.wind(sc * (u * ca - v * sa) + tu, sc * (u * sa + v * ca) + tv, z_agl)


def rh_shape(za):
    """World RH profile relative to the surface value, by height above ground (m)."""
    return np.interp(za, [0, 1000, 1500, 3000, 6000, 10000, 15000], [1, .97, .8, .75, .65, .5, .2])


class MoistBands:
    """It shapes the initial humidity and the inflow edges, so the outer model feeds humidity contrasts (moist tongues
    that saturate into cloud decks, dry slots) instead of one uniform airmass. Persists across domain rebuilds."""

    def __init__(self, seed, n=7):
        rng = np.random.default_rng((int(seed) * 7919 + 13) & 0xFFFFFFFF)
        lam = np.exp(rng.uniform(np.log(40e3), np.log(160e3), n)); ang = rng.uniform(0, 2 * np.pi, n)
        self.seed = seed
        self.kx = 2 * np.pi / lam * np.cos(ang); self.kz = 2 * np.pi / lam * np.sin(ang)
        self.ph = rng.uniform(0, 2 * np.pi, n)
        self.om = rng.uniform(-1.0, 1.0, n) * 2 * np.pi / (36 * 3600.0)
        self.dx = self.dz = 0.0; self.t = 0.0; self.steer = (0.0, 0.0); self.last = None

    def advance(self, now, u, v):
        if self.last is not None and now > self.last:
            dt = now - self.last
            self.dx += self.steer[0] * dt; self.dz -= self.steer[1] * dt; self.t += dt
        self.last = now; self.steer = (float(u), float(v))

    def field(self, X, Z, za, lag=0.0, xp=np):
        """Log-RH multiplier at world X (east) / Z (south) metres (ny, nx) and heights above ground za (nz, ny, nx),
        lag seconds after the last advance."""
        dx = self.dx + self.steer[0] * lag; dz = self.dz - self.steer[1] * lag; t = self.t + lag
        p = xp.zeros(X.shape, xp.float64)
        for kx, kz, ph, om in zip(self.kx, self.kz, self.ph, self.om):
            p += xp.cos(kx * (X - dx) + kz * (Z - dz) + ph + om * t)
        p = xp.clip(p / np.sqrt(len(self.kx) / 2.0), -2.0, 2.0)
        amp = xp.interp(za, xp.asarray([0.0, 1500.0, 2500.0, 7000.0, 10000.0]), xp.asarray([0.06, 0.175, 0.4, 0.4, 0.2]))
        return amp * p[None]


def qsat(t, p):
    es = 611.2 * np.exp(17.67 * (t - 273.15) / (t - 29.65))
    return 0.622 * es / np.maximum(p - es, 1.0)


def near_surface_share(z, land=0.0, anom=0.0):
    """Share of the outer airmass anomaly the starting air gets: half below 1 km, all of it from 3 km up."""
    lo = 0.5 + 0.8 * np.asarray(land, float); lo = np.where(np.asarray(anom) < 0, np.maximum(lo, 0.85), lo); return lo + (1.0 - lo) * np.interp(z, [1000.0, 3000.0], [0.0, 1.0])


def mixed_rh(rh, za, t, p, top=0.88):
    """Not beyond RH top, or every sky would be overcast."""
    q = qsat(t, p); w = np.clip((1900.0 - za) / 900.0, 0.0, 1.0); m = np.minimum(rh[0] * q[0] * (1.0 - 0.17e-3 * np.clip(za, 0, None)) / q, np.maximum(top, rh[0]))
    return np.maximum(rh, rh + w * (m - rh))


def soft_anom(x, warm=(2.5, 5.5), cold=(3.5, 7.0)):
    x = np.asarray(x, float); lin = np.where(x > 0, warm[0], cold[0]); cap = np.where(x > 0, warm[1], cold[1])
    a = np.abs(x); r = np.maximum(a - lin, 0.0) / (cap - lin)
    return np.sign(x) * (np.minimum(a, lin) + (cap - lin) * r / (1.0 + r))


def season_amp(doy): return 0.9 + 0.35 * float(np.cos(2 * np.pi * (doy - 35) / 365.25))


class SynopticDriver:
    """Owns the outer model, its clock, persistence and the profiles handed to the sidecar."""

    def __init__(self, seed, path, log=print, spin_days=50.0, theta_scale=0.8, lat=45.0, date=None, world=None, land=2, terrain_land=False, sliders=None, after=None, climate=1):
        # land: weather over continents (version of land.py), 0: the random seas and dry interiors of before;
        # terrain_land: the game's terrain is that land
        self.climate = climate
        self.after = after
        self.land_v, self.use_land, self.terrain_land, self.sliders = int(land), bool(land), bool(terrain_land), sliders; self.at_player = 0.0
        self.world = int(seed if world is None else world)
        self.date = date
        self.eml = None
        self.moist = None
        self.seed, self.path, self.log, self.lat = int(seed), path, log, float(lat)
        self.spin_days, self.theta_scale = spin_days, theta_scale
        self.model = None; self.ready = threading.Event(); self.lock = threading.RLock()
        self.s = None; self.last_save = 0.0; self.past = []     # past: (t, qh) every 3 h and before each jump
        rng = np.random.default_rng((self.seed * 7919 + 17) & 0xFFFFFFFF)
        self.L = 8192e3
        self.off = rng.uniform(0, self.L, 2)
        threading.Thread(target=self._start, daemon=True, name="synoptic").start()

    # Season
    @property
    def amp(self):
        d = self.date() if self.date is not None else None
        return 1.0 if d is None else season_amp(d.timetuple().tm_yday)

    def _doy(self):
        d = self.date() if self.date is not None else None
        return 80.0 if d is None else float(d.timetuple().tm_yday)

    def _version(self): return VERSION + (100 if self.use_land else 0)

    # Moist and dry air masses
    @property
    def land(self):
        """The synoptic world's continents (land.py), placed by the world seed: a new scenario keeps them."""
        if getattr(self, "_land", None) is None:
            from land import Land, Land2
            self._land = Land2(self.world, self.L, p=self.sliders) if self.land_v >= 2 else Land(self.world, self.L)
            self._land.lat = self.lat; self._land.set_climate(self.climate)
        return self._land

    def _source(self):
        """On the outer grid: the humidity the ground gives the air (warm sea moist, high plains and desert dry) and
        how fast (1/s)."""
        if getattr(self, "_src", None) is None:
            n = self.model.n; x, y = np.meshgrid(np.arange(n) * self.model.dx - self.off[0], np.arange(n) * self.model.dx - self.off[1])
            g = self.land; self._src = (g.at(g.src, x, y), g.at(g.rate, x, y))
        return self._src

    def _moist_at(self, x, y, wx, wz):
        """Humidity factor (log) of the air mass at outer places x, y = world places wx, wz."""
        if self.vapour: return self._vapour_factor(x, y, wx, wz)
        m = self.model._bilin(self.moist, x, y)
        return m + self._season_moist() - self.at_player if self.use_land else m + self._ground(wx, wz)

    # Worlds whose terrain is the continents
    @property
    def vapour(self): return self.use_land and self.terrain_land

    def _tau_mean(self):
        """The outer temperature's mean along each latitude (as tau, n x n)."""
        m = self.model; key = (id(m), m.t)
        if getattr(self, "_tkey", None) != key: self._tm = m.tau.mean(1, keepdims=True) + (m.tm if m._te is not None else 0.0); self._tkey = key
        return self._tm

    def _place_air(self, wx, wy):
        import place
        g = self.land; d = self.date() if self.date is not None else None; f = g.at(g.lnd, wx, wy); t = place.sea_level_t(g, self.lat, wx, wy)
        rh = place.ground_rh(g, t, wx, wy); t = np.clip(273.15 + t + f * g.season(wx, wy, d) + (1 - f) * g.season(wx, wy, d, sea=True), 250.0, 305.0)
        return t, rh, np.clip(g.at(g.elev, wx, wy), 0.0, 5500.0), f, np.clip(g.at(g.dry, wx, wy), 0.0, 1.0)

    def _warmth(self, tau, inner): a = soft_anom(self.theta_scale * self.amp * tau * self.model.Tc); return a * near_surface_share(0.0, inner, a)

    def _vapour_factor(self, x, y, wx, wz):
        """The factor (log) that makes air_rh() give the vapour's humidity at this place, less the ground's part the
        callers add (player_at)."""
        m = self.model; g = self.land; wy = -np.asarray(wz, float); t, r0, e, f, dry = self._place_air(wx, wy)
        tg = t + self._warmth(m._bilin(m.tau - self._tau_mean(), x, y), g.at(g.inner, wx, wy)) - 6.0e-3 * e
        T = self._trop(); hum = 0.0 if T is None else m._bilin(T["hum"], x, y)              # moist air around a wave's rain, drier air between
        rh = np.clip((1.0 + hum) * m._bilin(self.moist, x, y) * np.exp(-e / 3000.0) / qsat(tg, 1e5 * np.exp(-e / 8400.0)), 0.12, 0.845)
        room = np.maximum(0.86 - r0, 0.03); up = np.log1p(-room * np.log1p(-np.clip((rh - r0) / room, 0.0, 0.97)) / r0)
        return np.where(rh > r0, up, np.log(rh / r0)) - 0.8 * g.at(g.dry, wx, wy) - self.at_player

    def eml_at(self, wx, wz):
        """K/km the lapse of the middle troposphere is steeper (+) here than elsewhere: elevated mixed layers. None in
        worlds without them."""
        if not self.vapour or self.eml is None: return None
        x, y = self.outer_xy(wx, wz)
        with self.lock: return self.model._bilin(self.eml, x, y)

    tropics = True

    def _trop(self):
        """A new scenario has other waves."""
        m = self.model; d = self.date() if self.date is not None else None
        if not self.tropics or m.belt is None or d is None: return None
        t = (d - datetime(2000, 1, 1)).total_seconds(); key = (self.seed, m.n, round(t / 900.0)); c = getattr(self, "_trp", None)
        if c is None or c[0] != key:
            if c is None or c[0][:2] != key[:2]:
                from tropics import Tropics
                x, y = np.meshgrid(np.arange(m.n) * m.dx - self.off[0], np.arange(m.n) * m.dx - self.off[1]); g = self.land
                q = Tropics(self.seed, m.n, self.L, m.belt[0], m.belt[1], np.clip(g.at(g.dry, x, y), 0, 1), np.clip(g.at(g.lnd, x, y), 0, 1))
            else: q = c[2]
            c = self._trp = (key, q.fields(t, d.timetuple().tm_yday), q)
        return c[1]

    def _vapour_step(self, sec, dt):
        from scipy.ndimage import map_coordinates
        m = self.model; n = m.n; d = self.date() if self.date is not None else None; key = (n, None if d is None else d.timetuple().tm_yday)
        if getattr(self, "_vkey", None) != key:
            x, y = np.meshgrid(np.arange(n) * m.dx - self.off[0], np.arange(n) * m.dx - self.off[1]); y = (y + self.L / 2) % self.L - self.L / 2; t, r0, e, f, dry = self._place_air(x, y); g = self.land
            wet = air_rh(r0, dict(moist=(0.36 + self._season_moist() + 0.6 * np.clip((t - 283.0) / 8.0, 0.0, 1.0)) * (1 - dry), rh_top=0.86)); q0 = qsat(t, 1e5)
            S = q0 * (f * wet + (1 - f) * 0.82); R = ((1 - f) / 0.8 + f / 3.0 + f * dry / 2.5) / DAY
            hot = f * np.clip(0.75 * dry + 0.6 * np.clip(e / 2000.0, 0.0, 1.0), 0.0, 1.0) * np.clip((t - 6.5e-3 * e - 278.0) / 15.0, 0.0, 1.0)
            EM = -0.6 + 2.6 * hot; self._vsrc = S, R, t, e, g.at(g.inner, x, y), EM, (0.25 + 0.9 * hot) / DAY; self._vkey = key
        S, R, t, e, inner, EM, RE = self._vsrc
        if self.eml is None or self.eml.shape != (n, n): self.eml = np.array(EM)
        if self.moist is None or self.moist.shape != (n, n): self.moist = np.array(S)
        ta = t + self._warmth(m.tau - self._tau_mean(), inner); full = np.minimum(0.86 * qsat(ta + 4.0 * (inner <= 0), 1e5), 0.95 * qsat(ta - 6.0e-3 * e, 1e5 * np.exp(-e / 8400.0)) * np.exp(e / 3000.0))
        lo = 1.15, -0.15
        u = lo[0] * (m.U2 + m.uv[0, 1]) + lo[1] * (m.U1 + m.uv[0, 0]); v = lo[0] * m.uv[1, 1] + lo[1] * m.uv[1, 0]
        u, v = 0.94 * u - 0.34 * v, 0.34 * u + 0.94 * v; J, I = np.mgrid[0:n, 0:n].astype(float)
        k = 1.0 + 0.4 * np.clip(v / 10.0, 0.0, 1.0); u, v = u * k, v * k
        u3 = 0.8 * (m.U2 + m.uv[0, 1]) + 0.2 * (m.U1 + m.uv[0, 0]); v3 = 0.8 * m.uv[1, 1] + 0.2 * m.uv[1, 0]          # 3.5 km
        w = np.asarray(m.w_true) * self.amp ** 2; T = self._trop()
        if T is not None:
            a = self.amp; lu, lv = (lo[0] * T[c][1] + lo[1] * T[c][0] for c in "uv"); u, v = u + lu / a, v + lv / a; u3, v3 = (q + (0.8 * T[c][1] + 0.2 * T[c][0]) / a for q, c in ((u3, "u"), (v3, "v"))); w = w + T["w"]
        wz = np.clip(w, -0.04, 0.04) / 5000.0
        while sec > 1:
            h = min(dt, sec); sec -= h
            a = map_coordinates(self.moist, [J - v * h / m.dx, I - u * h / m.dx], order=3, mode="grid-wrap")
            Rk = np.where((a > S) & (inner <= 0), 0.25 * R, R)
            Sk = np.where(inner <= 0, S * (1.0 + np.clip(2.5e4 * wz, -0.15, 0.05)), S)
            self.moist = np.clip(Sk + (a - Sk) * np.exp(-h * Rk), 3e-4, np.maximum(full, 3e-4))
            a = map_coordinates(self.eml, [J - v3 * h / m.dx, I - u3 * h / m.dx], order=1, mode="grid-wrap"); a += h * 3.2 * wz
            self.eml = np.clip(EM + (a - EM) * np.exp(-h * RE), -1.9, 2.9)

    def player_at(self, wx, wz):
        """Where the game's terrain is the continent, its deserts already make the world's own humidity low: the part
        of the factor that comes from the ground below the player is taken out, or it would count twice."""
        g = self.land if self.use_land and self.terrain_land else None
        self.at_player = 0.0 if g is None else -0.8 * float(g.at(g.dry, wx, -wz))

    def _season_moist(self):
        """Green land in summer and cold damp ground in winter: the air is moister than in spring and autumn (log of
        the RH factor)."""
        d = self.date() if self.date is not None else None
        return 0.0 if d is None else 0.25 * abs(float(np.cos(2 * np.pi * (d.timetuple().tm_yday - 200) / 365.25)))

    def _moisture(self, sec, dt=1800.0):
        """Carries the air mass humidity with the low-level wind for sec outer seconds: over the sea the air turns
        moist within a day, over the high plains and the desert dry, elsewhere it keeps what it brought for some
        days."""
        if not self.use_land: return self._moisture_plain(sec, dt)
        if self.vapour: return self._vapour_step(sec, dt)
        from scipy.ndimage import map_coordinates
        m = self.model; n = m.n; S, R = self._source()
        if self.moist is None or self.moist.shape != (n, n):
            self.moist = np.array(S)
        lo = 1.25, -0.25
        u = lo[0] * (m.U2 + m.uv[0, 1]) + lo[1] * (m.U1 + m.uv[0, 0]); v = lo[0] * m.uv[1, 1] + lo[1] * m.uv[1, 0]
        u, v = 0.94 * u - 0.34 * v, 0.34 * u + 0.94 * v; J, I = np.mgrid[0:n, 0:n].astype(float)
        while sec > 1:
            h = min(dt, sec); sec -= h
            a = map_coordinates(self.moist, [J - v * h / m.dx, I - u * h / m.dx], order=3, mode="grid-wrap")
            a += h * 0.1e-6 * v
            self.moist = np.clip(S + (a - S) * np.exp(-h * R), -1.5, 0.45)

    def dryline(self, wx, wz, s):
        """Signed field for the maps on a regular grid of world points (x east, z south): zero along the drylines, nan
        elsewhere."""
        from scipy.ndimage import binary_closing, find_objects, gaussian_filter, label, maximum_filter, minimum_filter
        d = float(wx[0, 1] - wx[0, 0]); m = gaussian_filter(np.asarray(s["moist"]), 25e3 / d); gz, gx = np.gradient(m, d); k = 2 * max(1, int(round(175e3 / d))) + 1
        hi, lo = maximum_filter(m, k), minimum_filter(m, k); mid = gaussian_filter(0.5 * (hi + lo), 75e3 / d)
        g = self.land; ok = (np.hypot(gx, gz) * 200e3 > 0.6) & (gx + 0.7 * gz > 0) & (g.at(g.inner, wx, -np.asarray(wz)) > 0.25) & (lo < -0.25)
        tz, tx = np.gradient(gaussian_filter(np.asarray(s["theta"]) * self.theta_scale, 25e3 / d), d)
        ok &= (tx * gx + tz * gz) / np.maximum(np.hypot(gx, gz), 1e-12) * 200e3 < 5.0
        f = m - mid; ok = binary_closing(np.pad(ok, 6), iterations=4)[6:-6, 6:-6]
        on = np.zeros_like(ok); a = (f[:, 1:] > 0) != (f[:, :-1] > 0); b = (f[1:] > 0) != (f[:-1] > 0); on[:, 1:] |= a; on[1:] |= b   # cells on the line
        lab, k = label(on & ok, structure=np.ones((3, 3))); keep = np.zeros_like(ok)
        for i, q in enumerate(find_objects(lab)):
            if np.hypot(q[0].stop - q[0].start, q[1].stop - q[1].start) * d >= 250e3: keep |= lab == i + 1
        return np.where(maximum_filter(keep, 5), f, np.nan)

    def _source_plain(self):
        if getattr(self, "_srcp", None) is None:
            n = self.model.n; rng = np.random.default_rng((self.seed * 6101 + 5) & 0xFFFFFFFF); k = np.fft.fftfreq(n, 1.0 / n); l = np.arange(n // 2 + 1)
            kk = np.hypot(k[:, None], l[None]); a = ((kk >= 2) & (kk <= 12)) * np.maximum(kk, 1.0) ** -0.7 * (rng.standard_normal((n, l.size)) + 1j * rng.standard_normal((n, l.size)))
            p = np.fft.irfft2(a, s=(n, n)); p /= p.std(); self._srcp = np.where(np.tanh(1.5 * p) > 0, 0.35, 0.6) * np.tanh(1.5 * p)
        return self._srcp

    def _ground(self, wx, wz):
        """The part of the humidity that stays with the place: wet lowlands and dry plains 300-1300 km across. The air
        takes it up within hours, so it does not travel; without it the dew point hardly changed over a few hundred
        km."""
        if getattr(self, "_gnd", None) is None:
            n = self.model.n; rng = np.random.default_rng((self.seed * 4241 + 9) & 0xFFFFFFFF); k = np.fft.fftfreq(n, 1.0 / n); l = np.arange(n // 2 + 1)
            kk = np.hypot(k[:, None], l[None]); a = ((kk >= 6) & (kk <= 28)) * np.maximum(kk, 1.0) ** -1.6 * (rng.standard_normal((n, l.size)) + 1j * rng.standard_normal((n, l.size)))
            p = np.fft.irfft2(a, s=(n, n)); self._gnd = 0.07 * p / p.std()
        return self.model._bilin(self._gnd, *self._flat_xy(wx, wz))

    def _moisture_plain(self, sec, dt=1800.0):
        from scipy.ndimage import map_coordinates
        m = self.model; n = m.n
        if self.moist is None or self.moist.shape != (n, n):
            self.moist = np.array(self._source_plain())
        u = m.U2 + m.uv[0, 1]; v = m.uv[1, 1]; J, I = np.mgrid[0:n, 0:n].astype(float); S = self._source_plain()
        while sec > 1:
            h = min(dt, sec); sec -= h
            a = map_coordinates(self.moist, [J - v * h / m.dx, I - u * h / m.dx], order=3, mode="grid-wrap")
            a += h * 0.6e-6 * v; e = np.exp(-h / (3.0 * DAY))
            self.moist = np.clip(S + (a - S) * e, -1.3, 0.55)

    WET = 12.0, 18.0
    HILL, WARM = 1.2, 1.3

    def _ground_forcing(self, n, doy):
        """Synoptic.ground: height of the land, how much warmer than its latitude the ground keeps the air (K), and
        how much heat rain sets free (1: the model's own share), on an n x n outer grid for a day of the year. Calm at
        the north-south seam."""
        import place
        from datetime import datetime, timedelta
        from scipy.ndimage import gaussian_filter
        g = self.land; dx = self.L / n; d = datetime(2026, 1, 1) + timedelta(days=float(doy) - 1.0); a = season_amp(doy) if self.date is not None else 1.0
        x, y = np.meshgrid(np.arange(n) * dx - self.off[0], np.arange(n) * dx - self.off[1]); y = (y + self.L / 2) % self.L - self.L / 2
        sm = lambda q, r: gaussian_filter(q, r / dx, mode="wrap"); f = np.clip(g.at(g.lnd, x, y), 0.0, 1.0); edge = np.clip((self.L / 2 - np.abs(y)) / 900e3, 0.0, 1.0)
        t = place.sea_level_t(g, self.lat, x, y) + f * g.season(x, y, d) + (1 - f) * g.season(x, y, d, sea=True)
        h = sm(np.clip(g.at(g.elev, x, y), 0.0, 3500.0), 120e3); w = sm(t - t.mean(1, keepdims=True), 150e3)
        q = np.clip(np.exp((t - self.WET[0]) / self.WET[1]) * (1 - 0.6 * np.clip(g.at(g.dry, x, y), 0.0, 1.0) * f) * (1 - 0.25 * f), 0.3, 1.5)
        return self.HILL * h * edge / a, self.WARM * w * edge / a, q

    # Outer model
    def _start(self):
        while self.date is not None and self.date() is None: time.sleep(0.05)
        t0 = time.perf_counter()
        if self.after is not None: self.after()
        m = Synoptic(n=256, seed=self.seed & 0xFFFFFFFF, belt=(self.lat, self.off[1]) if self.use_land else None, doy=self._doy(), ground=(lambda n, doy: self._ground_forcing(n, doy)) if self.use_land and self.terrain_land else None, **env.outer_params(self.lat, self.use_land))
        try:
            if self.path and os.path.exists(self.path):
                with open(self.path, "rb") as f: d = np.load(io.BytesIO(f.read()), allow_pickle=False)     # Windows cannot replace an open file: save() below
                if "version" in d.files and int(d["version"]) == self._version() and m.load(d):
                    if "past_t" in d.files:
                        self.past = [(float(t), q) for t, q in zip(d["past_t"], d["past_q"])]
                    if "calm" not in d.files and m.belt is not None:
                        self.past = [(t, m.calmed(q).astype(np.complex64)) for t, q in self.past]; m.put(m.calmed(m.qh), m.t)
                    self.model = m; self.last_save = m.t
                    if "moist" in d.files and (int(d["land"]) if "land" in d.files else 0) == self.land_v + (100 if self.vapour else 0) and d["moist"].shape == (m.n, m.n) and np.isfinite(d["moist"]).all(): self.moist = np.array(d["moist"], float); self.eml = np.array(d["eml"], float) if "eml" in d.files else None
                    else: self._moisture(4 * DAY, 3600.0)
                    self.ready.set()
                    self.log(f"synoptic: state loaded, outer day {m.t / DAY:.2f}")
                    return
        except Exception as e:
            self.log(f"synoptic: state file unreadable ({e!r}); spinning up")
        m = m.spin_up(self.spin_days)
        self.model = m; self._moisture(4 * DAY, 3600.0); self.ready.set()
        self.log(f"synoptic: {self.lat:.0f}N spun up {self.spin_days:.0f} days in {time.perf_counter() - t0:.1f} s")
        self.save()

    def save(self):
        if not (self.path and self.model):
            return
        if not np.isfinite(self.model.qh).all(): self.log("synoptic: not finite, not saved"); return
        try:
            os.makedirs(os.path.dirname(self.path), exist_ok=True)
            tmp = self.path + ".tmp.npz"
            with self.lock:
                past = dict(past_t=np.array([p[0] for p in self.past]), past_q=np.stack([p[1] for p in self.past])) if self.past else {}
                np.savez(tmp, version=self._version(), calm=1, land=self.land_v + (100 if self.vapour else 0), moist=self.moist.astype(np.float32), **({} if self.eml is None else dict(eml=self.eml.astype(np.float32))), **self.model.state(), **past)
            os.replace(tmp, self.path); self.last_save = self.model.t
        except Exception as e:
            self.log(f"synoptic: save failed {e!r}")

    def advance(self, dt):
        """Advance the outer clock by dt model seconds (at most one outer step per call). True on a new step."""
        if not self.ready.is_set() or dt <= 0:
            return False
        m = self.model
        with self.lock:
            self.target = getattr(self, "target", m.t) + dt * self.amp; t0 = m.t; m.doy = self._doy()
            stepped = m.advance_to(self.target, max_steps=1) > 0
            if stepped: self._moisture(m.t - t0)
        if stepped and m.t - self.last_save >= 3 * 3600.0:
            self._keep(); self.save()
        return stepped

    def _keep(self):
        m = self.model
        self.past = [p for p in self.past if abs(p[0] - m.t) > 0.5 * m.dt][-39:] + [(m.t, m.qh.astype(np.complex64))]

    def shift(self, sec, near=5 * DAY, back=3 * DAY):
        """The player moved the calendar by sec: the large-scale weather goes there too."""
        sec = sec * self.amp
        if not self.ready.is_set() or abs(sec) < 0.5 * self.model.dt:
            return "unchanged"
        with self.lock:
            m = self.model; self._keep(); m.doy = self._doy(); to = getattr(self, "target", m.t) + sec
            old = [p for p in self.past if p[0] <= to + 0.5 * m.dt and to - p[0] <= near]
            if old:
                t, q = max(old, key=lambda p: p[0])
                if t != m.t:
                    m.put(q, t)
                m.advance_to(to, max_steps=10 ** 6); how = f"run on {(to - t) / DAY:.2f} days"
            else:
                after = [p for p in self.past if p[0] > to]
                if after and min(p[0] for p in after) - to <= back:
                    t, q = min(after, key=lambda p: p[0])
                    if t != m.t:
                        m.put(q, t)
                    m.rewind(t - to); how = f"run back {(t - to) / DAY:.2f} days"
                else:
                    d = abs(sec) if near < sec <= 20 * DAY else 20 * DAY + abs(sec) % (10 * DAY)
                    m.coarse_run(d); how = f"other weather ({d / DAY:.1f} days of it)"
            if abs(m.t - to) > m.dt:
                m.put(m.qh, to)
            self.target = to; self._fr_t = None; self._moisture(min(abs(sec), 4 * DAY), 3600.0)
        self.save()
        return how

    # Geometry
    def _flat_xy(self, wx, wz):
        return (self.off[0] + np.asarray(wx)) % self.L, (self.off[1] - np.asarray(wz)) % self.L

    def _warp(self):
        """Semi-geostrophic view of the outer model (Hoskins 1975): its quasi-geostrophic fields hold in coordinates
        moved with the wind, X = x + v/f, Y = y - u/f."""
        m = self.model; key = (id(m), m.t, float(m.uv[1, 1, 0, 0]), round(self.amp, 2))
        if getattr(self, "_wkey", None) != key:
            from scipy.ndimage import gaussian_filter, map_coordinates
            k = 0.75 * self.amp / m.f0; lim = 260e3; soft = lambda a: lim * np.tanh(a / lim)
            dx = soft(k * gaussian_filter(m.uv[1, 1], 1.0, mode="wrap")); dy = soft(-k * gaussian_filter(m.uv[0, 1], 1.0, mode="wrap"))
            J, I = np.mgrid[0:m.n, 0:m.n].astype(float); a, b = np.zeros_like(dx), np.zeros_like(dy)
            for _ in range(12):
                at = [J + b / m.dx, I + a / m.dx]
                a = 0.5 * a + 0.5 * map_coordinates(dx, at, order=1, mode="grid-wrap"); b = 0.5 * b + 0.5 * map_coordinates(dy, at, order=1, mode="grid-wrap")
            self._w = np.stack([a, b]); self._wf = np.stack([dx, dy]); self._wkey = key
        return self._w

    def outer_xy(self, wx, wz):
        x, y = self._flat_xy(wx, wz)
        with self.lock:
            w = self._warp(); m = self.model
            return (x + m._bilin(w[0], x, y)) % self.L, (y + m._bilin(w[1], x, y)) % self.L

    def north_south(self, wz, ref_wz):
        """K the air is warmer (+) or colder at wz than at ref_wz because it lies further south or north: the gradient
        the jet stands on."""
        m = self.model; s1, s2 = m.S_at(-np.asarray(wz, float) + self.off[1], self.off[1] - ref_wz); d = -self.amp * self.theta_scale * m.Tc * (s1 - s2)
        return np.where(d > 0, 9.0 * np.tanh(d / 9.0), 35.0 * np.tanh(d / 35.0) if self.use_land else d)

    def _friction(self, wx, wz):
        """friction() at world points; the coast is taken 50 km wide, the wind does not know the shoreline."""
        if not self.use_land or self.date is None: return {}
        l = self.land; x, y = np.asarray(wx, float), -np.asarray(wz, float); d = 50e3
        lnd = sum(l.at(l.lnd, x + a, y + b) for a, b in ((0, 0), (d, 0), (-d, 0), (0, d), (0, -d))) / 5.0; now = self.date()
        o = friction(lnd, l.at(l.ridge, x, y), now.hour + now.minute / 60.0, x, y, self.model.t, self.seed, self.L)
        return {k: float(v) for k, v in o.items()} if x.ndim == 0 else o

    def sample(self, wx, wz):
        x, y = self.outer_xy(wx, wz)
        with self.lock:
            s = self.model.sample(float(x), float(y)); a = self.amp
            if self.vapour: s["theta"] = s["theta"] - float(self.model._bilin(self._tau_mean(), float(x), float(y))) * self.model.Tc
            for k in ("u1", "v1", "u2", "v2", "ps", "theta", "w_ek", "zeta_s"): s[k] *= a
            for k in ("adv_theta", "w", "dtheta"): s[k] *= a * a
            T = self._trop()
            if T is not None:
                b = lambda q: float(self.model._bilin(q, float(x), float(y)))
                for i in (0, 1): s[f"u{i + 1}"] += b(T["u"][i]); s[f"v{i + 1}"] += b(T["v"][i])
                s["w"] += b(T["w"]); s["ps"] += self.model.rho0 * self.model.f0 * b(1.5 * T["psi"][1] - 0.5 * T["psi"][0])
            s["moist"] = float(self._moist_at(x, y, wx, wz)); s["rh_top"] = 0.86; s.update(self._friction(wx, wz))
            return s

    def sample_grid(self, wx, wz):
        """sample() for arrays of world points (the fields the maps need), plus the condensation rate as rain, mm/h.
        The humidity is the air mass's own: without the correction for the ground below the player (player_at), which
        holds for that place only."""
        x, y = self.outer_xy(wx, wz)
        with self.lock:
            m = self.model; b = lambda a: m._bilin(a, x, y)
            zs = b(1.5 * m.zeta[1] - 0.5 * m.zeta[0])
            lh = getattr(m, "_lh", None)
            heat = np.fft.irfft2(lh, s=(m.n, m.n)) / m.F * m.Tc if lh is not None else np.zeros_like(m.tau)
            a = self.amp; U1, U2 = m.U_at(y)
            o = dict(self._friction(wx, wz), ps=a * m.rho0 * m.f0 * b(1.5 * m.psi[1] - 0.5 * m.psi[0]), u1=a * (U1 + b(m.uv[0, 0])), v1=a * b(m.uv[1, 0]), u2=a * (U2 + b(m.uv[0, 1])), v2=a * b(m.uv[1, 1]),
                        theta=a * b(m.tau - self._tau_mean() if self.vapour else m.tau) * m.Tc, adv_theta=a * a * b(m.adv_theta), w=a * a * b(m.w_true),
                        w_ek=a * np.clip(np.sqrt(5.0 / (2 * m.f0)) * zs, -0.03, 0.03), moist=self._moist_at(x, y, wx, wz) + (self.at_player if self.use_land else 0.0), rh_top=0.86,
                        rain=a * a * np.maximum(b(heat), 0.0) * m.rho0 * m.dz * 1004.0 / 2.5e6 * 3600.0)
            T = self._trop()
            if T is not None:
                for i in (0, 1): o[f"u{i + 1}"] = o[f"u{i + 1}"] + b(T["u"][i]); o[f"v{i + 1}"] = o[f"v{i + 1}"] + b(T["v"][i])
                o["w"] = o["w"] + b(T["w"]); o["rain"] = o["rain"] + b(T["rain"])
            return o

    def pressure(self, wx, wz, ref_wz):
        """Outer surface pressure (Pa anomaly) at world points; the background gradient is taken relative to the
        reference row so the map does not carry the periodic domain's 8000 km mean-wind slope."""
        x, y = self.outer_xy(wx, wz)
        with self.lock:
            m = self.model; yr = self._flat_xy(0.0, ref_wz)[1]
            dy = ref_wz - np.asarray(wz, float)
            ps = 1.5 * m.psi[1] - 0.5 * m.psi[0]; T = self._trop()
            if T is not None: ps = ps + (1.5 * T["psi"][1] - 0.5 * T["psi"][0]) / self.amp
            s1, s2 = m.S_at(yr + dy, yr); Us = 1.5 * s2 - 0.5 * s1
            return self.amp * env.now["wind"] * m.rho0 * m.f0 * (m._bilin(ps, x, y) - Us)

    def _balance(self, w1, w2, a):
        m = self.model; T = self._trop(); key = (id(m), m.t, w1, w2, round(a, 4), None if T is None else self._trp[0])
        c = getattr(self, "_bal", None)
        if c is None or len(c) > 6: c = self._bal = {}
        if key not in c:
            n = m.n; y = np.arange(n) * m.dx; irf = lambda h: np.fft.irfft2(h, s=(n, n)); ub = np.zeros(n)
            if m.belt is None: f = np.full(n, m.f0)
            else:
                lat, y0 = m.belt; half = 0.5 * m.L; f = 1.4584e-4 * np.sin(np.radians(lat + ((y - y0 + half) % m.L - half) / 111.2e3))
                ub = a * m.jet * (w1 * m._b0[0] + w2 * m._b0[1])
            h = w1 * m.psi[0] + w2 * m.psi[1]
            if T is not None: h = h + (w1 * T["psi"][0] + w2 * T["psi"][1]) / self.amp
            h = a * np.fft.rfft2(h); kx, ky = m.kx, m.ky; shear = np.fft.irfft(2j * np.pi * np.fft.rfftfreq(n, d=m.dx) * np.fft.rfft(ub), n=n)
            r = 1j * kx * np.fft.rfft2(f[:, None] * irf(1j * kx * h)) + 1j * ky * np.fft.rfft2(f[:, None] * irf(1j * ky * h))
            r = r + np.fft.rfft2(2 * (irf(-kx * kx * h) * (irf(-ky * ky * h) - shear[:, None]) - irf(-kx * ky * h) ** 2)) * m.dealias
            g = f * ub; s = np.cumsum(np.roll(g, 1) + g) * 0.5 * m.dx
            c[key] = irf(r * m.inv_bt), s - s[0], float(s[-1])
        return c[key]

    def geopotential(self, wx, wz, ref_wz, w1, w2, a):
        """_balance() at world points, the background's part relative to the row ref_wz."""
        x, y = self.outer_xy(wx, wz)
        with self.lock:
            m = self.model; ph, bg, whole = self._balance(w1, w2, a); yr = self._flat_xy(0.0, ref_wz)[1]
            def b(q):
                g = np.asarray(q, float) / m.dx; i = np.floor(g).astype(int); f = g - i; e = np.append(bg, whole); j = i % m.n
                return (i // m.n) * whole + (1 - f) * e[j] + f * e[j + 1]
            return m._bilin(ph, x, y) - (b(yr + ref_wz - np.asarray(wz, float)) - b(yr))

    def chart_pressure(self, wx, wz, ref_wz):
        """Sea-level pressure (Pa) less the mean for the charts; pressure() stays what the outer model itself has, for
        the domain's edges."""
        return self.model.rho0 * self.geopotential(wx, wz, ref_wz, -0.5, 1.5, self.amp * env.now["wind"])

    def upper(self, wx, wz, ref_wz, z):
        """Geostrophic height anomaly (m) and wind (u east, v north) of the pressure surface near height z, from the
        same jet-shaped interpolation between the two layers as wind_profile. Background slope relative to ref_wz."""
        x, y = self.outer_xy(wx, wz)
        a = float(jet_shape(z))
        with self.lock:
            m = self.model
            mix = lambda lo, up: lo + a * (up - lo)
            U1, U2 = m.U_at(y); U = mix(U2, U1); am = self.amp; hz = self.geopotential(wx, wz, ref_wz, a, 1.0 - a, am) / 9.81
            u, v = env.wind(am * (U + m._bilin(mix(m.uv[0, 1], m.uv[0, 0]), x, y)), am * m._bilin(mix(m.uv[1, 1], m.uv[1, 0]), x, y), z); T = self._trop()
            if T is not None: k = float(env.wind_factor(z)); u = u + k * m._bilin(mix(T["u"][1], T["u"][0]), x, y); v = v + k * m._bilin(mix(T["v"][1], T["v"][0]), x, y)
            return hz * float(env.wind_factor(z)), u, v

    def mslp_map(self, m=96):
        with self.lock:
            return self.model.mslp_map(m)

    def fronts(self, wx, wz, radius):
        """Outer fronts within `radius` metres of world point (wx, wz), in world coordinates (x east, z south): list
        of dicts x, z, nx, nz (unit normal towards the warm air), c, dT, kind; plus the detection time."""
        with self.lock:
            m = self.model
            if getattr(self, "_fr_t", None) != m.t:
                self._fr = detect_fronts(m); self._fr_t = m.t
            fr, t_det = self._fr, self._fr_t
        px, py = self._flat_xy(wx, wz)
        L = self.L; out = []; am = self.amp
        for f in fr:
            with self.lock:
                self._warp(); fx = f["x"] - m._bilin(self._wf[0], f["x"], f["y"]); fy = f["y"] - m._bilin(self._wf[1], f["x"], f["y"])
            dx = (fx - px + 0.5 * L) % L - 0.5 * L
            dy = (fy - py + 0.5 * L) % L - 0.5 * L
            cut = np.nonzero((np.abs(np.diff(dx)) > 0.5 * L) | (np.abs(np.diff(dy)) > 0.5 * L))[0] + 1
            for idx in np.split(np.arange(dx.size), cut):
                if idx.size < 2 or np.min(np.hypot(dx[idx], dy[idx])) > radius:
                    continue
                out.append(dict(x=wx + dx[idx], z=wz - dy[idx], nx=f["nx"][idx], nz=-f["ny"][idx],
                                c=f["c"][idx] * am, dT=f["dT"][idx] * am, kind=f["kind"][idx]))
        return out, t_det

    # Profiles for the local model
    def profiles(self, s, z_msl, z_agl):
        """Per-level targets/tendencies from an outer sample s at mean level heights."""
        u, v = wind_profile(s, z_msl, z_agl)
        sh = shape_theta(z_msl)
        return dict(u=u, v=v, shape=sh, dtheta=self.theta_scale * s["dtheta"] * sh,
                    theta_anom=soft_anom(self.theta_scale * s["theta"]) * sh,
                    w=w_profile(z_msl, z_agl, s["w"], s["w_ek"]),
                    adv_theta=self.theta_scale * s["adv_theta"] * sh)


def air_rh(rh, s):
    """Surface RH (0-1) of the world's own air rh in the air mass of outer sample s."""
    m = s.get("moist", 0.0); room = np.maximum(s.get("rh_top", 0.80) - rh, 0.03)        # moist air closes in on 80 % (no flat patches at a limit)
    return np.where(np.asarray(m) > 0, rh + room * (1.0 - np.exp(-rh * np.expm1(np.maximum(m, 0.0)) / room)), np.maximum(rh * np.exp(np.minimum(m, 0.0)), 0.12))


TAU_LOW = 2400.0


def support(s):
    """0..1: how hard the large-scale weather drives the low-level flow."""
    r = lambda x, a, b: np.clip((np.asarray(x, float) - a) / (b - a), 0.0, 1.0)
    o = r(np.hypot(s["u2"], s["v2"]), 8.0, 18.0) * np.maximum(r(np.asarray(s.get("adv_theta", 0.0)) / WARM_ADV, 0.1, 0.7), 0.67 * r(-np.asarray(s["ps"]), 300.0, 1800.0))
    return float(o) if np.ndim(o) == 0 else o


def support_depth(za):
    """Full in the lowest 1.5 km, nothing from 3 km up."""
    return np.clip((3000.0 - np.asarray(za, float)) / 1500.0, 0.0, 1.0)


ANCHOR = os.environ.get("ARWEN_ANCHOR", "1") != "0"


def free_share(za):
    """0 in the lowest km (the ground's own air), 1 from 2 km up: where the large-scale air mass sets the mean."""
    return np.clip((np.asarray(za, float) - 1000.0) / 1000.0, 0.0, 1.0)


def air_target(snd, pr, zm, land=0.0):
    """Mean theta (K) of the outer air mass at heights zm; pr: SynopticDriver.profiles at the same heights."""
    return np.interp(zm, snd["z"], snd["theta"]) + pr["theta_anom"] * near_surface_share(zm, land, pr["theta_anom"])


class LocalForcing:
    """Applies the outer tendencies to every ArWen node (GPU), every few root steps."""

    def __init__(self, drv, snd, log=print, tau_theta=DAY, tau_q=1.5 * DAY, every=10):
        self.drv, self.snd, self.log = drv, snd, log
        self.tau_theta, self.tau_q, self.every = tau_theta, tau_q, every
        self.n = 0; self.acc = 0.0; self.zc = {}; self.s = None; self.air = {}; self.means = {}
        self.up = None; self.inland = 0.0

    def _levels(self, st):
        import cupy as cp
        key = id(st)
        if key not in self.zc:
            if len(self.zc) > 8:
                self.zc.clear()
            zw = st.phb.astype(cp.float64) / 9.81
            zh = 0.5 * (zw[1:] + zw[:-1])
            zm = cp.asnumpy(zh.mean(axis=(1, 2)))
            hg = float(cp.asnumpy(zw[0].mean()))
            self.zc[key] = (zm, zm - hg)
        return self.zc[key]

    @staticmethod
    def _means(st, thb):
        import cupy as cp, cupyx
        a = cp.stack([st.qv.mean(axis=(1, 2)), (thb + st.thp).mean(axis=(1, 2)), st.p.mean(axis=(1, 2))])
        h = cupyx.empty_pinned(a.shape, a.dtype); a.get(out=h, blocking=False)
        ev = cp.cuda.Event(disable_timing=True); ev.record()
        return id(st), h, ev

    @staticmethod
    def _arrived(m):
        m[2].synchronize(); return m[1]

    def apply(self, nodes, s, dt):
        """Add accumulated tendencies over dt seconds to each node's theta / qv (uniform per level)."""
        import cupy as cp
        from gpuwm.core import constants as c
        Rv = c.RVOVRD
        for gid, node in nodes.items():
            st = node.state
            zm, za = self._levels(st)
            pr = self.drv.profiles(s, zm, za)
            nz = st.qv.shape[0]
            qv = st.qv
            thb = st.thb if st.thb.ndim == 3 else st.thb[:, None, None]
            m = self.means.pop(gid, None)
            if m is None or m[0] != id(st):
                m = self._means(st, thb)
            qm, thm, pm = (a.astype(np.float64) for a in np.array(self._arrived(m)))
            if getattr(st, "use_theta_m", False):
                thm = thm / (1 + Rv * qm)
            tm = thm * (pm / 1e5) ** 0.2857
            free = free_share(za)
            tgt = air_target(self.snd, pr, zm, self.inland)
            opn = bool(getattr(self, "edges_open", False))
            low = (1.0 - free) * near_surface_share(zm, self.inland, pr["theta_anom"]) if ANCHOR else 0.0
            dth = (pr["dtheta"] - (pr["adv_theta"] * (1.0 - low) if opn else 0.0)) * dt + free * (tgt - thm) * dt / self.tau_theta
            if opn and ANCHOR:
                off = tgt - thm; dth = dth + free * (off - np.clip(off, -3.0, 3.0)) * dt / 3600.0
            # moisture: -w dq/dz + constant-RH share of horizontal T advection + relaxation to the world RH
            dqdz = np.gradient(qm, zm)
            qs = qsat(tm, pm)
            rh0 = np.minimum(SC.rh_texture(zm, mixed_rh(rh_shape(za) * SC.dry_layer(zm, env.now["cap"]) * air_rh(float(np.mean(self.snd["rh_s"])), s), za, tm, pm)), 0.95)
            dq = (-pr["w"] * np.minimum(dqdz, 0.0)
                  + (0.0 if opn else qm * 17.67 * 243.5 / (tm - 29.65) ** 2 * pr["adv_theta"])) * dt \
                + free * (rh0 * qs - qm) * dt / self.tau_q
            if self.up is not None and self.up[0] > 0:
                S, m_up, tau = self.up; w_ = S * support_depth(za) * np.clip((3000.0 - za) / 1000.0, 0.0, 1.0)
                ta = (np.interp(zm, self.snd["z"], self.snd["theta"]) + pr["theta_anom"] * near_surface_share(zm, self.inland, pr["theta_anom"])) * (pm / 1e5) ** 0.2857
                up = dict(s, moist=m_up)
                q_up = np.minimum(SC.rh_texture(zm, mixed_rh(rh_shape(za) * SC.dry_layer(zm, env.now["cap"]) * air_rh(float(np.mean(self.snd["rh_s"])), up), za, ta, pm)), 0.95) * qsat(ta, pm)
                dq = dq + w_ * (q_up - qm) * dt / tau
            # another air mass moves in: the whole column gets moister or drier, edges included (their tables follow
            # the ring)
            now_a = float(np.log(air_rh(float(np.mean(self.snd["rh_s"])), s))); was = self.air.get(gid, now_a)
            dm = 0.0 if abs(now_a - was) > 0.5 else float(np.clip(now_a - was, -0.1, 0.1))
            self.air[gid] = now_a if abs(now_a - was) > 0.5 else was + dm
            scale = np.clip((1.0 + dq / np.maximum(qm, 1e-7)) * np.exp(dm), 0.8, 1.25)
            dth_d = cp.asarray(dth[:nz], dtype=st.thp.dtype)[:, None, None]
            if getattr(st, "use_theta_m", False):
                st.thp += dth_d * (1 + Rv * qv)
            else:
                st.thp += dth_d
            st.qv *= cp.asarray(scale[:nz], dtype=qv.dtype)[:, None, None]
            self.means[gid] = self._means(st, thb)
            if gid == 1:
                self.cum_dth = (getattr(self, "cum_dth", 0.0) + dth[:nz]) if np.shape(getattr(self, "cum_dth", 0.0)) in ((), (nz,)) else dth[:nz]
                self.last = dict(dth_h=float(np.max(np.abs(dth))) / dt * 3600, dq_h=float(np.max(np.abs(dq))) / dt * 3.6e6,
                                 thm_err=float(np.mean((tgt - thm)[free > 0])) if (free > 0).any() else 0.0)


# Fronts
COLD, WARM, STAT = 1, 2, 3


def _march(loc, ok):
    """Zero contour of a periodic (n, n) field as chained polylines in grid units (x = column, y = row), unwrapped
    along each line. Segments whose midpoint fails the mask `ok(xs, ys)` are dropped."""
    n = loc.shape[0]
    a = loc; b = np.roll(loc, -1, 1); c = np.roll(np.roll(loc, -1, 0), -1, 1); d = np.roll(loc, -1, 0)
    J, I = np.mgrid[0:n, 0:n]
    fr = lambda p, q: p / np.where(p - q == 0, 1e-30, p - q)
    EX = np.stack([I + fr(a, b), I + 1.0 + 0 * a, I + fr(d, c), I + 0.0 * a])
    EY = np.stack([J + 0.0 * a, J + fr(b, c), J + 1.0 + 0 * a, J + fr(a, d)])
    EID = np.stack([(J * n + I) * 2, (J * n + (I + 1) % n) * 2 + 1, (((J + 1) % n) * n + I) * 2, (J * n + I) * 2 + 1])
    CR = np.stack([(a > 0) != (b > 0), (b > 0) != (c > 0), (d > 0) != (c > 0), (a > 0) != (d > 0)])
    cnt = CR.sum(0)
    segs = []
    j2, i2 = np.nonzero(cnt == 2)
    if j2.size:
        e = np.argsort(~CR[:, j2, i2], axis=0, kind="stable")[:2]
        segs.append((e[0], e[1], j2, i2))
    j4, i4 = np.nonzero(cnt == 4)
    if j4.size:
        segs.append((np.zeros_like(j4), np.full_like(j4, 3), j4, i4))
        segs.append((np.ones_like(j4), np.full_like(j4, 2), j4, i4))
    if not segs:
        return []
    rows = []
    for e1, e2, jj, ii in segs:
        rows.append(np.stack([EX[e1, jj, ii], EY[e1, jj, ii], EX[e2, jj, ii], EY[e2, jj, ii],
                              EID[e1, jj, ii], EID[e2, jj, ii]], 1))
    S = np.concatenate(rows)
    S = S[ok(0.5 * (S[:, 0] + S[:, 2]), 0.5 * (S[:, 1] + S[:, 3]))]
    adj = {}
    for k in range(len(S)):
        for e in (int(S[k, 4]), int(S[k, 5])):
            adj.setdefault(e, []).append(k)
    used = np.zeros(len(S), bool)

    def walk(k, e_in):
        """Follow segments starting with segment k entered through edge e_in; returns the points after e_in."""
        pts = []
        while k is not None and not used[k]:
            used[k] = True
            s = S[k]
            if int(s[4]) == e_in:
                pts.append((s[2], s[3])); e_out = int(s[5])
            else:
                pts.append((s[0], s[1])); e_out = int(s[4])
            nxt = [q for q in adj[e_out] if not used[q]]
            k, e_in = (nxt[0], e_out) if nxt else (None, None)
        return pts

    order = sorted(range(len(S)), key=lambda k: -(len(adj[int(S[k, 4])]) == 1 or len(adj[int(S[k, 5])]) == 1))
    lines = []
    for k in order:
        if used[k]:
            continue
        s = S[k]
        if len(adj[int(s[5])]) == 1:
            pts = [(s[2], s[3])] + walk(k, int(s[5]))
        else:
            fwd = [(s[0], s[1])] + walk(k, int(s[4]))
            # continue backwards from edge 4's other neighbour
            nb = [q for q in adj[int(s[4])] if not used[q]]
            bwd = walk(nb[0], int(s[4])) if nb else []
            pts = bwd[::-1] + fwd
        lines.append(np.array(pts, dtype=np.float64))
    out = []
    for p in lines:
        dd = np.diff(p, axis=0); dd -= n * np.round(dd / n)
        out.append(np.concatenate([p[:1], p[:1] + np.cumsum(dd, 0)]))
    return out


def _line_shift(m, loc, x, y, nx, ny, reach=60e3, ds=5e3):
    """Distance (m) from each front point along its normal to the nearest zero of the locator `loc` that falls towards
    the warm air (as on a front); nan where there is none within `reach`."""
    off = np.arange(-reach, reach + 0.5 * ds, ds)
    v = m._bilin(loc, x[:, None] + off * nx[:, None], y[:, None] + off * ny[:, None])
    v0, v1 = v[:, :-1], v[:, 1:]
    hit = (v0 > 0) & (v1 <= 0)
    r = np.where(hit, off[:-1] + ds * v0 / np.where(hit, v0 - v1, 1.0), np.inf)
    k = np.argmin(np.abs(r), 1); r = r[np.arange(len(x)), k]
    return np.where(np.isfinite(r), r, np.nan)


def detect_fronts(m, k_tfp=None, k_grad=None, min_len=400e3, c_move=1.5, scale=0.8, probe=150e3, move="line"):
    """Fronts of outer model m: list of dicts with x, y (outer metres, unwrapped), nx, ny (unit normal towards the
    warm air), c (m/s, front speed towards the warm air), dT (K, contrast across +-probe), kind (per vertex)."""
    f = m.front_fields()
    G, tfp = f["G"], f["tfp"]
    k_grad = 1.5e-5 if k_grad is None else k_grad                 # K/m (15 K per 1000 km)
    k_tfp = 1.5e-11 if k_tfp is None else k_tfp                   # K/m^2 (tuned on a 50-day spin-up)
    dx = m.dx
    bl = lambda a, x, y: m._bilin(a, x * dx, y * dx)
    lines = _march(f["loc"], lambda x, y: (bl(tfp, x, y) > k_tfp) & (bl(G, x, y) > k_grad))
    ahead = None
    if move == "line" and lines:
        m1 = copy.deepcopy(m); m1.step(); ahead = m1.front_fields()["loc"]
    fronts = []
    for p in lines:
        if len(p) < 3:
            continue
        seg = np.hypot(*np.diff(p, axis=0).T).sum() * dx
        if seg < min_len:
            continue
        x, y = p[:, 0] * dx, p[:, 1] * dx
        gx, gy, g = bl(f["gx"], p[:, 0], p[:, 1]), bl(f["gy"], p[:, 0], p[:, 1]), bl(G, p[:, 0], p[:, 1])
        nx, ny = gx / g, gy / g
        c = -bl(f["dTdt"], p[:, 0], p[:, 1]) / g
        su = m.S_at(y + probe * ny, y); sd = m.S_at(y - probe * ny, y)
        Tp = bl(f["T"], (x + probe * nx) / dx, (y + probe * ny) / dx) - (su[0] - su[1]) * m.Tc
        Tm = bl(f["T"], (x - probe * nx) / dx, (y - probe * ny) / dx) - (sd[0] - sd[1]) * m.Tc
        dT = np.clip(scale * (Tp - Tm), 0.0, 12.0)
        if ahead is not None:
            mv = _line_shift(m, ahead, x, y, nx, ny) / m.dt
            c = np.clip(np.where(np.isnan(mv), c, mv), -35.0, 35.0)
        cs = np.convolve(np.pad(c, 2, mode="edge"), np.ones(5) / 5, mode="valid")
        kind = np.where(cs > c_move, COLD, np.where(cs < -c_move, WARM, STAT))
        fronts.append(dict(x=x, y=y, nx=nx, ny=ny, c=cs, dT=dT, kind=kind))
    return fronts


def front_geometry(fronts, dt_since, X, Z, end_taper=150e3, xp=np):
    """Per-cell signed distance to the nearest front (m, > 0 on the warm side), moved on by each segment's speed for
    dt_since seconds; its contrast dT (K), along-front end weight wt and frontal slope (horizontal m per m of
    height)."""
    A, B, N, C, DT, KD, E0, E1 = [], [], [], [], [], [], [], []
    for f in fronts:
        p = np.stack([f["x"], f["z"]], 1)
        nseg = len(p) - 1
        A.append(p[:-1]); B.append(p[1:])
        n = np.stack([f["nx"][:-1] + f["nx"][1:], f["nz"][:-1] + f["nz"][1:]], 1)
        N.append(n / np.maximum(np.hypot(n[:, 0], n[:, 1]), 1e-9)[:, None])
        C.append(0.5 * (f["c"][:-1] + f["c"][1:])); DT.append(0.5 * (f["dT"][:-1] + f["dT"][1:]))
        KD.append(f["kind"][:-1])
        e0 = np.zeros(nseg, bool); e1 = np.zeros(nseg, bool); e0[0] = True; e1[-1] = True
        E0.append(e0); E1.append(e1)
    if not A:
        return None
    A, B, N = np.concatenate(A), np.concatenate(B), np.concatenate(N)
    C, DT, KD, E0, E1 = map(np.concatenate, (C, DT, KD, E0, E1))
    A = A + N * (C * dt_since)[:, None]; B = B + N * (C * dt_since)[:, None]
    slope = np.where(KD == WARM, 150.0, np.where(KD == COLD, 70.0, 100.0))
    A, B, N, DT, E0, E1, slope = (xp.asarray(a) for a in (A, B, N, DT, E0, E1, slope))
    P = xp.stack([xp.ravel(xp.asarray(X)), xp.ravel(xp.asarray(Z))], 1)
    AB = B - A; l2 = xp.maximum((AB ** 2).sum(1), 1.0)
    best = xp.full(P.shape[0], xp.inf); arg = xp.zeros(P.shape[0], dtype=xp.int64); tb = xp.zeros(P.shape[0])
    ii = xp.arange(P.shape[0])
    for s0 in range(0, len(A), 64):
        sl = slice(s0, s0 + 64)
        t = (((P[:, None, :] - A[None, sl]) * AB[None, sl]).sum(2) / l2[None, sl])
        tc = xp.clip(t, 0.0, 1.0)
        q = A[None, sl] + tc[..., None] * AB[None, sl]
        d2 = ((P[:, None, :] - q) ** 2).sum(2)
        k = xp.argmin(d2, 1); dk = d2[ii, k]
        upd = dk < best
        best = xp.where(upd, dk, best); arg = xp.where(upd, k + s0, arg); tb = xp.where(upd, t[ii, k], tb)
    # continuous signed distance: |P - Q| to the nearest point Q, signed by the side of that segment
    Q = A[arg] + xp.clip(tb, 0.0, 1.0)[:, None] * AB[arg]
    dist = xp.sqrt(best)
    side = ((P - Q) * N[arg]).sum(1)
    d = xp.where(side >= 0, dist, -dist)
    L = xp.sqrt(l2[arg])
    over = xp.where(E0[arg] & (tb < 0), -tb * L, 0.0) + xp.where(E1[arg] & (tb > 1), (tb - 1) * L, 0.0)
    wt = xp.exp(-(over / end_taper) ** 2)
    sh = np.shape(X)
    return dict(d=d.reshape(sh), dT=DT[arg].reshape(sh), wt=wt.reshape(sh), slope=slope[arg].reshape(sh),
                dist=dist.reshape(sh), kind=xp.asarray(KD)[arg].reshape(sh), c=xp.asarray(C)[arg].reshape(sh))


NOSE_H, NOSE_L, SFC_GAIN, GAIN_Z, DT_MAX = 1000.0, 6e3, 1.5, 1500.0, 14.0
FRONT_W = {COLD: 3e3, WARM: 15e3, STAT: 8e3}
_xh = np.linspace(0.0, 600e3, 4001)


def front_target(g, zagl, xp=np, frac=False):
    """Target theta pattern (K, before zero-meaning) of the fronts in geometry g at heights zagl (m above ground,
    shape (k, ny, nx) or (k, 1, 1)): +dT/2 on the warm side, -dT/2 inside the cold air."""
    g = {k: xp.asarray(g[k]) for k in ("kind", "d", "slope", "dT", "wt")}
    kd = g["kind"][None]; d = g["d"][None]
    zagl = xp.maximum(xp.asarray(zagl), 0.0)
    cold = kd == COLD
    h = NOSE_H * (1.0 - np.exp(-_xh / NOSE_L)) + _xh / 70.0
    xz = xp.interp(xp.ravel(zagl * xp.ones_like(d)), xp.asarray(h), xp.asarray(_xh)).reshape((zagl * xp.ones_like(d)).shape)
    off = xp.where(cold, xz, g["slope"][None] * zagl)
    w = xp.where(cold, FRONT_W[COLD], xp.where(kd == WARM, FRONT_W[WARM], FRONT_W[STAT]))
    if frac:
        return g["wt"][None] * 0.5 * (1.0 - xp.tanh((d + off) / w))
    gain = 1.0 + (SFC_GAIN - 1.0) * xp.clip(1.0 - zagl / GAIN_Z, 0.0, 1.0)
    amp = xp.minimum(g["dT"][None] * gain, DT_MAX)
    return g["wt"][None] * 0.5 * amp * xp.tanh((d + off) / w)


class FrontForcing:
    """Relaxes the lower troposphere's smoothed horizontal theta pattern towards a sharp frontal step where an outer
    front crosses a node."""

    def __init__(self, drv, log=print, width=6e3, band=60e3, tau=1200.0, depth=3000.0, smooth=2.5e3, cap=15.0,
                 dry=1.6, push=0.7, shear=0.2, tau_u=1200.0, ucap=35.0, wdepth=2000.0):
        self.drv, self.log = drv, log
        self.width, self.band, self.tau, self.depth, self.smooth, self.cap = width, band, tau, depth, smooth, cap
        self.dry = dry
        self.push, self.shear, self.tau_u, self.ucap, self.wdepth = push, shear, tau_u, ucap, wdepth
        self.last = {}

    def apply(self, nodes, origin, levels, centre, dt, seam=None, periodic=True):
        """origin(gid, node) -> (x_west, z_south, dx) world metres; levels(state) -> (zm, za) level heights; centre:
        world (x, z) of the player; seam: (n, n) weight for the periodic root (0 in the wrap ring)."""
        import cupy as cp
        from gpuwm.core import constants as cc
        Rv = cc.RVOVRD
        fr, t_det = self.drv.fronts(centre[0], centre[1], 600e3)
        self.last = dict(n=len(fr), near=None)
        if not fr:
            return
        since = max(0.0, getattr(self.drv, "target", t_det) - t_det) / self.drv.amp
        for gid, node in nodes.items():
            st = node.state
            x0, zs, dxn = origin(gid, node)
            nz, ny, nx = st.thp.shape
            X = x0 + (np.arange(nx) + 0.5) * dxn
            Z = zs - (np.arange(ny) + 0.5) * dxn
            X, Z = cp.meshgrid(cp.asarray(X), cp.asarray(Z))
            g = front_geometry(fr, since, X, Z, xp=cp)
            if g is None or float(g["dist"].min()) > self.band + 3 * self.width:
                continue
            zm, za = levels(st)
            kmax = int(np.searchsorted(za, self.depth))
            if kmax < 1:
                continue
            ks = slice(0, kmax)
            zw = st.phb[: kmax + 1].astype(cp.float64) / 9.81
            zc = 0.5 * (zw[1:] + zw[:-1]); zagl = zc - zw[0][None]
            qv = st.qv[ks].astype(cp.float64)
            thb = st.thb[ks] if st.thb.ndim == 3 else st.thb[ks][:, None, None]
            th = (thb + st.thp[ks]).astype(cp.float64)
            if getattr(st, "use_theta_m", False):
                th = th / (1 + Rv * qv)
            # deviation from the domain-mean profile at each cell's own height (terrain-following levels)
            thm = th.mean(axis=(1, 2)); zmk = cp.asarray(zm[:kmax])
            dev = th - cp.interp(zc.ravel(), zmk, thm).reshape(zc.shape)
            sig = min(self.smooth / dxn, 20.0)
            from cupyx.scipy.ndimage import gaussian_filter
            gd = g
            tgt = front_target(gd, zagl, xp=cp)
            if gid == 1 and seam is not None:
                sw = cp.asarray(seam); inner = sw > 0.999
            else:
                sw = None; inner = cp.ones((ny, nx), bool)
            mi = lambda a: a[:, inner].mean(axis=1)[:, None, None]
            if sw is not None:
                # the wrap ring does not follow the front: fill it with the target so the filter does not drag the
                # ramp cells towards the ring and make them overshoot
                dev = sw[None] * dev + (1 - sw[None]) * (tgt - mi(tgt) + mi(dev))
            # compare like with like: both through the same filter (else the raw field overshoots)
            mode = "wrap" if gid == 1 and periodic else "nearest"
            devs = gaussian_filter(dev, (0, sig, sig), mode=mode)
            tgt = gaussian_filter(tgt, (0, sig, sig), mode=mode)
            err = (tgt - mi(tgt)) - (devs - mi(devs))
            rate = gd["wt"] * cp.exp(-(gd["d"] / self.band) ** 2) / self.tau
            if seam is not None and gid == 1:
                rate = rate * cp.asarray(seam)
            vw = cp.clip(1.0 - zagl / self.depth, 0.0, 1.0)
            cap = self.cap * dt / 3600.0
            dth = cp.clip(err * rate[None] * dt * vw, -cap, cap)
            # zero net heat per level, taken back where the forcing acts (the wrap ring stays untouched)
            dth -= rate[None] * (dth.sum(axis=(1, 2)) / cp.maximum(rate.sum(), 1e-30))[:, None, None]
            # constant RH: qv follows the temperature change
            tk = thm - 0.0098 * zmk                                     # rough T (K) for the Clausius-Clapeyron factor
            a = 17.67 * 243.5 / (tk - 29.65) ** 2
            mf = cp.where(gd["kind"] == COLD, self.dry, 1.0)[None]
            scale = cp.exp(cp.clip(a[:, None, None] * dth * mf, -0.2, 0.2))
            qn = qv * scale
            if getattr(st, "use_theta_m", False):
                st.thp[ks] = ((th + dth) * (1 + Rv * qn) - thb).astype(st.thp.dtype)
            else:
                st.thp[ks] += dth.astype(st.thp.dtype)
            st.qv[ks] = qn.astype(st.qv.dtype)
            dun = 0.0
            if self.push > 0 and bool(cp.any(gd["kind"] == COLD)):
                # unit normal towards the warm side from the signed-distance field (rows run north)
                dd = gd["d"]; gy, gx = cp.gradient(dd, dxn); gn = cp.maximum(cp.hypot(gx, gy), 1e-9)
                nxe, nyn = gx / gn, gy / gn
                cf = front_target(gd, zagl, xp=cp, frac=True) * (gd["kind"] == COLD)[None]
                cf = cf * cp.clip(1.0 - zagl / self.wdepth, 0.0, 1.0)
                if seam is not None and gid == 1:
                    cf = cf * cp.asarray(seam)[None]
                uc = 0.5 * (st.u[ks, :, 1:] + st.u[ks, :, :-1]).astype(cp.float64)
                vc = 0.5 * (st.v[ks, 1:, :] + st.v[ks, :-1, :]).astype(cp.float64)
                un = uc * nxe[None] + vc * nyn[None]
                ut = -uc * nyn[None] + vc * nxe[None]
                c_ = gd["c"][None]
                ucap = self.ucap * dt / 3600.0; r = cf * dt / self.tau_u
                dn = cp.clip(cp.maximum(self.push * c_ - un, 0.0) * r, 0.0, ucap)
                dtg = cp.clip(cp.minimum(-self.shear * c_ - ut, 0.0) * r, -ucap, 0.0) if self.shear else 0.0 * dn
                du = dn * nxe[None] - dtg * nyn[None]; dv = dn * nyn[None] + dtg * nxe[None]
                if periodic:
                    du = du - du.mean(axis=(1, 2), keepdims=True); dv = dv - dv.mean(axis=(1, 2), keepdims=True)
                # centres -> faces (edge faces take their one neighbour)
                fu = cp.concatenate([du[:, :, :1], 0.5 * (du[:, :, 1:] + du[:, :, :-1]), du[:, :, -1:]], 2)
                fv = cp.concatenate([dv[:, :1], 0.5 * (dv[:, 1:] + dv[:, :-1]), dv[:, -1:]], 1)
                st.u[ks] += fu.astype(st.u.dtype); st.v[ks] += fv.astype(st.v.dtype)
                dun = float(cp.abs(dn).max()) / dt * 3600
            if gid == 1:
                k0 = 0
                self.last = dict(n=len(fr), near=float(g["dist"].min()) / 1e3, dT=float((g["dT"] * g["wt"]).max()),
                                 err=float(cp.abs(err[k0] * (rate * self.tau > 0.5)).max()), dth_max=float(cp.abs(dth).max()) / dt * 3600, dun=dun)


# Open edges
SIDES = ("west", "east", "south", "north")


class _TargetState:
    """A DomainState stand-in with target primitives, so ArWen's own coupling turns them into table units."""

    def __init__(self, st, **ov):
        self._st = st
        self.__dict__.update(ov)

    def __getattr__(self, k):
        return getattr(self._st, k)

    def total_mu(self):
        return self._mu

    def prognostic_theta(self):
        thb = self.thb
        return (thb if thb.ndim == 3 else thb[:, None, None]) + self.thp

    def total_theta(self):
        from gpuwm.core import constants as c
        th = self.prognostic_theta()
        return th / (1 + c.RVOVRD * self.qv) if self.use_theta_m else th


class EdgeFeed:
    def __init__(self, drv, cfg, ring=16, hold=6 * 3600.0, every=600.0, coarse=9, depth=3000.0, width=6e3,
                 smooth=40e3, fronts=True, post=0.7, shear=0.2, wdepth=2000.0, local=0.85, reach=20e3, dmax=6.0, log=print):
        self.drv, self.cfg, self.log = drv, cfg, log
        self.W = int(cfg.spec_bdy_width)
        self.ring, self.hold, self.every, self.coarse = ring, hold, every, coarse
        self.depth, self.width, self.smooth, self.use_fronts = depth, width, smooth, fronts
        self.post, self.shear, self.wdepth = post, shear, wdepth
        self.local, self.reach = local, reach
        self.dmax = dmax
        self.next = -1.0; self.last = {}; self.fails = 0; self.bands = None
        # (heights, heights above ground) -> mean theta, u, v of the outer air mass; None: the edges follow the domain
        self.anchor = None; self.untilt = 0.5; self.tilt = None; self.pull = (1.5, 2.0)      # K and m/s per refresh, at most

    # Public
    def due(self, st):
        return float(st.elapsed_seconds) >= self.next

    def attach(self, st, geo, centre):
        from gpuwm.ingest.lateral_bc import (LateralBoundaries, attach_lateral_boundaries,
                                             build_lateral_interval_from_sides)
        now = float(st.elapsed_seconds)
        try:
            first, second = self._tables(st, geo, centre)
            self.fails = 0
        except Exception as e:
            self.fails += 1
            self.log(f"edge feed failed ({self.fails}): {e!r}; holding the edges")
            first = second = self._held(st); self.last = dict(held=True)
        iv = build_lateral_interval_from_sides(first, second, start_seconds=now, end_seconds=now + self.hold)
        lb = LateralBoundaries((iv,), self.W, int(self.cfg.spec_zone), int(self.cfg.relax_zone))
        try:
            attach_lateral_boundaries(st, lb)
        finally:
            st.elapsed_seconds = now
        fresh = getattr(self, "_settle_key", None) != id(st); self._settle_key = id(st)
        self.next = now + (60.0 if fresh else self.every)

    # Internals
    def _sides(self, items, st=None, w=None):
        """W/E/S/N side tables."""
        from gpuwm.ingest.lateral_bc import extract_lateral_side
        snap = dict(items)
        if st is not None and getattr(self.cfg, "relax_w", False):
            mu = st.total_mu()
            wf = st.w if w is None else w
            cw = (st.c1f[:, None, None] * mu[None] + st.c2f[:, None, None]) * wf
            if getattr(st, "has_msf", False):
                cw = cw / st.msft[None]
            snap["w"] = cw
        return {s: extract_lateral_side(snap, s, self.W) for s in SIDES}

    def _held(self, st):
        from gpuwm.ingest.lateral_bc import _coupled_device_field_items
        return self._sides(_coupled_device_field_items(st), st)

    def _outer(self, geo, zm, za, nx, ny, centre):
        """Outer theta anomaly, wind (nz, ny, nx) and surface pressure (ny, nx) on the root, bilinear from a coarse
        sample grid."""
        n = self.coarse; dx = geo["dx"]
        fx = np.linspace(0.0, nx, n); fy = np.linspace(0.0, ny, n)
        xs = geo["x_west"] + fx * dx; zs = geo["z_south"] - fy * dx
        nz = zm.size
        TH = np.zeros((nz, n, n)); U = np.zeros((nz, n, n)); V = np.zeros((nz, n, n))
        for a, zz in enumerate(zs):
            for b, xx in enumerate(xs):
                pr = self.drv.profiles(self.drv.sample(xx, zz), zm, za)
                TH[:, a, b], U[:, a, b], V[:, a, b] = pr["theta_anom"], pr["u"], pr["v"]
        Xc, Zc = np.meshgrid(xs, zs)
        P = self.drv.pressure(Xc, Zc, centre[1])
        ci = np.arange(nx) + 0.5; cj = np.arange(ny) + 0.5
        Wx = np.stack([np.interp(ci, fx, np.eye(n)[q]) for q in range(n)], 1)   # (nx, n) linear weights
        Wy = np.stack([np.interp(cj, fy, np.eye(n)[q]) for q in range(n)], 1)
        up = lambda F: Wy @ F @ Wx.T
        return up(TH), up(U), up(V), up(P[None])[0]

    def _tables(self, st, geo, centre):
        import cupy as cp
        from cupyx.scipy.ndimage import gaussian_filter
        from gpuwm.core import constants as c
        from gpuwm.ingest.lateral_bc import _coupled_device_field_items
        Rv = c.RVOVRD; f64 = cp.float64
        W = self.W; nz, ny, nx = st.thp.shape; dx = geo["dx"]
        jj = cp.arange(ny)[:, None]; ii = cp.arange(nx)[None, :]
        d = cp.minimum(cp.minimum(ii, nx - 1 - ii), cp.minimum(jj, ny - 1 - jj))
        ring = (d >= W) & (d < self.ring); edge = d < W
        rm = lambda a: a[:, ring].mean(axis=1)
        em = lambda a: a[:, edge].mean(axis=1)[:, None, None]
        tm = bool(getattr(st, "use_theta_m", 0))
        qv = st.qv.astype(f64)
        thm = st.prognostic_theta().astype(f64)
        thd = thm / (1 + Rv * qv) if tm else thm
        thmm = thd * (1 + Rv * qv)
        uc = st.u[:, :, :nx].astype(f64); vc = st.v[:, :ny, :].astype(f64)
        phb = st.phb if st.phb.ndim == 3 else st.phb[:, None, None]
        zw = (phb + st.php).astype(f64) / c.G
        zc = 0.5 * (zw[1:] + zw[:-1]); zgc = zw[0]                     # each column's own level and ground heights
        zm_d = rm(zc)
        at_h = lambda pv: cp.interp(zc.ravel(), zm_d, pv).reshape(zc.shape)
        thd0, qv0, u0, v0 = rm(thd), rm(qv), rm(uc), rm(vc)
        zg = float(zgc[ring].mean())
        zm = cp.asnumpy(zm_d); za = zm - zg
        # dry-mass perturbation: linear in ground height over the ring (mub already holds the terrain)
        mupf = st.mup.astype(f64); zr, mr = zgc[ring], mupf[ring]
        vz = float(((zr - zr.mean()) ** 2).mean())
        bz = float(((zr - zr.mean()) * (mr - mr.mean())).mean()) / vz if vz > 1.0 else 0.0
        ps_out = float(self.drv.sample(centre[0], centre[1])["ps"])
        if getattr(self, "_mass_key", None) != id(st):
            self._mass_key = id(st); self._mass_ref = (float(mr.mean()), ps_out)
        mup0 = self._mass_ref[0] + (ps_out - self._mass_ref[1])
        mup_fit = mup0 + bz * (cp.clip(zgc, float(zr.min()), float(zr.max())) - float(zr.mean()))
        # outer pattern, zero-mean along the edge strips (the ring profile carries the local airmass)
        TH, U, V, P = (cp.asarray(a) for a in self._outer(geo, zm, za, nx, ny, centre))
        TH -= em(TH); U -= em(U); V -= em(V); P -= P[edge].mean()
        TH *= 0.0; U *= 0.0; V *= 0.0; P *= 0.0
        rx = (cp.arange(nx) + 0.5) / nx - 0.5; ry = (cp.arange(ny) + 0.5) / ny - 0.5
        dr_x = float(rx[nx - W:].mean() - rx[:W].mean()); dr_y = float(ry[ny - W:].mean() - ry[:W].mean())
        U -= ((U[:, :, nx - W:].mean(axis=(1, 2)) - U[:, :, :W].mean(axis=(1, 2))) / dr_x)[:, None, None] * rx[None, None, :]
        V -= ((V[:, ny - W:, :].mean(axis=(1, 2)) - V[:, :W, :].mean(axis=(1, 2))) / dr_y)[:, None, None] * ry[None, :, None]
        frames = [TH, TH]; wfr = [(U, V), (U, V)]; nfr = 0
        if self.use_fronts:
            fr, t_det = self.drv.fronts(centre[0], centre[1], 600e3)
            nfr = len(fr)
            if fr:
                since = max(0.0, getattr(self.drv, "target", t_det) - t_det) / self.drv.amp
                X = geo["x_west"] + (cp.arange(nx) + 0.5) * dx; Z = geo["z_south"] - (cp.arange(ny) + 0.5) * dx
                X, Z = cp.meshgrid(X, Z)
                kmax = int(np.searchsorted(za, self.depth)); sig = min(self.smooth / dx, nx / 2)
                frames = []; wfr = []
                for lag in (0.0, self.hold):
                    g = front_geometry(fr, since + lag, X, Z, xp=cp)
                    T = TH.copy()
                    if g is not None:
                        pat = front_target(g, cp.asarray(za[:kmax], f64)[:, None, None], xp=cp)
                        for k in range(kmax):
                            T[k] += max(0.0, 1.0 - za[k] / self.depth) * pat[k]
                        T -= em(T)
                    frames.append(T)
                    Uw, Vw = U, V
                    if g is not None and self.post > 0 and bool((g["kind"] == COLD).any()):
                        kw = int(np.searchsorted(za, self.wdepth))
                        zk = cp.asarray(za[:kw], f64)[:, None, None]
                        cf = front_target(g, zk, xp=cp, frac=True) * (g["kind"] == COLD)[None] \
                            * cp.clip(1.0 - zk / self.wdepth, 0.0, 1.0)
                        dny, dnx = cp.gradient(g["d"], dx)
                        nn = cp.maximum(cp.hypot(dnx, dny), 1e-6); ne, nn_ = dnx / nn, dny / nn
                        cfc = g["c"]
                        u0k = at_h(u0)[:kw]; v0k = at_h(v0)[:kw]
                        un0 = u0k * ne + v0k * nn_; ut0 = -u0k * nn_ + v0k * ne
                        dn = cp.maximum(self.post * cfc - un0, 0.0)
                        dt_ = cp.clip(-self.shear * cfc - ut0, -abs(self.shear * cfc), 0.0) if self.shear else 0.0
                        Uw = U.copy(); Vw = V.copy()
                        Uw[:kw] += cf * (dn * ne - dt_ * nn_)
                        Vw[:kw] += cf * (dn * nn_ + dt_ * ne)
                        self.last_wind = round(float(cp.abs(cf[0] * cfc).max() * self.post), 1)
                    wfr.append((Uw, Vw))
        c1h, c2h, c3h, c4h = (cp.asarray(a, f64)[:, None, None] for a in (st.c1h, st.c2h, st.c3h, st.c4h))
        dnw = cp.asarray(st.dnw, f64)[:, None, None]; ptop = float(st.p_top)

        def hydro(thm_, mu_):
            p = c3h * mu_[None] + c4h + ptop
            inc = -dnw * (c1h * mu_[None] + c2h) * (c.RD * thm_ * (p / c.P0) ** c.RCP / p)
            return cp.concatenate([cp.zeros((1, ny, nx), f64), cp.cumsum(inc, axis=0)], 0)

        mut = st.total_mu().astype(f64)
        ph_now = hydro(thmm, mut)
        phg = (phb - phb[0:1]).astype(f64)
        res_ring = (st.php.astype(f64) + phg - ph_now)[:, ring].mean(axis=1)[:, None, None]
        own = getattr(self, "_settle_key", None) != id(st)
        self.last_res = (round(float(cp.abs((st.php.astype(f64) + phg - ph_now) - res_ring)[:6][:, edge].max()), 1),
                         round(float(zgc[edge].max() - zgc[edge].min()), 0))
        zr_ = zc[:, ring]; zmk = zr_.mean(axis=1); dzr = zr_ - zmk[:, None]; var = (dzr ** 2).mean(axis=1)
        gz = lambda am: cp.gradient(am, zmk)

        def fit(a, eps=150.0 ** 2):
            """Per level: ring mean plus a slope against the columns' own heights (how the value really varies with
            elevation at that level, boundary layer included), shrunk to the profile's vertical gradient where the
            ring has little relief."""
            ar = a[:, ring]; am = ar.mean(axis=1)
            b = (((dzr * (ar - am[:, None])).mean(axis=1)) + eps * gz(am)) / (var + eps)
            return am[:, None, None] + b[:, None, None] * (zc - zmk[:, None, None])

        base_th = fit(thd)
        base_qv = cp.clip(fit(qv), 0.0, qv[:, ring].max(axis=1)[:, None, None])
        tk = base_th * (st.p.astype(f64) / 1e5) ** c.RCP                 # each column's own temperature
        cc = 17.67 * 243.5 / cp.maximum(tk - 29.65, 1.0) ** 2
        bnd = [1.0, 1.0]
        if self.bands is not None:
            k3 = int(np.argmin(np.abs(za - 3000.0)))
            self.bands.advance(float(st.elapsed_seconds), float(u0[k3]), float(v0[k3]))
            Xb = geo["x_west"] + (cp.arange(nx) + 0.5) * dx; Zb = geo["z_south"] - (cp.arange(ny) + 0.5) * dx
            Xb, Zb = cp.meshgrid(Xb, Zb)
            for i, lag in enumerate((0.0, self.hold)):
                B = cp.exp(self.bands.field(Xb, Zb, zc - zgc[None], lag, xp=cp)); bnd[i] = B / em(B)
        qsb = 0.622 * 611.2 * cp.exp(17.67 * (tk - 273.15) / cp.maximum(tk - 29.65, 1.0)) / st.p.astype(f64)
        dq = []
        for dth, b_ in zip(frames, bnd):
            q1 = base_qv * cp.exp(cp.clip(cc * dth, -0.5, 0.5))
            q1 = cp.minimum(q1 * b_, cp.maximum(q1, 0.97 * qsb)) - base_qv
            dq.append(q1 - em(q1))
        base_q0 = base_qv
        Ub = cp.concatenate([at_h(u0), at_h(u0)[:, :, -1:]], 2); Vb = cp.concatenate([at_h(v0), at_h(v0)[:, -1:, :]], 1)
        mloc = 0.0
        if self.local > 0:
            sg = self.reach / dx; rf = ring.astype(cp.float32)
            den = cp.maximum(gaussian_filter(rf, sg, mode="constant", truncate=3.0), 1e-4)
            zz = cp.asarray(za, f64)[:, None, None]
            sh = self.local * (1.0 - 0.65 * cp.clip((zz - 2000.0) / 4000.0, 0.0, 1.0))      # full in the lowest 2 km, a third from 6 km up

            def near(dev):
                g = gaussian_filter((dev * ring).astype(cp.float32), (0,) * (dev.ndim - 2) + (sg, sg), mode="constant", truncate=3.0) / den
                g = g.astype(f64)
                return g - (g[:, edge].mean(axis=1)[:, None, None] if g.ndim == 3 else g[edge].mean())

            base_th = base_th + sh * near(cp.clip(thd - base_th - frames[0], -self.dmax, self.dmax))
            base_qv = cp.clip(base_qv + sh * near(cp.clip(qv - base_qv - dq[0], -0.5 * base_qv, 0.5 * base_qv)), 0.0, qv[:, ring].max(axis=1)[:, None, None])
            du = sh * near(uc - at_h(u0) - wfr[0][0]); dv = sh * near(vc - at_h(v0) - wfr[0][1])
            Ub = Ub + cp.concatenate([du, du[:, :, -1:]], 2); Vb = Vb + cp.concatenate([dv, dv[:, -1:, :]], 1)
            mloc = self.local * near(mupf - mup_fit)
            if ANCHOR:
                X_, Y_ = cp.broadcast_to(rx[None, :], (ny, nx)), cp.broadcast_to(ry[:, None], (ny, nx)); q = mloc[edge]
                tx, ty_ = float((q * X_[edge]).sum() / (X_[edge] ** 2).sum()), float((q * Y_[edge]).sum() / (Y_[edge] ** 2).sum())
                mloc = mloc - self.untilt * (tx * X_ + ty_ * Y_); self.tilt = (round(tx), round(ty_))
        self.last_pull = None
        if self.anchor is not None and ANCHOR:
            ta, ua, va = self.anchor(zm, za); fs = free_share(za); a, b = self.pull
            sth, su, sv = (fs * np.clip(t - cp.asnumpy(r), -m, m) for t, r, m in ((ta, thd0, a), (ua, u0, b), (va, v0, b)))
            sT = at_h(cp.asarray(sth, f64)); base_th = base_th + sT
            base_qv = base_qv * cp.exp(cp.clip(cc * sT, -0.3, 0.3)); base_q0 = base_qv
            sU, sV = at_h(cp.asarray(su, f64)), at_h(cp.asarray(sv, f64))
            Ub = Ub + cp.concatenate([sU, sU[:, :, -1:]], 2); Vb = Vb + cp.concatenate([sV, sV[:, -1:, :]], 1)
            self.last_pull = tuple(round(float(np.abs(t - cp.asnumpy(r))[fs > 0].max()), 1) for t, r in ((ta, thd0), (ua, u0), (va, v0)))
        mup_t = mup_fit + mloc + P; mu_t = st.mub2d + mup_t
        out = []; tgt0 = None
        for i, dth in enumerate(frames):
            th_t = base_th + dth
            qv_t = cp.clip(base_qv + dq[i], 0.05 * base_q0, None)
            thm_t = th_t * (1 + Rv * qv_t) if tm else th_t
            Uw, Vw = wfr[i]
            Uf = Ub + cp.concatenate([Uw, Uw[:, :, -1:]], 2)
            Vf = Vb + cp.concatenate([Vw, Vw[:, -1:, :]], 1)
            php_t = st.php.astype(f64) + hydro(th_t * (1 + Rv * qv_t), mu_t) - ph_now if own else \
                hydro(th_t * (1 + Rv * qv_t), mu_t) + res_ring - phg
            ty = st.thp.dtype
            thb = st.thb if st.thb.ndim == 3 else st.thb[:, None, None]
            tgt = _TargetState(st, u=Uf.astype(ty), v=Vf.astype(ty), thp=(thm_t - thb).astype(ty),
                               qv=qv_t.astype(ty), php=php_t.astype(ty), mup=mup_t.astype(ty),
                               _mu=(st.mub2d + mup_t).astype(ty))
            if tgt0 is None:
                tgt0 = (th_t, qv_t, mu_t, Uf, Vf)
            out.append(self._sides(_coupled_device_field_items(tgt), st, cp.zeros_like(st.w)))
        th_t, qv_t, mu_t, Uf, Vf = tgt0
        dif = dict(th=(th_t - thd)[0], qv=(qv_t - qv)[0] * 1e3, mu=mu_t - mut,
                   u=(Uf[:, :, :nx] - uc)[2], v=(Vf[:, :ny, :] - vc)[2])
        sl = dict(south=(slice(0, W), slice(None)), north=(slice(ny - W, ny), slice(None)),
                  west=(slice(None), slice(0, W)), east=(slice(None), slice(nx - W, nx)))
        mis = {s: tuple(round(float(dif[k][sl[s]].mean()), 2) for k in ("th", "qv", "mu", "u", "v")) for s in sl}
        e = lambda a: cp.asnumpy(a[edge]) if a.ndim == 2 else cp.asnumpy(a[0][edge])
        self.last = dict(off_th_u_v=self.last_pull, tilt_pa=self.tilt, dth0=(round(float(e(frames[0]).min()), 2), round(float(e(frames[0]).max()), 2)),
                         du0=round(float(np.abs(e(U)).max()), 1), dps_hpa=round(float(np.abs(e(P)).max()) / 100, 2),
                         fronts=nfr, post_u=getattr(self, "last_wind", 0.0), base_t0=round(float(thd0[0]), 1), base_u=(round(float(u0[2]), 1), round(float(v0[2]), 1)),
                         res_k0_5_maxdphi_relief=getattr(self, 'last_res', None), mu_dz=round(bz, 3), mass_drift_pa=round(float(mr.mean()) - mup0, 1), mis_th_qv_mu_u_v=mis)
        return out[0], out[1]
