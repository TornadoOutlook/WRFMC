"""Climate of any place in an ArWen world: what a local domain built there would start with. Used by the
large-scale maps."""
import importlib.util, os, sys

import numpy as np

import env


def _twin(name, **over):
    fn = os.path.join(os.path.dirname(os.path.abspath(__file__)), name + ".py")
    spec = importlib.util.spec_from_file_location("chart_" + name, fn); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    for k, v in over.items(): setattr(m, k, v)
    return m


def latitude(p):
    """0-90 for degrees counted on over the pole and round the globe."""
    p = (np.asarray(p, float) + 90) % 360; return np.abs(np.where(p <= 180, p - 90, 270 - p))


def by_latitude(p):
    p = latitude(p); t = np.maximum(-18.0, 31 - 0.62 * (p - 15) - 0.012 * np.maximum(0.0, p - 50) ** 2)
    return t - 1.5 * np.log1p(np.exp((t - 26.5) / 1.5))


def north_south(l, lat, y):
    """K warmer (+) or colder than the middle of the map: Steer.northSouth."""
    y = np.asarray(y, float); old = -8 * np.sin(2 * np.pi * y / l.L)
    if l.climate < 2: return old
    s = l.far(y); return (1 - s) * old + s * (by_latitude(lat + y / 111.2e3) - (31 - 0.62 * max(0.0, lat - 15)))


def sea_level_t(l, lat, x, y):
    """Mean sea-level temperature (C) of a year at x east, y north: Steer.seaLevelT and what the terrain network makes
    of it."""
    d, c, e = l.at(l.dry, x, y), l.at(l.cool, x, y), np.maximum(l.at(l.elev, x, y), 0.0) / 1000
    t = 31 - 0.62 * max(0.0, lat - 15) + north_south(l, lat, y) + 2 * d - 4 * c
    return t - 1.89 - 0.89 * d + 4.73 * c + 0.83 * l.at(l.ridge, x, y) + 0.14 * l.at(l.lnd, x, y) - 0.95 * np.minimum(e, 4.0) + 0.33 * l.at(l.inner, x, y) + 0.25 * (t - 15) + (1 - np.clip(l.at(l.lnd, x, y), 0, 1)) * l.current(x, y)


def ground_rh(l, t, x, y):
    """Humidity (0-1) the biomes there give the air: rain of the year (Steer.rainYear) against what the warmth uses
    up."""
    wet = 700 + 500 * np.clip((-np.asarray(y) - 100e3) / 1000e3, -0.5, 1)
    rain = np.maximum(90, wet * (1 - 0.95 * np.minimum(1, l.at(l.dry, x, y))) + 450 * l.at(l.ridge, x, y))
    s = 0.25
    fall = 0.75 / (1 + np.exp(-np.clip((np.log(rain) - 4.95 - 0.116 * (t - 15)) / s, -40, 40))); f = l.at(l.lnd, x, y)
    return np.clip(f * (0.35 + 0.40 * fall) + (1 - f) * 0.78, 0.3, 0.8)


class Places:
    def __init__(self, land, lat, seed, t_s, ztop):
        self.land, self.lat = land, lat
        self.sc = _twin("sounding"); self.cp = _twin("coupling", SC=self.sc)
        self.sm = _twin("synmaps", SC=self.sc); self.sm.__dict__.update({k: getattr(self.cp, k) for k in
                        ("air_rh", "mixed_rh", "near_surface_share", "qsat", "rh_shape", "shape_theta", "soft_anom", "support", "w_profile", "wind_profile")})
        z = self.z = np.linspace(0.0, ztop, 151); self.T = np.arange(250.0, 305.1, 2.5) + env.now["temp"]
        def col(t, e=None): self.sc.EML = e; return self.sc.column(z, t, seed, t_s, env.now["cap"], env.now["lapse"])
        self.E = np.array([-2.0, -1.0, 0.0, 1.0, 2.0, 3.0])
        self.th = np.stack([[col(t, e)[0] for t in self.T] for e in self.E])
        mid = 273.15 + 31 - 0.62 * max(0.0, lat - 15) + env.now["temp"]; th, ex = col(mid, 0.0)
        self.base = dict(z=z, theta=th, exner=ex, p_surf=1e5)

    def at(self, x, y, date, eml=0.0):
        """eml: SynopticDriver.eml_at() there. For synmaps.derive: rh and column(heights) -> theta (heights, ny,
        nx)."""
        l = self.land; f = l.at(l.lnd, x, y); t = sea_level_t(l, self.lat, x, y)
        rh = ground_rh(l, t, x, y)
        if env.now["dew"] != 0.0: rh = np.clip(rh * env.humidity(), 0.05, 0.92)
        t = np.clip(273.15 + t + f * l.season(x, y, date) + (1 - f) * l.season(x, y, date, sea=True), 250.0, 305.0) + env.now["temp"]
        q = (t - self.T[0]) / 2.5; i = np.clip(q.astype(int), 0, self.T.size - 2); w = q - i
        r = np.clip(np.broadcast_to(np.asarray(eml, float), t.shape) - self.E[0], 0.0, self.E[-1] - self.E[0] - 1e-6); j = r.astype(int); g = r - j

        def column(zs):
            a = np.stack([[np.interp(zs, self.z, r) for r in b] for b in self.th]).transpose(2, 0, 1)
            return (1 - g) * ((1 - w) * a[:, j, i] + w * a[:, j, i + 1]) + g * ((1 - w) * a[:, j + 1, i] + w * a[:, j + 1, i + 1])
        return dict(t=t, rh=rh, column=column)
