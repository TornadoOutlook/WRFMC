"""Weather of the hours a player sleeps through: hourly maps of rain, snow and wind from the large-scale
model, since the local model does not run then."""
import numpy as np
from scipy.ndimage import gaussian_filter, map_coordinates
import storms

G = 9.81
SHOWER_H = 1.5
TOP = 6.0               # mm/h the mountains alone bring at most
RISE = 0.25             # share of the lifted air's water that reaches the ground


def _qsat(t, p):
    e = 611.2 * np.exp(17.67 * (t - 273.15) / (t - 29.65)); return 0.622 * e / np.maximum(p - e, 1.0)


def snowy(t):
    """Share falling as snow, as in the sidecar's export: all at 0 C, none at 1.5 C."""
    return np.clip((274.65 - t) / 1.5, 0, 1)


def lifted(h, d, t2, s):
    """mm/h of the air the mountains lift, over the ground h (m, cells of d m), at its temperatures t2 (K), in the
    outer sample s (u1 v1 m/s, rh 0-1)."""
    hs = gaussian_filter(h, 4000.0 / d, mode="nearest"); dy, dx = np.gradient(hs, d)
    w = np.clip(s["u1"] * dx + s["v1"] * dy, -1.0, 1.0)                            # m/s the ground lifts the wind
    q = _qsat(t2, 1e5 * np.exp(-np.maximum(h, 0) / 8000.0)); wet = np.clip((s["rh"] - 0.60) / 0.25, 0, 1)
    oro = RISE * 1.2 * np.exp(-np.maximum(h, 0) / 9000.0) * q * w * 3600.0 * wet
    # what forms takes 10-20 minutes to fall: carried downwind, over the crest
    sp = float(np.hypot(np.mean(s["u1"]), np.mean(s["v1"]))); far = min(sp * 900.0, 15e3) / d
    if sp > 0.5:
        sh = (far * float(np.mean(s["v1"])) / sp, far * float(np.mean(s["u1"])) / sp); J, I = np.mgrid[0:h.shape[0], 0:h.shape[1]].astype(float)
        oro = map_coordinates(oro, [J - 0.6 * sh[0], I - 0.6 * sh[1]], order=1, mode="nearest")
    return TOP * np.tanh(np.maximum(gaussian_filter(oro, 2500.0 / d, mode="nearest"), 0) / TOP)


def _day(s):
    """-1 (coldest, 05:30) to 1 (warmest, 15:00) by the second of the day."""
    h = (s / 3600.0 - 5.5) % 24.0; return -np.cos(np.pi * h / 9.5) if h < 9.5 else np.cos(np.pi * (h - 9.5) / 14.5)


def trend(log, now):
    """(mean mm/h of the hours before, recent ones counting more; growth per hour of it, as a log) from [(time s, mean
    mm/h)]."""
    q = [(max((now - t) / 3600.0, 0.0), r) for t, r in log if 0 <= now - t <= 3 * 3600.0]
    if len(q) < 3: return (float(np.mean([r for _, r in q])) if q else None), 0.0
    a = np.array(q); w = np.exp(-a[:, 0]); m = float((w * a[:, 1]).sum() / w.sum())
    if np.ptp(a[:, 0]) < 0.6: return m, 0.0
    return m, float(np.clip(-np.polyfit(a[:, 0], np.log(a[:, 1] + 0.05), 1, w=np.sqrt(w))[0], -0.7, 0.5))


def full(a, n):
    """A coarse sample (5 x 5 over the grid, corners at its corners) at n x n cells."""
    a = np.asarray(a, float)
    if a.ndim == 0: return np.full((n, n), float(a))
    k = np.linspace(0, a.shape[0] - 1, n); J, I = np.meshgrid(k, k, indexing="ij"); return map_coordinates(a, [J, I], order=1, mode="nearest")


def hours(now, first, samples, dts, sod):
    """Yields (t2 K, rain mm/h, snow mm/h, wx, wz) per step."""
    n = now["h"].shape[0]; f = lambda s: {k: full(v, n) for k, v in s.items()}
    s0 = f(first); past = now.get("past"); past = float(np.mean(now["rate"])) if past is None else past; up = now.get("trend", 0.0)
    night = None; air = now.get("air"); shown = now["rate"]
    if air is not None:
        inst = now.get("inst"); inst = now["rate"] if inst is None else inst; night = storms.Night(inst, now["d"], air, 0.0, up, now.get("seed", 0))
        shown = night.rest * float(np.clip(0.5 + 0.5 * now["rate"].sum() / max(inst.sum(), 1e-6), 0.5, 1.0))
        share = 1 - float(night.rest.sum()) / float(inst.sum()) if inst.sum() > 0 else 1.0 if air["cape"] >= 400.0 else 0.0
        share = max(share, 0.7 * float(np.clip((air["cape"] - 400.0) / 800.0, 0, 1)) * float(np.clip(1 - np.mean(s0["rain"]) / max(past, 1e-3), 0, 1)))
        night.level = share * past; past = past - night.level; now["night"] = night
        q0 = float(np.mean(s0["rh"] * _qsat(now["t2"], 1e5 * np.exp(-np.maximum(now["h"], 0) / 8000.0))))
    m0, e0 = max(0.0, float(past - np.mean(s0["rain"]))), float(np.mean(lifted(now["h"], now["d"], now["t2"], s0)))
    k = float(np.clip((m0 + 0.05) / (e0 + 0.05), 0.15, 3.0)); el = 0.0
    # unstable air keeps its showers going longer; they travel with the wind some 3 km up
    last = SHOWER_H * (1 + 1.5 * np.clip((0.0 if air is not None else now.get("cape", 0.0)) / 1500.0, 0, 1)); mx = my = 0.0; J, I = np.mgrid[0:n, 0:n].astype(float); rim = float(np.mean(shown))
    sp0 = np.maximum(np.hypot(s0["u1"], s0["v1"]), 2.0)
    for s, dt in zip(samples, dts):
        mid = (el + 0.5 * dt) / 3600.0; s = f(s); clear = 1 - 0.8 * np.clip((s["rh"] - 0.55) / 0.3, 0, 1)
        t = now["t2"] + 0.6 * (s["theta"] - s0["theta"]) + 3.0 * clear * (_day(sod + el + 0.5 * dt) - _day(sod))
        ux, vy = (0.65 * float(np.mean(s[a])) + 0.35 * float(np.mean(s.get(b, s[a]))) for a, b in (("u1", "u2"), ("v1", "v2")))
        w = np.exp(-mid / last); old = map_coordinates(shown, [J - (my + 0.5 * vy * dt) / now["d"], I - (mx + 0.5 * ux * dt) / now["d"]], order=1, mode="constant", cval=rim)
        mx += ux * dt; my += vy * dt
        old = gaussian_filter(old, (3000.0 + 8000.0 * mid) / now["d"], mode="nearest") * np.exp(up * 2.0 * (1 - np.exp(-mid / 2.0)))
        wide, conv = s["rain"], 0.0
        if night is not None:
            # warmer or moister air has more energy (some 160 J/kg a K, 350 a g/kg), the cool of the night takes some
            dt_, day = 0.6 * float(np.mean(s["theta"] - s0["theta"])), _day(sod + el + 0.5 * dt)
            q = float(np.mean(s["rh"] * _qsat(now["t2"] + dt_, 1e5 * np.exp(-np.maximum(now["h"], 0) / 8000.0)))); cape = max(0.0, air["cape"] + 160.0 * float(np.mean(t - now["t2"])) + 350e3 * (q - q0))
            part = float(np.clip((cape - 200.0) / 1000.0, 0, 0.6)); wide = wide * (1 - part); lift = float(np.mean(s["rain"])); now.setdefault("capes", []).append(cape)
            conv = night.step(el / 3600.0, (el + dt) / 3600.0, cape, float(np.tanh(lift)), 0.5 + 0.5 * day, part * lift)
        r = w * old + (1 - w) * (wide + k * lifted(now["h"], now["d"], t, s)) + conv; r = np.where(r < 0.02, 0, r)
        g = np.clip(np.hypot(s["u1"], s["v1"]) / sp0, 0.4, 2.5); sn = r * snowy(t)
        el += dt; yield t, r - sn, sn, now["wx"] * g, now["wz"] * g


def lie(swe, depth, t, rain, snow, H):
    """Lying snow (mm of water, m deep) H hours on: new snow (fluffier the colder), thaw, settling. The rates are
    SnowMap's."""
    tc = t - 273.15; swe, depth = np.maximum(swe, 0), np.maximum(depth, 0)
    new = snow * H; swe = swe + new; depth = depth * (1 - 0.01 * H) + new * np.clip(1 + (-tc - 5) * 0.05, 0.6, 1.6) / 100.0
    thaw = np.minimum(swe, np.maximum(tc, 0) * (0.17 + 0.0125 * rain) * H); left = np.where(swe > 1e-6, 1 - thaw / np.maximum(swe, 1e-6), 0)
    swe, depth = swe * left, depth * left; return swe, np.maximum(depth, swe / 500.0)


def onto(field, x0, zs, d, e):
    """field (root: west edge x0, south edge zs, cells d) on the cells of a remembered grid e; NaN outside the
    root."""
    ny, nx = e["sfc"]["snow"].shape
    j = (zs - e["zs"] + (np.arange(ny) + 0.5) * e["d"]) / d - 0.5; i = (e["x0"] - x0 + (np.arange(nx) + 0.5) * e["d"]) / d - 0.5; n = field.shape
    J, I = np.meshgrid(j, i, indexing="ij"); o = map_coordinates(field, [J, I], order=1, mode="nearest")
    return np.where((J > -0.5) & (J < n[0] - 0.5) & (I > -0.5) & (I < n[1] - 0.5), o, np.nan)


def fall_on(e, steps, x0, zs, d):
    """The steps (t2, rain, snow, hours) on the lying snow of one remembered grid, in place."""
    s = e["sfc"]; old = np.asarray(s["snow"], float); swe, dep = old.copy(), np.asarray(s.get("snowh", old / 100.0), float).copy(); ok = None
    for t, r, sn, H in steps:
        a, b, c = (onto(v, x0, zs, d, e) for v in (t, r, sn)); ok = np.isfinite(a)
        if not ok.any(): return False
        w2, d2 = lie(swe, dep, np.where(ok, a, 270.0), np.where(ok, b, 0), np.where(ok, c, 0), H); swe, dep = np.where(ok, w2, swe), np.where(ok, d2, dep)
    typ = np.asarray(s["snow"]).dtype; s["snow"] = swe.astype(typ)
    if "snowh" in s: s["snowh"] = dep.astype(typ)
    if "snowc" in s: s["snowc"] = np.where(swe > old + 0.1, np.maximum(s["snowc"], np.clip(swe / 10.0, 0, 1)), np.where(swe < old - 0.1, np.minimum(s["snowc"], np.clip(swe / 10.0, 0, 1)), s["snowc"])).astype(typ)
    return True
