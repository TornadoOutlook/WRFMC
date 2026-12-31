"""ArWen Weather sidecar: runs the weather model for the Minecraft mod. Serves one client at a time over TCP
(default 127.0.0.1:25599). The mod sends HELLO, its position about once a second, and terrain on request. The
sidecar builds a coarse outer and a fine inner domain over that terrain, runs them at the chosen speed and
streams TIME and FIELDS back."""
import argparse, collections, fcntl, gc, json, os, queue, socket, sys, threading, time, traceback
from dataclasses import replace
from datetime import date, datetime, timedelta, timezone
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from protocol import (Conn, decode_json, decode_binary, HELLO, TERRAIN_REQ, TERRAIN, PLAYER, TIME, FIELDS,
                      STATUS, BYE, CONFIG, NAMES)
PAST = 11                   # sidecar to mod: the hours slept through, a map each
PROBE = 10
import landuse
import env
import sounding as SC
from coupling import air_target, support, support_depth, TAU_LOW, SynopticDriver, LocalForcing, FrontForcing, EdgeFeed, MoistBands, rh_shape, wind_profile, near_surface_share, air_rh, mixed_rh

K = 3.0
NP, NC, RATIO, NZ = 256, 255, 3, 60
ZTOP = 15000.0
TERRAIN_KEYS = ("ground", "surface", "biome", "tsl", "lapse", "rain")
TAPER = 16                  # root cells blended to a common edge height
FLUX_TAPER = int(os.environ.get("ARWEN_FLUX_TAPER", "24"))
MAX_SLOPE = 0.7
EDGE_MARGIN = TAPER + 4
MODES = {
    "realtime": dict(speed=1.0, dx=600.0, dts=(6.0, 5.0, 4.0, 3.0), cadence=30.0),
    "day1h": dict(speed=24.0, dx=600.0, dts=(6.0, 5.0, 4.0, 3.0), cadence=30.0),     # (4 s: the longest step with 4 acoustic steps)
}
MAX_CR = 0.7
ARWEN = "3.1.4"             # the version in requirements.txt: the sidecar adjusts parts of it that others may have changed


CR_BUILD, CR_RUN = 1.2, 1.4


def air_cr(u, v, w, z, dx):
    xp = _xp(u); h = xp.abs(u[:, :, 1:] + u[:, :, :-1]) * 0.5 + xp.abs(v[:, 1:] + v[:, :-1]) * 0.5
    c = xp.abs(w[1:-1]) / xp.maximum(z[1:] - z[:-1], 1.0); c = xp.maximum(xp.concatenate([c, c[-1:]]), xp.concatenate([c[:1], c]))
    return float((h / dx + c).max())


def pick_dt(m, u, v, failed=False, cr=0.0):
    """Longest root step the large-scale wind allows; the shortest one after a model failure."""
    sp = float(np.max(np.abs(u) + np.abs(v)))
    ok = [d for d in m["dts"] if sp * d / m["dx"] <= MAX_CR and cr * d <= CR_BUILD]
    return (m["dts"][-1] if failed or not ok else ok[0]), sp


LOCK_PATH = os.path.expanduser(os.environ.get("ARWEN_WEATHER_LOCK", "~/.cache/arwen-weather/gpu.lock"))
G = 9.81
RUN_S = 3600.0 * 24 * 400


def set_size(e, q):
    """Root and nest cells per side for the next build (Model tab: outer and inner domain)."""
    global NP, NC, NZ
    NP, NC, NZ = env.grid(e, q)


LIGHT_RADT = 6.0        # model minutes between radiation updates in light quality
_WIDE = []


def radiation_batches(narrow):
    """gpuwm widens its radiation batches up to 4x while the card has free memory; narrow keeps the single width (a
    workspace size only, the results are bitwise the same). Set on the class in memory, no ArWen file changes."""
    from gpuwm.core import rrtmg_legacy as rl
    if not _WIDE:
        _WIDE.append(rl.RRTMGLegacyRadiation.WIDE_CHUNK_FACTORS)
    rl.RRTMGLegacyRadiation.WIDE_CHUNK_FACTORS = () if narrow else _WIDE[0]


def card_memory():
    """Free and total bytes of the graphics card. In Windows CUDA does not count what the game and the desktop hold, so the
    driver is asked too (NVML, the numbers of nvidia-smi)."""
    import ctypes
    import cupy as cp
    try:
        free, total = cp.cuda.runtime.memGetInfo()
    except cp.cuda.runtime.CUDARuntimeError as e:       # so full that CUDA itself does not start
        if "out of memory" not in str(e): raise
        return 0, 0
    try:
        nvml = ctypes.CDLL("nvml.dll" if os.name == "nt" else "libnvidia-ml.so.1")
        card, m = ctypes.c_void_p(), (ctypes.c_ulonglong * 3)()         # m: total, free, used
        if not (nvml.nvmlInit_v2() or nvml.nvmlDeviceGetHandleByPciBusId_v2(cp.cuda.Device().pci_bus_id.encode(), ctypes.byref(card))
                or nvml.nvmlDeviceGetMemoryInfo(card, m)):
            free = min(free, m[1])
    except (OSError, AttributeError):       # no NVML here
        pass
    return free, total


class Later:
    """Host copies of GPU arrays that arrive while the model goes on: calling it queues a copy and gives the (pinned)
    array it will be in; wait() (on another thread) returns once all of them are filled."""
    def __init__(self):
        self.ev = None

    def __call__(self, v):
        import cupy as cp, cupyx
        v = v if v.flags.c_contiguous else cp.ascontiguousarray(v).reshape(v.shape)
        host = cupyx.empty_pinned(v.shape, v.dtype)
        v.get(out=host, blocking=False)
        return host

    def seal(self):
        import cupy as cp
        self.ev = cp.cuda.Event(disable_timing=True); self.ev.record()

    def wait(self):
        self.ev.synchronize()


_RING = []


def ring_inflow(a, dd, w, axis):
    """a (z, y, x), a wind component on its faces along axis (0: u, 1: v): add the inward wind dd (per level) x w[r]
    on the r-th ring of faces from each of its two edges (r = 1..len(w) - 1), rings without their corners."""
    import cupy as cp
    if not _RING:
        _RING.append(cp.ElementwiseKernel("raw T dd, raw T w, int32 n, int32 ny, int32 nx, int32 axis", "T a", """
            const int k = i / (ny * nx), j = (i / nx) % ny, m = i % nx;
            const int f = axis ? j : m, c = axis ? m : j, nf = (axis ? ny : nx) - 1, nc = axis ? nx : ny;   // face and cell counts
            const bool hi = 2 * f > nf; const int r = hi ? nf - f : f;
            if (r >= 1 && r <= n && c >= r && c < nc - r) { const T g = dd[k] * w[r]; a = hi ? a - g : a + g; }
            """, "mcw_ring_inflow"))
    _RING[0](dd, w, w.size - 1, a.shape[1], a.shape[2], axis, a)


def sound_steps(dt, dx):
    """Acoustic steps per model step: the fewest (even) that keep sound below 0.57 cells per small step."""
    n = 4
    while 340.0 * dt / (n * dx) > 0.57:
        n += 2
    return n


class TerrainError(RuntimeError):
    pass


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


class Rebuild(Exception):
    def __init__(self, msg, carry=False):
        super().__init__(msg); self.carry = carry


class Closed(Exception):
    pass


# World atmosphere

HYDRO = ("qv", "qc", "qr", "qi", "qs", "qg", "nc", "nr", "ni", "ns", "ng", "qnr", "qni", "qns", "qng", "qnc")
RAMP = 8                     # cells over which carried weather blends into the fresh state


def smooth(a, iters):
    for _ in range(iters):
        a = 0.5 * a + 0.125 * (np.roll(a, 1, 0) + np.roll(a, -1, 0) + np.roll(a, 1, 1) + np.roll(a, -1, 1))
    return a


def edge_weight(n, band, width=RAMP, nx=None):
    """(n, nx or n) weight: 0 within band cells of the edge, cosine ramp to 1 over width cells."""
    r = lambda m: np.clip((np.minimum(np.arange(m), np.arange(m)[::-1]) - band) / width, 0, 1)
    w = np.minimum(r(n)[:, None], r(n if nx is None else nx)[None, :])
    return 0.5 - 0.5 * np.cos(np.pi * w)


HOT, HOTTEST = 304.0, 313.0      # K, mean of day and month at sea level


def hot_mean(t):
    """The hottest places on Earth have a July mean of 38-39 C (Death Valley, Kuwait); Terrain Diffusion's deserts
    with a summer on top go beyond 42."""
    d = HOTTEST - HOT
    return t if t <= HOT else HOT + d * (1.0 - float(np.exp(-(t - HOT) / d)))


def world_profile(root, seed, dx=600.0, t_s=0.0):
    """Initial atmosphere from the Minecraft world: biome temperature and rainfall, terrain and water."""
    h, water = root["h"], root["water"]
    tsea = root["tclim"] + 0.0065 * h
    t_mean = hot_mean(max(float(tsea.mean()) - env.now["temp"], 250.0)) + env.now["temp"]
    z = np.linspace(0.0, ZTOP, 151)
    theta, exner = SC.column(z, t_mean, seed, t_s, env.now["cap"], env.now["lapse"])
    n = h.shape[0]
    from scipy.ndimage import gaussian_filter
    sig = max(1.0, 10000.0 / dx)
    anom = np.clip(0.35 * gaussian_filter(tsea - float(tsea.mean()), sig, mode="wrap"), -3.0, 3.0) * edge_weight(n, TAPER // 2, 3 * RAMP)
    rh_s = np.where(water, 0.78, np.clip(0.35 + 0.40 * root["wet"], 0.3, 0.8))
    rh_s = gaussian_filter(rh_s, sig / 2, mode="wrap")
    if t_mean > HOT:
        es = lambda c: np.exp(17.67 * c / (c + 243.5)); rh_s = np.where(water, rh_s, rh_s * es(HOT - 273.15) / es(t_mean - 273.15))
    if env.now["dew"] != 0.0:
        rh_s = np.clip(rh_s * env.humidity(), 0.05, 0.92)
    rng = np.random.default_rng(seed & 0xFFFFFFFF)
    wd = rng.uniform(0, 2 * np.pi)
    spd = 4.0 + 10.0 * np.minimum(z / 10000.0, 1.0)
    veer = np.minimum(z / 3000.0, 1.0) * 0.4
    u = -spd * np.sin(wd + veer); v = -spd * np.cos(wd + veer)
    u, v = env.wind(u, v, z)
    return dict(z=z, theta=theta, exner=exner, p_surf=1e5, anom=anom, rh_s=rh_s, u=u, v=v,
                t_mean=t_mean, wdir=round(float(np.degrees(wd)) % 360))


def world_moisture(prof, h, z, th, bands=None):
    """qv for dry theta th at heights z (nz, ny, nx) over terrain h; bands: log-RH multiplier (nz, ny, nx)."""
    ex = np.interp(z, prof["z"], prof["exner"])
    p = 1e5 * ex ** (1 / 0.2857); t = th * ex
    es = 611.2 * np.exp(17.67 * (t - 273.15) / (t - 29.65)); qs = 0.622 * es / np.maximum(p - es, 1.0)
    rh = prof["rh_s"][None] * rh_shape(z - h[None]) * SC.dry_layer(z, env.now["cap"])
    rh = mixed_rh(rh, z - h[None], t, p)
    if bands is not None:
        rh = rh * np.exp(bands)
    rh = np.minimum(SC.rh_texture(z, rh), 0.97)
    return np.minimum(rh * qs, env.qv_cap())


# Weather carry-over across rebuilds

def _xp(a):
    import cupy as cp
    return cp.get_array_module(a)


def vinterp(f, zo, zn):
    """Column-wise linear interpolation in height, clamped ends. f, zo: (nz, ny, nx); zn: (nzn, ny, nx)."""
    xp = _xp(f); nz = zo.shape[0]
    idx = xp.stack([(zo < zn[k][None]).sum(axis=0) for k in range(zn.shape[0])])
    lo = xp.clip(idx - 1, 0, nz - 2); hi = lo + 1
    zl = xp.take_along_axis(zo, lo, 0); zh = xp.take_along_axis(zo, hi, 0)
    fr = xp.clip((zn - zl) / xp.maximum(zh - zl, 1e-3), 0.0, 1.0)
    return xp.take_along_axis(f, lo, 0) * (1 - fr) + xp.take_along_axis(f, hi, 0) * fr


def face_z(z, axis):
    """Heights at u (axis 2) or v (axis 1) faces from cell-centre heights, edges replicated."""
    xp = _xp(z)
    first = xp.take(z, [0], axis=axis); last = xp.take(z, [z.shape[axis] - 1], axis=axis)
    zz = xp.concatenate([first, z, last], axis=axis)
    n = zz.shape[axis]
    return 0.5 * (xp.take(zz, xp.arange(0, n - 1), axis=axis) + xp.take(zz, xp.arange(1, n), axis=axis))


def _sample(a, fj, fi):
    xp = _xp(a); nyo, nxo = a.shape[1:]
    fj = np.clip(fj, 0, nyo - 1); fi = np.clip(fi, 0, nxo - 1)
    j0 = np.minimum(np.floor(fj).astype(int), max(nyo - 2, 0)); i0 = np.minimum(np.floor(fi).astype(int), max(nxo - 2, 0))
    tj = xp.asarray(np.clip(fj - j0, 0, 1), dtype=a.dtype)[None, :, None]
    ti = xp.asarray(np.clip(fi - i0, 0, 1), dtype=a.dtype)[None, None, :]
    j1 = np.minimum(j0 + 1, nyo - 1); i1 = np.minimum(i0 + 1, nxo - 1)
    r0 = a[:, j0]; r1 = a[:, j1]
    top = r0[:, :, i0] * (1 - ti) + r0[:, :, i1] * ti
    bot = r1[:, :, i0] * (1 - ti) + r1[:, :, i1] * ti
    return top * (1 - tj) + bot * tj


RAIN_WINDOW_S = 60.0
_TEST_EXPORT_DELAY = float(os.environ.get("ARWEN_TEST_EXPORT_DELAY", "0") or 0)


_VNOISE = None


def _cell_noise(x, y, z, seed):
    import cupy as cp
    global _VNOISE
    if _VNOISE is None:
        _VNOISE = cp.ElementwiseKernel(
            "float32 x, float32 y, float32 z, uint32 seed", "float32 o", """
            const float WH[3] = {1600.f, 4000.f, 10000.f}, WV[3] = {3500.f, 6000.f, 9000.f}, A[3] = {0.25f, 0.4f, 0.35f};
            float acc = 0.f;
            for (int k = 0; k < 3; ++k) {
                // rotate each octave differently so the lattices do not line up into axis-aligned rows
                const float CA[3] = {0.955f, 0.362f, -0.737f}, SA[3] = {0.296f, 0.932f, 0.676f};
                float px = (x * CA[k] - y * SA[k]) / WH[k], py = (x * SA[k] + y * CA[k]) / WH[k], pz = z / WV[k];
                float fx = floorf(px), fy = floorf(py), fz = floorf(pz);
                float tx = px - fx, ty = py - fy, tz = pz - fz;
                tx = tx * tx * (3.f - 2.f * tx); ty = ty * ty * (3.f - 2.f * ty); tz = tz * tz * (3.f - 2.f * tz);
                int ix = (int)fx, iy = (int)fy, iz = (int)fz;
                float c[8];
                for (int n = 0; n < 8; ++n) {
                    unsigned int h = (unsigned int)(ix + (n & 1)) * 73856093u ^ (unsigned int)(iy + ((n >> 1) & 1)) * 19349663u
                                   ^ (unsigned int)(iz + (n >> 2)) * 83492791u ^ (seed + 0x9e3779b9u * (unsigned int)(k + 1));
                    h ^= h >> 16; h *= 0x7feb352du; h ^= h >> 15; h *= 0x846ca68bu; h ^= h >> 16;
                    c[n] = (float)(h & 0xffffffu) / 16777215.f;
                }
                float x0 = c[0] + (c[1] - c[0]) * tx, x1 = c[2] + (c[3] - c[2]) * tx;
                float x2 = c[4] + (c[5] - c[4]) * tx, x3 = c[6] + (c[7] - c[6]) * tx;
                float y0 = x0 + (x1 - x0) * ty, y1 = x2 + (x3 - x2) * ty;
                acc += A[k] * (y0 + (y1 - y0) * tz);
            }
            // sum of 3 smoothed uniforms: mean 0.5, sd ~0.11 (measured); normal-CDF remap to ~uniform
            o = normcdff((acc - 0.5f) / 0.11f);
            """, "arwen_cell_noise")
    return _VNOISE(x.astype(cp.float32), y.astype(cp.float32), z.astype(cp.float32), cp.uint32(seed & 0xFFFFFFFF))


def _snapf(f):
    r = np.round(f)
    return np.where(np.abs(f - r) < 1e-4, r, f)


def carry(old, zo, zn, geo, fresh, band_old, band_new, ramp=RAMP, match=False, stag=0):
    """Same spacing and whole-cell offset is an exact shift; a different spacing (speed change: 600 m <-> 300 m) is
    bilinear, box-averaged first when coarsening."""
    xp = _xp(fresh)
    x0o, zso, do, x0n, zsn, dn = geo
    nz, ny, nx = fresh.shape; nyo, nxo = old.shape[1:]
    hj = 0.0 if stag == 1 else 0.5; hi = 0.0 if stag == 2 else 0.5
    fj = _snapf((zso - zsn + (np.arange(ny) + hj) * dn) / do - hj)
    fi = _snapf((x0n - x0o + (np.arange(nx) + hi) * dn) / do - hi)
    r = dn / do
    dold = np.minimum(np.minimum(fj, nyo - 1 - fj)[:, None], np.minimum(fi, nxo - 1 - fi)[None, :])
    w = 0.5 - 0.5 * np.cos(np.pi * np.clip((dold - band_old) / (ramp * r), 0, 1))
    w = np.minimum(w, edge_weight(ny, band_new, nx=nx))
    if band_old < 0:
        w = np.ones_like(w)
    if not (w > 0).any():
        return fresh, 0.0
    src, zsrc = old, zo
    if r > 1.4:
        from cupyx.scipy.ndimage import convolve1d
        k = int(round(r))
        ker = np.ones(k) if k % 2 else np.r_[0.5, np.ones(k - 1), 0.5]
        ker = xp.asarray(ker / ker.sum(), dtype=old.dtype)
        sm = lambda a: convolve1d(convolve1d(a, ker, axis=1, mode="nearest"), ker, axis=2, mode="nearest")
        src, zsrc = sm(old), sm(zo)
    val = vinterp(_sample(src, fj, fi), _sample(zsrc, fj, fi), zn)
    if match:
        full = xp.asarray(w > 0.999)
        if int(full.sum()) >= 64:
            off = (val - fresh)[:, full].mean(axis=1)
            fresh = fresh + off.astype(fresh.dtype)[:, None, None]
    wd = xp.asarray(w, dtype=fresh.dtype)[None]
    if match:
        fresh = fresh + _spread(xp, val - fresh, w, CARRY_REACH / dn).astype(fresh.dtype)
    return (wd * val + (1 - wd) * fresh).astype(fresh.dtype), float(w.mean())


FRESH_AIR = 4 * 3600.0
CARRY_REACH = 20e3          # m


def _spread(xp, d, w, sig):
    """Departure d of the carried weather from the fresh state, continued outward beyond the carried area (weight w):
    the smoothed departure beside it, fading out over a few sig cells."""
    if xp is np:
        from scipy.ndimage import gaussian_filter
    else:
        from cupyx.scipy.ndimage import gaussian_filter
    wf = xp.asarray(w, dtype=xp.float32)
    g = lambda a: gaussian_filter(a.astype(xp.float32), (0,) * (a.ndim - 2) + (sig, sig), mode="constant", truncate=3.5)
    n = g(wf)
    far = g(d * wf[None]) / xp.maximum(n, 1e-6)[None] * xp.clip(n / 0.02, 0.0, 1.0)[None]
    sig *= 0.3
    n = g(wf); s = xp.clip(n / 0.1, 0.0, 1.0)[None]
    return s * g(d * wf[None]) / xp.maximum(n, 1e-6)[None] + (1.0 - s) * far


def state_dry_theta(st, run):
    from gpuwm.core import constants as c
    thb = st.thb.reshape((-1, 1, 1)) if st.thb.ndim == 1 else st.thb
    th = thb.astype(np.float64) + st.thp
    if run.use_theta_m:
        th = th / (1 + c.RVOVRD * st.qv)
    return th


def state_heights(st):
    phb = st.phb.reshape((-1, 1, 1)) if st.phb.ndim == 1 else st.phb
    zw = (phb.astype(np.float64) + st.php) / G
    return zw, 0.5 * (zw[1:] + zw[:-1])


def _host(a):
    return a.get() if hasattr(a, "get") and not isinstance(a, np.ndarray) else np.asarray(a)


def snapshot(node, x0, zs):
    """Device copy of the weather of one node: dry theta, moisture, winds and their heights."""
    st, run = node.state, node.cfg.run
    _, zc = state_heights(st)
    q = {k: getattr(st, k).copy() for k in HYDRO if getattr(st, k, None) is not None}
    fl = getattr(st.physics, "fields", None) or {}
    sfc = {k: fl[k].copy() for k in SNOW_FIELDS if fl.get(k) is not None and fl[k].ndim == 2}
    soil = {k: fl[k].copy() for k in SOIL_FIELDS if fl.get(k) is not None}
    return dict(x0=x0, zs=zs, d=run.dx, sfc=sfc, soil=soil, nh=(st.php - hydro_php(st)).astype(st.php.dtype), w=st.w.copy(), thp=st.thp.copy(), php=st.php.copy(),
                mup=st.mup.copy(), ht=st.ht.copy(), mub=st.mub2d.copy(), th=state_dry_theta(st, run).astype(np.float32), z=zc.astype(np.float32),
                q=q, u=st.u.copy(), v=st.v.copy(), zu=face_z(zc, 2).astype(np.float32),
                zv=face_z(zc, 1).astype(np.float32))


RAW_KEYS = ("thp", "php", "mup", "ht", "mub")
SNAP_KEYS = ("th", "z", "u", "v", "zu", "zv", "w", "nh") + RAW_KEYS
SOIL_FIELDS = ("tsk", "tslb", "smois", "sh2o", "canwat")


def same_place(snap, x0, zs, d, shape):
    """The snapshot is of exactly this grid (cells, size, place)."""
    return (snap["th"].shape == tuple(shape) and abs(snap["d"] - d) < 1e-3
            and abs(snap["x0"] - x0) < 1e-2 * d and abs(snap["zs"] - zs) < 1e-2 * d)


def edge_pileup(d, w=(4, 16), patch=16):
    """Largest fall of theta with height (K within 1 km, below 2.5 km) in any stretch of the air beside the root's
    edges."""
    A = lambda a: a.get() if hasattr(a, "get") else np.asarray(a)
    th, z = A(d["th"]), A(d["z"]); ny, nx = th.shape[1:]; worst = 0.0
    for side in range(4):
        for s0 in range(0, (ny if side < 2 else nx) - patch + 1, patch):
            a, b = slice(*w), slice(s0, s0 + patch)
            if side % 2: a = slice(-w[1], -w[0])
            ix = (slice(None), b, a) if side < 2 else (slice(None), a, b)
            t = th[ix].mean(axis=(1, 2)); h = z[ix].mean(axis=(1, 2)); h = h - h[0]
            for k in np.nonzero((h > 150) & (h < 2500))[0]:
                up = (h > h[k]) & (h < h[k] + 1000)
                if up.any(): worst = max(worst, float(t[k] - t[up].min()))
    return worst


def apply_soil(st, snap):
    """Returns the fields set."""
    fl = getattr(st.physics, "fields", None) or {}; done = []
    for k, v in snap.get("soil", {}).items():
        f = fl.get(k)
        if f is not None and f.shape == v.shape:
            f[...] = v.astype(f.dtype); done.append(k)
    return done


def _savez_fast(fn, arr):
    """np.savez_compressed with the quickest deflate: half the time for a tenth more bytes; np.load reads it."""
    import zipfile
    with zipfile.ZipFile(fn, "w", zipfile.ZIP_DEFLATED, compresslevel=1, allowZip64=True) as z:
        for k, v in arr.items():
            with z.open(k + ".npy", "w", force_zip64=True) as f:
                np.lib.format.write_array(f, np.asarray(v), allow_pickle=False)


SNOW_FIELDS = ("snow", "snowh", "snowc")      # Noah snow water (kg m-2), depth (m), cover (0-1)


def apply_snow(st, x0, zs, d, snaps):
    """Returns the land fraction stamped."""
    import cupy as cp
    fl = getattr(st.physics, "fields", None) or {}
    land = fl.get("xland")
    if fl.get("snow") is None or land is None:
        return 0.0
    ny, nx = land.shape; land = land < 1.5
    hit = cp.zeros((ny, nx), bool)
    for sn in snaps:
        sfc = sn.get("sfc") if sn else None
        if not sfc or "snow" not in sfc:
            continue
        nyo, nxo = sfc["snow"].shape
        fj = np.floor((sn["zs"] - zs + (np.arange(ny) + 0.5) * d) / sn["d"]).astype(np.int64)
        fi = np.floor((x0 - sn["x0"] + (np.arange(nx) + 0.5) * d) / sn["d"]).astype(np.int64)
        inj = (fj >= 0) & (fj < nyo); ini = (fi >= 0) & (fi < nxo)
        if not inj.any() or not ini.any():
            continue
        m = cp.asarray(inj[:, None] & ini[None, :]) & land
        jj = cp.asarray(np.clip(fj, 0, nyo - 1)); ii = cp.asarray(np.clip(fi, 0, nxo - 1))
        for k in SNOW_FIELDS:
            if k in sfc and fl.get(k) is not None:
                old = cp.asarray(sfc[k])[jj][:, ii].astype(fl[k].dtype)
                fl[k][...] = cp.where(m, old, fl[k])
        hit |= m
    return round(float(hit.sum()) / max(int(land.sum()), 1), 3)


def rebalance_state(st):
    """phi' for the current theta/moisture and column mass so every column is hydrostatic."""
    st.php[...] = hydro_php(st).astype(st.php.dtype)


def hydro_php(st):
    """phi' (float64) of the hydrostatic column with st's theta, moisture and mass (gpuwm's terrain recurrence, on
    device)."""
    cp = _xp(st.thp)
    from gpuwm.core import constants as c
    thb = st.thb.reshape((-1, 1, 1)) if st.thb.ndim == 1 else st.thb
    thm = thb.astype(cp.float64) + st.thp
    if not st.use_theta_m:
        thm = thm * (1 + c.RVOVRD * st.qv)
    f = lambda a: cp.asarray(a, dtype=cp.float64)
    mub = f(st.mub2d) + f(st.mup); c1h, c2h, c3h, c4h, dnw = map(f, (st.c1h, st.c2h, st.c3h, st.c4h, st.dnw))
    p = c3h[:, None, None] * mub[None] + c4h[:, None, None] + float(st.p_top)
    alpha = c.RD * thm * (p / c.P0) ** c.RCP / p
    phb = st.phb.reshape((-1, 1, 1)) if st.phb.ndim == 1 else st.phb
    ph = cp.empty((thm.shape[0] + 1,) + thm.shape[1:], cp.float64)
    ph[0] = phb[0]
    for k in range(thm.shape[0]):
        ph[k + 1] = ph[k] - dnw[k] * (c1h[k] * mub + c2h[k]) * alpha[k]
    return ph - phb


def w_heights(snap):
    """Heights of the w levels of a snapshot, from its ground and its layer centres (each centre is the middle of its
    two levels)."""
    xp = _xp(snap["z"]); z = snap["z"].astype(xp.float64); zw = xp.empty((z.shape[0] + 1,) + z.shape[1:], xp.float64); zw[0] = snap["ht"]
    for k in range(z.shape[0]): zw[k + 1] = 2 * z[k] - zw[k]
    return zw


def carry_motion(st, snap, geo, exact, band_old, band_new, ramp):
    """The running updrafts and the pressure field that belongs to them, on a grid that has moved: w at its own
    levels, the column mass less its area mean (the base state can be another one) and phi' beyond the hydrostatic
    one."""
    xp = _xp(st.w); kw = dict(ramp=ramp); zo = w_heights(snap); zn = state_heights(st)[0]
    st.w[...] = carry(snap["w"], zo, zn, geo, st.w, band_old, band_new, **kw)[0]
    m = snap["mup"][None]; flat = lambda a: xp.zeros((2,) + a.shape[1:], a.dtype) + xp.asarray([0.0, 1.0], a.dtype)[:, None, None]
    two = lambda a: xp.concatenate([a, a])
    new = carry(two(m), flat(m), flat(st.mup[None]), geo, two(st.mup[None]), band_old, band_new, **kw)[0][0]
    if not exact:
        own = xp.zeros_like(two(st.mup[None])); w = carry(xp.ones_like(two(m)), flat(m), flat(st.mup[None]), geo, own, band_old, band_new, **kw)[0][0]
        full = w > 0.999; off = (new - st.mup)[full].mean() if int(full.sum()) >= 64 else 0.0
        new = new - w * off
    st.mup[...] = new.astype(st.mup.dtype)
    if snap.get("nh") is None: return None
    return carry(snap["nh"], zo, zn, geo, xp.zeros_like(st.php), band_old, band_new, **kw)[0]


def apply_carry(st, run, snap, x0, zs, band_old, band_new, ramp=RAMP, match=False):
    """Stamp a snapshot onto a fresh state at origin (x0 west, zs south)."""
    from gpuwm.core import constants as c
    geo = (snap["x0"], snap["zs"], snap["d"], x0, zs, run.dx)
    _, zc = state_heights(st)
    kw = dict(ramp=ramp)
    exact = same_place(snap, x0, zs, run.dx, st.thp.shape)
    if exact:
        band_old = -1; match = False
    th, wm = carry(snap["th"], snap["z"], zc, geo, state_dry_theta(st, run), band_old, band_new, match=match, **kw)
    if wm == 0.0:
        return 0.0
    for k, old in snap["q"].items():
        fresh = getattr(st, k, None)
        if fresh is not None:
            fresh[...] = _xp(fresh).maximum(carry(old, snap["z"], zc, geo, fresh, band_old, band_new,
                                                  match=match and k == "qv", **kw)[0], 0)
    st.u[...] = carry(snap["u"], snap["zu"], face_z(zc, 2), geo, st.u, band_old, band_new, match=match, stag=2, **kw)[0]
    st.v[...] = carry(snap["v"], snap["zv"], face_z(zc, 1), geo, st.v, band_old, band_new, match=match, stag=1, **kw)[0]
    thb = st.thb.reshape((-1, 1, 1)) if st.thb.ndim == 1 else st.thb
    tht = th * (1 + c.RVOVRD * st.qv) if run.use_theta_m else th
    st.thp[...] = (tht - thb).astype(st.thp.dtype)
    nh = None
    if "w" in snap and "mup" in snap and "ht" in snap:
        nh = carry_motion(st, snap, geo, exact, band_old, band_new, ramp)
    else:
        st.w[...] = 0; st.mup[...] = 0
    rebalance_state(st)
    if nh is not None:
        st.php[...] += nh.astype(st.php.dtype)
    if exact and all(k in snap for k in RAW_KEYS):
        xp = _xp(st.thp)
        ok = (xp.abs(st.ht - snap["ht"]) < 0.01) & (xp.abs(st.mub2d - snap["mub"]) < 1.0)
        cu = xp.ones(st.u.shape[1:], bool); cu[:, :-1] &= ok; cu[:, 1:] &= ok
        cv = xp.ones(st.v.shape[1:], bool); cv[:-1] &= ok; cv[1:] &= ok
        for k, m in dict(thp=ok, php=ok, mup=ok, w=ok, u=cu, v=cv, **{q: ok for q in snap["q"]}).items():
            f = getattr(st, k, None)
            if f is not None:
                f[...] = xp.where(m, snap[k] if k in snap else snap["q"][k], f)
        log(f"same grid: {float(ok.mean()):.1%} of the columns put back as they were")
    if run.use_theta_m:
        st.thp0[...] = st.thp
    return wm


def slope(h, dx):
    gx = (np.roll(h, -1, 1) - h) / dx; gy = (np.roll(h, -1, 0) - h) / dx
    return float(np.hypot(gx, gy).max())


def set_diff1_reference(state):
    """diff_opt=1 mixes theta minus a reference ("t_init")."""
    from gpuwm.core import constants as gc_
    ref = state.scratch(state.thp.shape, "diff1_theta_initial")
    ref[...] = state.thp + (state.thb.reshape((-1, 1, 1)) if state.thb.ndim == 1 else state.thb)
    ref -= gc_.T0


def taper_edges(h, band, floor):
    n = h.shape[0]
    d = np.minimum(np.arange(n), np.arange(n)[::-1]).astype(float)
    w1 = np.clip(d / band, 0, 1); w = np.minimum(w1[None, :], w1[:, None]); w = 0.5 - 0.5 * np.cos(np.pi * w)
    edge = max(floor, float(np.median(h[w < 1])))
    return w * h + (1 - w) * edge


def terrain_to_root(head, arr, sea_y, dx, k=K):
    """Mod terrain (rows increasing z, sub x sub samples per cell) -> model-oriented root surface fields."""
    n, sub = int(head["n"]), int(head["sub"])
    ground = arr["ground"].astype(np.float64); surf = arr["surface"].astype(np.float64)
    biome = arr["biome"].astype(np.int64)
    tab = landuse.table(head["biomes"])
    wet = (surf > ground + 0.5) | (tab["ivg"][biome] == 17)
    y = np.where(wet, surf, ground)
    # unit "m": mod sends metres above sea (Terrain Diffusion); else block y, stretched by k
    hz = np.maximum(y, 0.0) if head.get("unit") == "m" else np.maximum((y - sea_y) * k, 0.0)
    blk = lambda a: a.reshape(n, sub, n, sub)
    h = blk(hz).mean(axis=(1, 3))
    water = blk(wet.astype(float)).mean(axis=(1, 3)) > 0.5
    # dominant land class per cell (water handled separately)
    ivg_s = blk(tab["ivg"][biome]).transpose(0, 2, 1, 3).reshape(n, n, sub * sub)
    ivg = np.array([np.bincount(c).argmax() for c in ivg_s.reshape(-1, sub * sub)]).reshape(n, n)
    pick = lambda field: blk(field[biome]).mean(axis=(1, 3))
    isl_s = blk(tab["isl"][biome]).transpose(0, 2, 1, 3).reshape(-1, sub * sub)
    isl = np.array([np.bincount(c).argmax() for c in isl_s]).reshape(n, n)
    veg, smois, tclim = pick(tab["veg"]), pick(tab["smois"]), pick(landuse.mc_temp_to_kelvin(tab["temp"]))
    downfall = pick(np.asarray(tab["wet"], float))
    flip = lambda a: a[::-1].copy()
    h, water, ivg, isl, veg, smois, tclim, downfall = map(flip, (h, water, ivg, isl, veg, smois, tclim, downfall))
    h_raw_max = float(h.max())
    h = taper_edges(h, TAPER, 0.0); it = 0
    while slope(h, dx) > MAX_SLOPE and it < 400:
        h = 0.5 * h + 0.125 * (np.roll(h, 1, 0) + np.roll(h, -1, 0) + np.roll(h, 1, 1) + np.roll(h, -1, 1)); it += 1
    h = np.maximum(h, 0.0)
    ivg = np.where(water, 17, np.where(ivg == 17, 10, ivg)); isl = np.where(water, 14, np.where(isl == 14, 6, isl))
    veg = np.where(water, 0.0, veg); smois = np.where(water, 1.0, np.clip(smois, 0.05, 0.45))
    info = dict(hmax_raw=round(h_raw_max), hmax=round(float(h.max())), smooth_iters=it,
                slope=round(slope(h, dx), 2), water_frac=round(float(water.mean()), 2))
    out = dict(h=h, water=water, ivg=ivg, isl=isl, veg=veg, smois=smois, tclim=tclim, wet=downfall)
    if "tsl" in arr and "lapse" in arr:                # Terrain Diffusion's own climate (sea-level T, lapse rate)
        out["td_tsl"] = flip(blk(arr["tsl"].astype(np.float64) / 100.0 + 273.15).mean(axis=(1, 3)))
        out["td_lapse"] = flip(blk(arr["lapse"].astype(np.float64) * 1e-5).mean(axis=(1, 3)))
    return out, info


def terrain_fine(head, arr, sea_y, dx, k, root):
    """One field per terrain sample (sub = RATIO: one per child cell) for the moving nest's own terrain and land use,
    rows flipped like the root (j north). Root cell (j, i) covers fine rows 3j..3j+2, columns 3i..3i+2."""
    n, sub = int(head["n"]), int(head["sub"])
    ground = arr["ground"].astype(np.float64); surf = arr["surface"].astype(np.float64)
    biome = arr["biome"].astype(np.int64)
    tab = landuse.table(head["biomes"])
    wet = (surf > ground + 0.5) | (tab["ivg"][biome] == 17)
    y = np.where(wet, surf, ground)
    h = np.maximum(y, 0.0) if head.get("unit") == "m" else np.maximum((y - sea_y) * k, 0.0)
    ivg, isl = tab["ivg"][biome], tab["isl"][biome]
    veg, smois = np.asarray(tab["veg"], float)[biome], np.asarray(tab["smois"], float)[biome]
    flip = lambda a: a[::-1].copy()
    h, wet, ivg, isl, veg, smois = map(flip, (h, wet, ivg, isl, veg, smois))
    dxf = dx / sub; it = 0
    while slope(h, dxf) > MAX_SLOPE and it < 400:
        h = 0.5 * h + 0.125 * (np.roll(h, 1, 0) + np.roll(h, -1, 0) + np.roll(h, 1, 1) + np.roll(h, -1, 1)); it += 1
    h = np.maximum(h, 0.0)
    ivg = np.where(wet, 17, np.where(ivg == 17, 10, ivg)); isl = np.where(wet, 14, np.where(isl == 14, 6, isl))
    veg = np.where(wet, 0.0, veg); smois = np.where(wet, 1.0, np.clip(smois, 0.05, 0.45))
    up = lambda a: np.repeat(np.repeat(a, sub, 0), sub, 1)
    sst = up(root["sst"]) if "sst" in root else np.maximum(up(root["tclim"]), 272.0)
    tland = up(root["tclim"]) - 0.0065 * (h - up(root["h"]))
    tclim = np.where(wet, np.maximum(sst, 272.0), tland)
    info = dict(hmax=round(float(h.max())), smooth_iters=it, slope=round(slope(h, dxf), 2),
                rms_vs_root=round(float(np.sqrt(np.mean((h - up(root["h"])) ** 2))), 1))
    return dict(h=h, water=wet, ivg=ivg, isl=isl, veg=veg, smois=smois, tclim=tclim, sst=sst), info


CLIMATE_PATCH_BLOCKS = 20000.0          # size of the regional climate patches, in blocks


def _value_noise(x, z, cell, seed):
    gx, gz = x / cell, z / cell
    ix, iz = np.floor(gx).astype(np.int64), np.floor(gz).astype(np.int64)
    fx, fz = gx - ix, gz - iz
    fx, fz = fx * fx * (3 - 2 * fx), fz * fz * (3 - 2 * fz)
    def h(a, b):
        v = (a * 73856093) ^ (b * 19349663) ^ (seed * 83492791)
        v = (v ^ (v >> 13)) * 1274126177
        return ((v ^ (v >> 16)) & 0xFFFFFF) / float(0xFFFFFF)
    a, b, c, d = h(ix, iz), h(ix + 1, iz), h(ix, iz + 1), h(ix + 1, iz + 1)
    return (a * (1 - fx) + b * fx) * (1 - fz) + (c * (1 - fx) + d * fx) * fz


def apply_td_climate(root):
    """Terrain Diffusion's own climate: its sea-level temperature (ocean = SST) and lapse rate, applied at the model's
    terrain height. None if the planes are missing or implausible (then apply_climate's patches are used)."""
    if "td_tsl" not in root:
        return None
    tsl, water, h = root["td_tsl"], root["water"], root["h"]
    if not (np.isfinite(tsl).all() and 213.0 < tsl.min() and tsl.max() < 323.0 and np.ptp(tsl) > 0.01):
        return None
    lapse = np.clip(root["td_lapse"], -0.010, -0.003)
    land_t = tsl + lapse * h
    out = dict(root)
    out["tclim"] = np.where(water, np.maximum(tsl, 272.0), land_t)
    out["sst"] = np.maximum(tsl, 271.4)
    info = dict(src="terrain-diffusion",
                sst_c=f"{out['sst'][water].min() - 273.15:.1f}..{out['sst'][water].max() - 273.15:.1f}" if water.any() else "-",
                land_c=f"{land_t[~water].min() - 273.15:.1f}..{land_t[~water].max() - 273.15:.1f}" if (~water).any() else "-",
                lapse_km=f"{root['td_lapse'].min() * 1e3:.1f}..{root['td_lapse'].max() * 1e3:.1f}",
                land_frac=round(float((~water).mean()), 2))
    return out, info


def apply_climate(root, seed, x_west, z_south, dx, hm):
    """Fallback when Terrain Diffusion's climate is not available."""
    from scipy.ndimage import gaussian_filter
    n = root["h"].shape[0]
    patch = CLIMATE_PATCH_BLOCKS * hm
    xs = x_west + (np.arange(n) + 0.5) * dx
    zs = z_south - (np.arange(n) + 0.5) * dx
    X, Z = np.meshgrid(xs, zs)
    s32 = int(seed) & 0x7FFFFFFF
    v = 0.7 * _value_noise(X, Z, patch, s32) + 0.3 * _value_noise(X + 0.37 * patch, Z - 0.61 * patch, patch / 2, s32 + 1)
    t_noise = 273.15 + 6.0 + 23.0 * np.clip((v - 0.15) / 0.7, 0, 1)
    h, water, tclim = root["h"], root["water"], root["tclim"]
    tsea = tclim + 0.0065 * h
    inform = (~water) | (tclim < 272.0)
    sig = max(1.0, patch / 4.0 / dx)
    w = gaussian_filter(inform.astype(float), sig, mode="nearest")
    t_land = gaussian_filter(np.where(inform, tsea, 0.0), sig, mode="nearest")
    prior = 0.08                                               # ~8 % land within a patch outweighs the noise
    t_reg = (t_land + prior * t_noise) / (w + prior)
    t_reg_h = t_reg - 0.0065 * h
    land_t = t_reg_h + np.clip(0.4 * (tclim - t_reg_h), -6.0, 6.0)
    out = dict(root)
    out["tclim"] = np.where(water, np.maximum(t_reg, 272.0), land_t)
    out["sst"] = np.maximum(t_reg, 271.4)
    info = dict(sst_c=f"{out['sst'][water].min() - 273.15:.1f}..{out['sst'][water].max() - 273.15:.1f}" if water.any() else "-",
                land_c=f"{land_t[~water].min() - 273.15:.1f}..{land_t[~water].max() - 273.15:.1f}" if (~water).any() else "-",
                land_frac=round(float((~water).mean()), 2))
    return out, info


def surface_kwargs(root, jj, ii, h, air=None):
    sel = lambda a: a[np.ix_(jj, ii)]
    water, ivg, isl = sel(root["water"]), sel(root["ivg"]), sel(root["isl"])
    tclim = sel(root["tclim"])
    tsk = tclim
    snowy = (ivg == 15) | (tsk < 270.0)
    ivg = np.where(snowy & ~water & (ivg != 16), 15, ivg)
    tmn = tclim - 2.0
    if air is not None:
        off = np.where(water, 0.0, np.interp(h, air[0], air[1]))
        off = np.where(snowy, np.minimum(off, np.maximum(273.15 - tclim, 0.0)), off)
        tsk = tsk + off; tmn = tmn + off
    return dict(landmask=(~water).astype(float), xland=np.where(water, 2.0, 1.0), ivgtyp=ivg, isltyp=isl,
                vegfra=np.where(ivg == 15, 0.0, sel(root["veg"])), tsk=tsk, tmn=tmn,
                soil_temperature=tsk - 1.0, soil_moisture=sel(root["smois"]),
                sst=sel(root["sst"]) if "sst" in root else np.maximum(tclim, 272.0),
                snow=np.where(snowy & ~water, 60.0, 0.0))


# Model session

class Session:
    def __init__(self, conn, args):
        self.conn, self.args = conn, args
        self.hello = None; self.player = None; self.closed = False; self._next_look = 0.0
        self.terrain_q = queue.Queue(); self.req_id = 0
        self.mode_request = None; self.rebuild_reason = None; self.time_request = None
        self.time_ahead = 0.0; self.now_mem = None; self.wet_log = []; self.cape_mean = 0.0; self.cape_map = None; self.cape_due = False; self.date_request = None; self.clock_set = False
        self.env = dict(env.NEUTRAL); self.env_built = None
        self.terrain_cache = None; self.chunks = {}; self.snap = None; self.model = None
        self.probe_q = queue.Queue()
        self.scen = 0; self.scen_request = None
        self.bubble_q = queue.Queue(); self.precip_reset = False
        self.lock_fd = None; self.bands = None; self.edges = None; self.edge_n = 0; self.syn = None; self.forcing = None; self.syn_s = None
        self.running = False
        self.air_anom = None
        threading.Thread(target=self._reader, daemon=True).start()

    # I/O
    def _reader(self):
        try:
            while True:
                typ, payload = self.conn.read()
                if typ == HELLO:
                    h = decode_json(payload); self.env = env.parse(h.get("env")); self.hello = h; log("HELLO", h)
                elif typ == PLAYER:
                    self.player = decode_json(payload)
                elif typ == TERRAIN:
                    self.terrain_q.put(decode_binary(payload))
                elif typ == CONFIG:
                    cfg = decode_json(payload); log("CONFIG", cfg)
                    if cfg.get("mode") in MODES and cfg["mode"] != self.mode:
                        self.mode_request = cfg["mode"]
                    if "time_ticks" in cfg:
                        self.time_ahead = max(0.0, float(cfg.get("ahead") or 0)) * 3.6
                        self.time_request = float(cfg["time_ticks"]) % 24000.0
                        if self.mode == "realtime":
                            self.clock_set = True
                        self.rebuild_reason = (f"time -> tick {self.time_request:.0f}", True)
                    if "date" in cfg:
                        try:
                            d = None if cfg["date"] == "now" else date.fromisoformat(str(cfg["date"]))
                            if d is not None and not 1900 <= d.year <= 2100:
                                raise ValueError("year outside 1900-2100")
                            self.date_request = d or "now"
                            self.rebuild_reason = (f"date -> {cfg['date']}", True)
                        except ValueError as e:
                            log(f"date ignored: {e}")
                    if "env" in cfg:
                        self.env = env.parse(cfg["env"])
                        if self.env_built is not None and self.env != self.env_built:
                            # a domain size change alone keeps the weather (carried onto the new grids)
                            self.rebuild_reason = (f"environment {self.env}", env.same_but_size(self.env, self.env_built))
                    if cfg.get("restart"):
                        self.scen_request = self._pick_next()
                        self.rebuild_reason = (f"new weather scenario {self.scen_request}", False)
                    if cfg.get("precip_reset"):               # Reset on the map's precipitation sum
                        self.precip_reset = True
                    if isinstance(cfg.get("bubble"), dict):
                        self.bubble_q.put(cfg["bubble"])
                elif typ == PROBE:
                    req = decode_json(payload)
                    if self.model is None:
                        self._send_probe(dict(id=req.get("id"), ok=False, error="the model is not running yet"))
                    else:
                        self.probe_q.put(req)
                elif typ == BYE:
                    break
                else:
                    log("ignored frame", NAMES.get(typ, typ))
        except Exception as e:
            log("reader stopped:", type(e).__name__, e)
        self.closed = True

    def status(self, state, **kw):
        try:
            self.conn.send_json(STATUS, dict(state=state, **kw))
        except OSError:
            self.closed = True
        log("STATUS", state, kw if kw else "")

    def check(self):
        if self.closed:
            raise Closed()

    # Compute lock
    def acquire_lock(self):
        os.makedirs(os.path.dirname(LOCK_PATH), exist_ok=True)
        self.lock_fd = open(LOCK_PATH, "a")
        told = False
        while True:
            try:
                fcntl.flock(self.lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB); return
            except BlockingIOError:
                if not told:
                    self.status("waiting_for_gpu"); told = True
                time.sleep(1.0); self.check()

    def release_lock(self):
        if self.lock_fd:
            fcntl.flock(self.lock_fd, fcntl.LOCK_UN); self.lock_fd.close(); self.lock_fd = None

    quality = 0; too_much = None; short = False; said = None
    no_room = frozenset(); ask_gb = 0.0     # what found no room, and what has to be free before the smallest is tried again
    look_s = 15.0                           # seconds between two looks whether there is room

    def _speed_file(self):
        """What was too slow on this card: {card, mode, share of the card, ArWen: quality}. It outlives the sidecar."""
        import cupy as cp
        name = cp.cuda.runtime.getDeviceProperties(cp.cuda.runtime.getDevice())["name"].decode()
        fn = os.path.join(self.state_dir, "too_slow.json")
        try:
            with open(fn) as f: d = json.load(f)
        except (OSError, ValueError):
            d = {}
        return fn, d if isinstance(d, dict) else {}, f"{name}, {self.mode}, {self.args.gpu_duty:g}, ArWen {ARWEN}"

    def _too_slow(self, q=None):
        """The qualities that cannot keep up here: q and all finer ones (None: as noted before; -1: forget it)."""
        fn, d, key = self._speed_file()
        if q is not None and d.get(key, -1) != q:
            d[key] = q
            if q < 0: del d[key]
            os.makedirs(self.state_dir, exist_ok=True)
            with open(fn, "w") as f: json.dump(d, f)
        q = d.get(key, -1)
        return frozenset(env.FINEST_FIRST[:env.FINEST_FIRST.index(q) + 1]) if q in env.FINEST_FIRST[:-1] else frozenset()

    def _choose_quality(self, why=""):
        """The grid of the next build: the quality set in the game as far as the card has room for it, else a smaller one."""
        import cupy as cp
        pool = cp.get_default_memory_pool(); free, total = card_memory(); gb = 2.0 ** 30
        have, need = (free + pool.total_bytes()) / gb, max(env.least_gb(self.env_built), self.ask_gb)
        self.short = have < need
        if self.short:
            self.said = None
            self.status(f"the weather waits: the graphics card has only {have:.1f} GB free, the smallest quality needs {need:.1f} GB. "
                        "Close other programs that use the card")
            return
        slow = self._too_slow() if self.env_built["quality"] < 0 else frozenset()
        self.quality, room, because = env.choose(self.env_built, total / gb, have, self.no_room | slow, self.mode == "realtime")
        set_size(self.env_built, self.quality); self._front_seam = None
        pool.set_limit(size=int(max(room - 0.55, 0.5) * gb))        # CUDA and its programs lie outside the pool
        log(f"domains: outer {NP} x {NP} cells, inner {NC} x {NC} cells, {NZ} levels, quality {env.QUALITY[self.quality]}, "
            f"at most {room:.1f} GB of graphics memory")
        said, self.said = self.said, (self.env_built["quality"], self.quality)
        if why or because and said != self.said:
            self.status(f"weather quality {env.QUALITY[self.quality]}: {why or because}")       # (a line in the chat)

    def _lighter(self):
        """The next quality down from what turned out too much for the card. Nothing smaller left: it waits for room."""
        was, (why, slow), self.too_much = self.quality, self.too_much, None
        if slow:
            self._too_slow(was)
        else:
            e = self.env_built; self.no_room |= {k for k in env.QUALITY if env.need_gb(e, k) >= env.need_gb(e, was)}
            if not set(env.QUALITY) - self.no_room - (self._too_slow() if e["quality"] < 0 else frozenset()):
                import cupy as cp
                self.ask_gb = (card_memory()[0] + cp.get_default_memory_pool().total_bytes()) / 2.0 ** 30 + 0.3
                self.look_s = min(2.0 * self.look_s, 120.0)     # (every try is some lines in the chat)
        self._choose_quality(f"{env.QUALITY[was]} {why}")

    def _wait_for_room(self):
        """Looks every look_s seconds whether the card has room for the smallest quality; back at once when the player changes something."""
        import cupy as cp
        need = max(env.least_gb(self.env_built), self.ask_gb) * 2.0 ** 30; look = time.monotonic() + self.look_s
        while self.env == self.env_built and not (self.mode_request or self.scen_request is not None):
            self.check(); time.sleep(0.25)
            if time.monotonic() < look: continue
            look = time.monotonic() + self.look_s
            if card_memory()[0] + cp.get_default_memory_pool().total_bytes() >= need:
                self.no_room = frozenset(); self._choose_quality(); return

    def _keep_up(self, now):
        """Auto: one quality down when the model stays far behind its clock (F7 shows the speed) for two minutes."""
        t, el, slow = self._pace
        if now < t or self.env_built["quality"] >= 0 or self.quality == env.FINEST_FIRST[-1]:
            return
        if self.elapsed < 300.0:        # it has only just begun, or waits for the compiler
            self._pace = (now + 30.0, None, 0); return
        speed = MODES[self.mode]["speed"]; rate = speed if el is None else (self.elapsed - el) / (now - t + 60.0)
        slow = slow + 1 if rate < 0.6 * speed else 0; self._pace = (now + 60.0, self.elapsed, slow)
        if slow == 2:
            self.too_much = f"ran at {rate:.0f} instead of {speed:.0f} times real time", True
            raise Rebuild(f"{env.QUALITY[self.quality]} is too slow on this card", carry=True)

    # Terrain
    CH = 32

    def _chunk(self, cx, cz, dx, sub):
        """A cached chunk (head biomes, arrays) or None."""
        key = (self.seed, dx, sub, cx, cz)
        if key in self.chunks:
            return self.chunks[key]
        fn = self._chunk_fn(key)
        if fn and os.path.exists(fn):
            try:
                z = np.load(fn, allow_pickle=False)
                v = (json.loads(str(z["meta"])), {k: z[k] for k in TERRAIN_KEYS if k in z})
                if self._old_plain(key, *v): return None
                self.chunks[key] = v
                return v
            except Exception as e:
                log("bad terrain chunk", fn, e)
        return None

    def _lows(self): return "lowland" in ((getattr(self, "hello", None) or {}).get("caps") or ())

    def _old_plain(self, key, meta, part):
        if meta.get("low") or not self._lows() or not self.hello.get("continent") or "ground" not in part or part["ground"].min() >= 15: return False
        syn = getattr(self, "syn", None)
        if syn is None or not syn.terrain_land: return False
        _, dx, sub, cx, cz = key; n = part["ground"].shape[0]; c = (np.arange(n) + 0.5) * dx / sub; X, Z = np.meshgrid(cx * self.CH * dx + c, cz * self.CH * dx + c)
        return bool(((part["ground"] < 5) & (syn.land.at(syn.land.elev, X, -Z) > 12)).mean() > 0.002)

    def _chunk_fn(self, key):
        seed, dx, sub, cx, cz = key
        hb = float(self.hello.get("h", 1.0)) if getattr(self, "hello", None) else 1.0
        tag = "" if abs(hb - 1.0) < 1e-9 else f"_h{hb:g}"        # metres per block: same metre chunk, other blocks
        ct = str((getattr(self, "hello", None) or {}).get("continent") or "")
        tag += "_" + "".join(c for c in ct if c.isalnum() or c == "_") if ct else ""
        s = self._sliders() if getattr(self, "hello", None) else None
        if s and len(s) > 9 and s[9] > 100: tag += "_w2"
        return (os.path.join(self.args.terrain_dir, f"c3_{seed}{tag}_{dx:.0f}_{sub}_{cx}_{cz}.npz")
                if self.args.terrain_dir else "")

    def _store_chunks(self, head, arr, cx0, cz0, nch, dx, sub):
        """Split a response covering nch x nch chunks starting at chunk (cx0, cz0) into the cache."""
        m = self.CH * sub
        for a in range(nch):
            for b in range(nch):
                key = (self.seed, dx, sub, cx0 + b, cz0 + a)
                part = {k: np.ascontiguousarray(arr[k][a * m:(a + 1) * m, b * m:(b + 1) * m]) for k in TERRAIN_KEYS if k in arr}
                meta = dict(biomes=head["biomes"], unit=head.get("unit"), low=int(self._lows()), **(dict(coarse=1) if head.get("coarse") else {}))
                self.chunks[key] = (meta, part)
                fn = self._chunk_fn(key)
                if fn:
                    os.makedirs(self.args.terrain_dir, exist_ok=True)
                    tmp = fn[:-4] + ".tmp.npz"
                    np.savez(tmp, meta=json.dumps(meta), **part); os.replace(tmp, fn)

    # Terrain in two steps
    def _near(self, cx, cz, at, dx):
        """Whether chunk (cx, cz) lies under the nest of a player at `at` (x, z)."""
        C = self.CH; r = NC / RATIO / 2 + 2; a, b = at[0] / dx, at[1] / dx
        return cx * C < a + r and (cx + 1) * C > a - r and cz * C < b + r and (cz + 1) * C > b - r

    def _is_coarse(self, cx, cz, dx, sub):
        c = self._chunk(cx, cz, dx, sub); return c is not None and bool(c[0].get("coarse"))

    @staticmethod
    def _calm(ground, coarse, sigma=1.2):
        """Smoothed over the coarse land only, in the units the stage works in (signed square root)."""
        from scipy.ndimage import gaussian_filter as gf
        g = ground.astype(np.float32); m = coarse.astype(np.float32); v = np.sign(g) * np.sqrt(np.abs(g))
        v = gf(v * m, sigma) / np.maximum(gf(m, sigma), 1e-3); o = np.rint(v * np.abs(v))
        o = np.where(g > 0, np.maximum(o, 1), np.minimum(o, 0))
        return np.where(coarse, o, ground).astype(ground.dtype)

    @staticmethod
    def _join(ground, coarse, reach=40):
        """The coarse land bent to meet the detailed land where they touch, over `reach` samples: no cliffs along the
        seam."""
        from scipy.ndimage import distance_transform_edt as edt
        if not coarse.any() or coarse.all(): return ground
        g = ground.astype(np.float32); d, (a, b) = edt(coarse, return_indices=True); _, (e, f) = edt(~coarse, return_indices=True)
        off = g - g[e, f]; w = np.clip(1 - d / reach, 0, 1); w = w * w * (3 - 2 * w)
        o = g + np.where(coarse, w * off[a, b], 0.0)
        o = np.where(coarse & (g > 0), np.maximum(o, 1.0), np.where(coarse, np.minimum(o, 0.0), g))
        return np.rint(o).astype(ground.dtype)

    fill = None

    def _fill_terrain(self, now):
        f = self.fill
        if f is None or now < f["t"]: return
        if f["id"] is None:
            if not f["todo"]:
                self.fill = None; log(f"terrain detail complete, {f['n']} chunks, it changed the ground by {f['rough']:.0f} m rms at most")
                if f["rough"] > 30.0 and not self.rebuild_reason: self.rebuild_reason = ("terrain detail complete", True)
                return
            a, b = float(self.player["x"]) / f["dx"] / self.CH - 0.5, float(self.player["z"]) / f["dx"] / self.CH - 0.5
            f["at"] = min(f["todo"], key=lambda k: (k[0] - a) ** 2 + (k[1] - b) ** 2); f["todo"].remove(f["at"])
            self.req_id += 1; f["id"], f["t0"] = self.req_id, now; cx, cz = f["at"]
            self.conn.send_json(TERRAIN_REQ, dict(id=f["id"], x0=cx * self.CH * f["dx"], z0=cz * self.CH * f["dx"], n=self.CH, dx=f["dx"], sub=f["sub"]))
            return
        try: head, arr = self.terrain_q.get_nowait()
        except queue.Empty:
            if now - f["t0"] > 300: self.fill = None
            return
        if head.get("id") != f["id"]: return
        if head.get("error"): log("terrain detail:", head["error"]); self.fill = None; return
        cx, cz = f["at"]; old = self._chunk(cx, cz, f["dx"], f["sub"])
        if old is not None:
            q = lambda a: np.maximum(a.astype(np.float32), 0).reshape(self.CH, f["sub"], self.CH, f["sub"]).mean((1, 3))
            f["rough"] = max(f["rough"], float(np.sqrt(np.mean((q(arr["ground"]) - q(old[1]["ground"])) ** 2))))
        self._store_chunks(head, arr, cx, cz, 1, f["dx"], f["sub"]); f["id"] = None; f["n"] += 1
        f["t"] = now + min(2 * (now - f["t0"]), 15.0)

    def root_terrain(self, x_west, z_north, dx, sub, at=None):
        """Terrain for an NP x NP root at (x_west, z_north), assembled from world-aligned chunks; missing chunks are
        requested in the largest squares (4x4, 2x2, 1x1 chunks) they fill completely. Returns head, arrays, number of
        chunks fetched."""
        C = self.CH; m = C * sub
        i0, j0 = int(round(x_west / dx)), int(round(z_north / dx))       # root origin in world cell units
        cx0, cz0 = i0 // C, j0 // C
        cx1, cz1 = (i0 + NP - 1) // C, (j0 + NP - 1) // C
        need = {(cx, cz) for cx in range(cx0, cx1 + 1) for cz in range(cz0, cz1 + 1)}
        two = at is not None and sub == RATIO and not self.args.full_terrain
        near = {k for k in need if not two or self._near(*k, at, dx)}
        fine = {k for k in near if self._chunk(k[0], k[1], dx, sub) is None or self._is_coarse(*k, dx, sub)}
        rest = {k for k in need - near if self._chunk(k[0], k[1], dx, sub) is None}
        nmiss = len(fine) + len(rest)
        for miss, co in ((fine, False), (rest, True)):
            for s_ in (4, 2, 1):
                for cz in range(cz0, cz1 + 1):
                    for cx in range(cx0, cx1 + 1):
                        blk_ = {(cx + b, cz + a) for a in range(s_) for b in range(s_)}
                        if blk_ <= miss:
                            head, arr = self.request_terrain(cx * C * dx, cz * C * dx, s_ * C, dx, sub, co)
                            self._store_chunks(head, arr, cx, cz, s_, dx, sub)
                            miss -= blk_
        left = [k for k in need if self._is_coarse(*k, dx, sub) and np.maximum(self._chunk(*k, dx, sub)[1]["ground"], 0).std() > 80.0]
        self.fill = dict(todo=left, id=None, t=time.perf_counter() + 20.0, dx=dx, sub=sub, rough=0.0, n=0) if left else None
        # assemble, remapping each chunk's biome indices into one union list (by name)
        names, union = {}, []
        ncx, ncz = cx1 - cx0 + 1, cz1 - cz0 + 1
        big = None; soft = np.zeros((ncz * m, ncx * m), bool)
        for cz in range(cz0, cz1 + 1):
            for cx in range(cx0, cx1 + 1):
                meta, part = self._chunk(cx, cz, dx, sub); biomes = meta["biomes"]; unit = meta.get("unit")
                if big is None:
                    big = {k: np.zeros((ncz * m, ncx * m), v.dtype) for k, v in part.items()}
                remap = np.empty(max(len(biomes), 1), np.int64)
                for q, bd in enumerate(biomes):
                    if bd["name"] not in names:
                        names[bd["name"]] = len(union); union.append(bd)
                    remap[q] = names[bd["name"]]
                a, b = (cz - cz0) * m, (cx - cx0) * m; soft[a:a + m, b:b + m] = bool(meta.get("coarse"))
                for k in list(big):
                    if k not in part:
                        del big[k]; continue
                    v = part[k]
                    big[k][a:a + m, b:b + m] = remap[v.astype(np.int64)] if k == "biome" else v
        if soft.any():
            g = self._calm(big["ground"], soft); big["surface"] = np.where(soft, np.maximum(g, 0), big["surface"]).astype(big["surface"].dtype); big["ground"] = g
        if soft.any() and not soft.all():
            big["ground"] = self._join(big["ground"], soft); big["surface"] = np.where(soft, np.maximum(big["ground"], 0), big["surface"]).astype(big["surface"].dtype)
        oi, oj = (i0 - cx0 * C) * sub, (j0 - cz0 * C) * sub
        arr = {k: np.ascontiguousarray(v[oj:oj + NP * sub, oi:oi + NP * sub]) for k, v in big.items()}
        arr["biome"] = arr["biome"].astype(np.uint16)
        head = dict(n=NP, sub=sub, unit=unit, biomes=union)
        return head, arr, nmiss

    def request_terrain(self, x0, z0, n, dx, sub, coarse=False):
        self.req_id += 1
        self.conn.send_json(TERRAIN_REQ, dict(id=self.req_id, x0=x0, z0=z0, n=n, dx=dx, sub=sub, coarse=coarse))
        t0 = time.perf_counter()
        while True:
            self.check()
            try:
                head, arr = self.terrain_q.get(timeout=0.5)
            except queue.Empty:
                if time.perf_counter() - t0 > 1200:
                    raise TimeoutError("terrain request timed out")
                continue
            if head.get("id") == self.req_id:
                if head.get("error"):
                    raise TerrainError(head["error"])
                log(f"terrain {n}x{n}x{sub}^2 in {time.perf_counter() - t0:.1f} s (mod sampling {head.get('ms', '?')} ms)")
                return head, arr

    # Main
    def run(self):
        t0 = time.perf_counter()
        while self.hello is None:
            self.check(); time.sleep(0.05)
            if time.perf_counter() - t0 > 30:
                raise TimeoutError("no HELLO")
        self.mode = self.hello.get("mode", "day1h") if self.hello.get("mode") in MODES else "day1h"
        self.sea_y = float(self.hello.get("sea_level", 63)); self.seed = int(self.hello.get("seed", 0))
        self.K = float(self.hello.get("k", K))          # metres per block vertically (Tectonic 3, TD 30/scale)
        self.builds = 0
        sd = self.args.state_dir or os.path.join(os.path.dirname(os.path.abspath(__file__)), "state")
        self.state_dir = sd
        w = "".join(c if c.isalnum() or c in "-_" else "_" for c in str(self.hello.get("world") or ""))[:80]
        self.world_path = os.path.join(sd, f"weather_{self.seed}{'_' + w if w else ''}.npz")
        self.resume = None
        from rainsum import RainSum
        self.rain_sum = RainSum(self.world_path[:-4] + ".precip.npz", log); self._rain_kept = time.perf_counter()
        self.scen = self._load_scenario()
        if self.args.synoptic:
            self.syn = self._syn_driver(self.env["lat"])
        while self.player is None:
            self.check(); time.sleep(0.05)
        self.acquire_lock()
        self._install_fixes()
        self.clock_start = datetime.now().replace(microsecond=0)
        self.model_total = 0.0; errors = 0; self.failed = False
        self.unsaved = False
        self.kept_t = time.perf_counter(); self.keeper = None
        self.snow_mem = []
        if self.hello.get("time_ticks") is not None and self.mode != "realtime":
            self.time_request = float(self.hello["time_ticks"]) % 24000.0   # start at the world's time of day
        self._load_world()
        try:
            while True:
                self.check()
                clock0 = self.clock_start + timedelta(seconds=self.model_total); slept = False
                if self.mode_request:
                    self.mode = self.mode_request; self.mode_request = None; self.failed = False
                    if self.env_built is not None and self.env_built["quality"] < 0: self._choose_quality()
                    if self.mode == "realtime":
                        if not self.clock_set:
                            self.clock_start = datetime.now().replace(microsecond=0); self.model_total = 0.0
                if self.date_request is not None:
                    d, self.date_request = self.date_request, None; self.new_weather = True
                    cur = self.clock_start + timedelta(seconds=self.model_total)
                    self.clock_set = d != "now"
                    tgt = datetime.now().replace(microsecond=0) if d == "now" else datetime.combine(d, cur.time())
                    self.clock_start += tgt - cur
                    log("model date set to", tgt.isoformat(timespec="minutes"))
                if self.time_request is not None:
                    # MC tick 0 = 06:00; keep the model date, move the time of day
                    sod = ((self.time_request - 18000.0) % 24000.0) / 24000.0 * 86400.0
                    cur = self.clock_start + timedelta(seconds=self.model_total)
                    tgt = datetime.combine(cur.date(), datetime.min.time()) + timedelta(seconds=round(sod))
                    if self.builds == 0 and self.resume is not None:
                        tgt += timedelta(days=round((cur - tgt).total_seconds() / 86400.0))
                    ahead, self.time_ahead = self.time_ahead, 0.0
                    if ahead > 0:                                       # asleep before midnight: the next morning, not this day's
                        tgt += timedelta(days=round((cur + timedelta(seconds=ahead) - tgt).total_seconds() / 86400.0))
                        slept = 900.0 <= (tgt - cur).total_seconds() <= 90000.0
                    self.clock_start += tgt - cur; self.time_request = None; self.new_weather = True
                    log("model time set to", tgt.isoformat(timespec="minutes"))
                self._clock_moved((self.clock_start + timedelta(seconds=self.model_total) - clock0).total_seconds(), slept); self.dated = True; self.now_mem = None
                if self.too_much:
                    self._lighter()
                if self.env != self.env_built:
                    self.failed = False
                    self.no_room = frozenset(); self.ask_gb = 0.0; self.look_s = 15.0
                    if self.env_built is not None and self.env["quality"] != self.env_built["quality"]: self._too_slow(-1)
                    if self.env_built is None or not env.same_but_size(self.env, self.env_built):
                        self.snap = None
                        self.new_weather = True
                    self.env_built = dict(self.env); env.now.update(self.env_built)
                    self._choose_quality()
                    log("environment", self.env_built)
                    if self.syn is not None and (self.syn.lat != self.env_built["lat"] or self.syn.land_v != self._continents()):
                        self.syn.save(); self.syn = self._syn_driver(self.env_built["lat"])
                if self.resume is not None:
                    if env.same_but_size(env.parse(self.resume["env"] or {}), self.env_built):
                        self.snap = self.resume["snap"]
                        d = self._season(self.player["x"], self.player["z"])[0] - self.resume["season"]
                        if self.snap and abs(d) > 3.0:
                            self._fresh_air(); log(f"saved air is {d:+.1f} K off the season (saved before worlds had one, or another date): the air is built anew")
                    else:
                        log("saved weather skipped: the environment boosts changed since")
                    self.resume = None
                if self.scen_request is not None:
                    self._new_scenario()
                if self.short:
                    self._wait_for_room(); continue
                self.lasted = 0.0
                try:
                    self.run_root(); errors = 0
                except Rebuild as r:
                    errors = 0
                    log("rebuild:", r); self._remember_now()
                    self._remember_snow(); self._remember_rain()
                    if self.scen_request is not None:
                        self._remember_snow(2)
                    self.snap = None
                    if r.carry:
                        try:
                            self.snap = self._snapshot()
                        except Exception:
                            traceback.print_exc(); log("carry-over snapshot failed; fresh start")
                except (Closed, ConnectionError) as e:
                    if not isinstance(e, Closed):
                        log(f"the game left while data was being sent ({type(e).__name__})")
                    self._remember_rain(save=True)
                    self._save_world()
                    raise Closed()
                except Exception as e:
                    traceback.print_exc()
                    self._remember_rain()
                    self.status("model_error", error=f"{type(e).__name__}: {e}"[:300])
                    self.new_weather = True
                    if isinstance(e, MemoryError) or "out of memory" in str(e).lower():       # (CUDA's own error is no MemoryError)
                        self.too_much = "found no room on the card", False; self.snap = None; continue
                    if self.lasted > 3600.0: errors = 0
                    if self.snap is not None:
                        self.snap = None; time.sleep(2.0); continue
                    errors += 1
                    self.failed = not isinstance(e, TerrainError)
                    if isinstance(e, TerrainError):
                        time.sleep(30.0); continue
                    if errors >= 3:
                        self.status("stopped", error="three model failures in a row")
                        raise Closed()
                    time.sleep(2.0)
                finally:
                    self._free()
        except Closed:
            if self.snap is not None or self.unsaved:
                self._save_world()
            raise
        finally:
            if self.keeper is not None:
                self.keeper.join()
            self.release_lock()
            if self.syn is not None:
                self.syn.save()

    def _season(self, px, pz):
        """K land and sea are warmer than in the mean of the year at this place and date."""
        if self.syn is None or not self.syn.terrain_land or not self.syn.use_land: return 0.0, 0.0
        g, day = self.syn.land, self.syn.date(); return float(g.season(px, -pz, day)), float(g.season(px, -pz, day, sea=True)) + float(g.current(px, -pz))

    def _fresh_air(self):
        """Drops the domain's own air; its snow stays."""
        for gid in (1, 2):
            e = self.snap.get(gid)
            if e is not None and e.get("sfc"):
                self.snow_mem = self.snow_mem[-(self.SNOW_MEM_N - 1):] + [dict(x0=float(e["x0"]), zs=float(e["zs"]), d=float(e["d"]),
                                 sfc={k: _host(e["sfc"][k]).astype(np.float32) for k in SNOW_FIELDS if k in e["sfc"]})]
        self.snap = self.air_anom = None; self.unsaved = True

    def _remember_now(self):
        """The weather at the ground of the root as it ends, for the hours after it (skipped.py)."""
        import skipped
        self.now_mem = None
        try:
            node = self.model.nodes_by_grid_id.get(1) if self.model is not None else None
            if node is None: return
            of = node.state.physics.output_fields(); fl = getattr(node.state.physics, "fields", None) or {}       # diagnostics; the ground's own state
            if of.get("T2") is None or not float(of["T2"].min()) > 150.0: log("no surface weather yet: hours skipped now bring no rain or snow"); return
            x0, zs = self._origin(node, 1); a = lambda v: _host(v).astype(float); rate = None
            q = [e for e in self.acc_log if e[0] < self.elapsed - 300.0]
            if q: rate = np.maximum(a(of["RAINNC"]) - a(q[0][1]), 0) / (self.elapsed - q[0][0]) * 3600.0       # mm/h over the last hour
            elif self.prev_acc.get(1) is not None and self.prev_acc[1]["rate"] is not None: rate = a(self.prev_acc[1]["rate"][0])
            h = a(node.state.ht); now = self.model_total + (self.elapsed if self.running else 0.0)
            past, up = skipped.trend(self.wet_log, now)
            self.now_mem = dict(h=h, d=float(node.cfg.run.dx), x0=float(x0), zs=float(zs), t2=a(of["T2"]), wx=a(of["U10"]), wz=-a(of["V10"]),
                                rate=np.zeros_like(h) if rate is None else rate, past=past, trend=up, cape=self.cape_mean)
            hist = self.prev_acc.get(1)
            if hist is not None and hist["rate"] is not None and self.cape_map is not None and self.cape_map.shape == h.shape:
                try: self.now_mem.update(inst=a(hist["rate"][0]), air=self._storm_air(node.state, a(hist["rate"][0])), seed=int(self.seed) + int(now))
                except Exception: traceback.print_exc(); log("the storms before the jump are carried on as plain rain")
            if fl.get("snow") is not None and fl.get("snowh") is not None: self.now_mem.update(swe=np.maximum(a(fl["snow"]), 0), deep=np.maximum(a(fl["snowh"]), 0))
        except Exception:
            traceback.print_exc(); log("the weather before the jump could not be kept")

    def _storm_air(self, st, rain):
        """The root's wind column and the energy of the air between its storms, for storms.Night."""
        import storms
        from scipy.ndimage import gaussian_filter
        m = lambda q: _host(q.astype("float64").reshape(q.shape[0], -1).mean(1)); zw = m(st.phb) / G; z = 0.5 * (zw[1:] + zw[:-1]) - zw[0]
        dry = gaussian_filter((rain > 0.5) * 1.0, 5) < 0.05; c = self.cape_map[dry] if dry.mean() > 0.05 else self.cape_map
        return dict(storms.winds(z, m(st.u[:, :, :-1]), m(st.v[:, :-1, :])), cape=float(np.median(c)))

    def _live_through(self, sec):
        """The player slept: the large-scale weather runs on hour by hour, and what it brings here falls, lies, thaws
        and blows (skipped.py)."""
        import skipped
        t0 = time.perf_counter(); m = self.now_mem; n = m["h"].shape[0]; k = np.linspace(0, n * m["d"], 5)
        X, Z = np.meshgrid(m["x0"] + k, m["zs"] - k)
        rh = float(np.mean(self.snd_base["rh_s"])) if getattr(self, "snd_base", None) else 0.7
        def look():
            s = self.syn.sample_grid(X, Z); return dict(rain=s["rain"], u1=s["u1"], v1=s["v1"], u2=s["u2"], v2=s["v2"], theta=s["theta"], rh=np.broadcast_to(air_rh(rh, s), X.shape))
        first = look(); parts = max(1, int(round(sec / 3600.0))); dts = [sec / parts] * parts; samples = []
        for dt in dts: how = self.syn.shift(dt); self.syn_ahead += dt; samples.append(look())
        if m.get("air") is not None and (m["air"]["cape"] >= 60.0 or m["rate"].max() > 5.0):      # storms pass in a quarter of an hour, not in one
            two = [first] + samples; samples = [{q: two[i][q] * (1 - f) + two[i + 1][q] * f for q in first} for i in range(parts) for f in (0.25, 0.5, 0.75, 1.0)]; parts *= 4; dts = [sec / parts] * parts
        at0 = self.clock_start + timedelta(seconds=self.model_total - sec); H = sec / parts / 3600.0
        steps = list(skipped.hours(m, first, samples, dts, at0.hour * 3600 + at0.minute * 60 + at0.second))
        fell = [(t, r, sn, H) for t, r, sn, _, _ in steps]
        if self.snap:
            for g in (1, 2):
                e = self.snap.get(g)
                if e is not None and e.get("sfc") and "snow" in e["sfc"]: e["sfc"] = {q: (_host(v) if q in SNOW_FIELDS else v) for q, v in e["sfc"].items()}; skipped.fall_on(e, fell, m["x0"], m["zs"], m["d"])
        for e in self.snow_mem: skipped.fall_on(e, fell, m["x0"], m["zs"], m["d"])
        rain, snow = sum(r for _, r, _, _ in fell) * H, sum(s for _, _, s, _ in fell) * H
        self.rain_sum.put(1, self.rain_sum.get(1, m["x0"], m["zs"], m["d"], n, n) + rain + snow, m["x0"], m["zs"], m["d"]); self.rain_sum.save()
        if "past" in (self.hello.get("caps") or []):
            s = 2 if n % 2 == 0 else 1; two = lambda a: (a.reshape(n // s, s, n // s, s).mean((1, 3)) if s > 1 else a)[::-1].astype(np.float32)
            arr = [("elev", two(m["h"]))]
            z = np.zeros_like(m["h"]); w, d = m.get("swe", z), m.get("deep", z)
            for i, (t, r, sn, wx, wz) in enumerate(steps):
                w, d = skipped.lie(w, d, t, r, sn, H); arr.append((f"{i}:snowm", two(100 * d)))
                arr += [(f"{i}:{q}", two(v)) for q, v in (("t2", t), ("rain", r), ("snow", sn), ("wx", wx), ("wz", wz))]
            self.conn.send_binary(PAST, dict(n=n // s, dx=m["d"] * s, x0=m["x0"], z0=m["zs"] - n * m["d"], steps=parts, hours=H), arr)
        log(f"before it {m.get('past') or 0:.2f} mm/h, trend {m.get('trend', 0):+.2f}/h, CAPE {m.get('cape', 0):.0f}; wind (10 m) {np.hypot(m['wx'], m['wz']).mean():.1f} -> {np.hypot(steps[-1][3], steps[-1][4]).mean():.1f} m/s")
        if m.get("night") is not None:
            import storms
            v = m["night"]; c = m["capes"]; say = lambda k: ", ".join(f"{i} {storms.NAMES[q].replace('a large', 'large')}" for q, i in k.items()) or "none"
            log(f"storms at bedtime: {say(v.kinds)}; shear {m['air']['shear']:.0f} m/s, energy between them {c[0]:.0f} -> {c[-1]:.0f} J/kg; new in the wider area: {say(v.count)}")
        log(f"slept {sec / 3600:.1f} h: large-scale weather {how} an hour, here {rain.mean():.1f} mm rain and {snow.mean():.1f} mm (as water) of snow on average, "
            f"most {rain.max():.0f} and {snow.max():.0f}, {time.perf_counter() - t0:.1f} s")

    def _clock_moved(self, sec, slept=False):
        """Snow stays."""
        if self.builds == 0 or abs(sec) < 450.0:
            return
        done = False; self.syn_ahead = 0.0; self.wet_log = []
        if slept and sec > 0 and self.syn is not None and self.syn.ready.is_set() and self.now_mem is not None:
            try:
                self._live_through(sec); done = True
            except (Closed, ConnectionError): raise
            except Exception:
                traceback.print_exc(); log("the hours slept through could not be worked out")
        try:
            if self.syn is not None and not done:
                t0 = time.perf_counter(); how = self.syn.shift(sec - self.syn_ahead)
                log(f"clock moved {sec / 3600:+.1f} h: large-scale weather {how}, {time.perf_counter() - t0:.1f} s")
        except Exception:
            traceback.print_exc(); log("large-scale weather could not be moved")
        if abs(sec) >= FRESH_AIR and self.snap:
            self._fresh_air()
            log("the domain starts in the air of the new time")

    def _continents(self):
        """Weather over continents: version of the land (land.py), 0 = none."""
        tag = str(self.hello.get("continent") or "")
        if not tag: return 2 if self.env["land"] >= 0.5 else 0
        try: return max(1, min(2, int(tag[5:].split("_")[0])))
        except ValueError: return 1

    def _sliders(self):
        """The world creation screen's sliders (land.py), or None: third part of the tag, "20x250x..."."""
        t = str(self.hello.get("continent") or "").split("_")
        try: return tuple(int(v) for v in t[2].split("x"))
        except (IndexError, ValueError): return None

    def _climate_tag(self):
        """Land.set_climate's argument: the last part of the tag, "c2" or "c2n1905s3034"."""
        t = str(self.hello.get("continent") or "").split("_")[-1]
        return t[1:] if t.startswith("c") else "1"

    def _syn_args(self, lat, scen):
        """What SynopticDriver needs for the weather scenario scen: (positional, keyword)."""
        tag = "" if lat == 45.0 else f"_lat{lat:.0f}"
        sc = f"_s{scen}" if scen else ""
        land, p = self._continents(), self._sliders()
        if self.hello.get("continent"): sc += "_arwen" + (str(land) if land > 1 else "") + ("_" + "x".join(map(str, p)) if p else "")
        return ((self._wseed(scen), os.path.join(self.state_dir, f"synoptic_{self.seed}{tag}{sc}.npz")),
                dict(lat=lat, world=self.seed, land=land, sliders=p, terrain_land=bool(self.hello.get("continent")), climate=self._climate_tag()))

    def _syn_driver(self, lat):
        a, kw = self._syn_args(lat, self.scen); n = next((q for q in self.next_syn or () if q["scen"] == self.scen and q["proc"] is not None), None)
        def after():
            try: n["proc"].wait(120)
            except Exception as e: log(f"the weather being prepared did not finish ({e!r}); spun up here")
        return SynopticDriver(*a, **kw, log=log, after=after if n else None, date=lambda: self.clock_start + timedelta(seconds=self.model_total + (self.elapsed if getattr(self, "running", False) else 0.0))
                              if getattr(self, "dated", False) else None)

    # Weather scenarios
    @property
    def wseed(self):
        return self._wseed(self.scen)

    def _wseed(self, scen):
        return self.seed if not scen else (self.seed * 1000003 + scen * 7368787) & 0x7FFFFFFFFFFFFFFF

    # The next few weathers, spun up in the background while the model runs
    new_weather = False
    next_syn = None
    _noted = None; AHEAD, SPINS = 4, 1

    def _next_ok(self, n):
        d = abs(n["doy"] - self._date_now().timetuple().tm_yday) % 365
        return n["lat"] == self.env_built["lat"] and min(d, 365 - d) <= 7 and (n["proc"] is None or n["proc"].poll() in (None, 0))

    def _date_now(self):
        return self.clock_start + timedelta(seconds=self.model_total + self.elapsed)

    def _pick_next(self):
        """The scenario a restart takes: a finished one, else the one that will be finished first, else any."""
        q = [n for n in self.next_syn or () if n["scen"] != self.scen and self._next_ok(n)]
        q.sort(key=lambda n: n["proc"] is not None and n["proc"].poll() is None)
        return q[0]["scen"] if q else self._any_scenario()

    def _prepare_next(self):
        if not self.args.synoptic or self.syn is None or not self.syn.ready.is_set(): return
        note = self.world_path[:-4] + ".next.json"
        if self.next_syn is None:
            try:
                with open(note) as f: old = json.load(f)
                self.next_syn = [dict(n, proc=None) for n in (old if isinstance(old, list) else [old]) if os.path.exists(n["path"])]
            except (OSError, ValueError, KeyError, TypeError): self.next_syn = []
        keep = []
        for n in self.next_syn:
            if n["scen"] == self.scen: continue
            if n["proc"] is not None and n["proc"].poll() not in (None, 0):
                log("preparing the next weather failed; restarts take longer"); self._next_look = float("inf"); continue
            if self._next_ok(n): keep.append(n); continue
            if n["proc"] is not None and n["proc"].poll() is None: n["proc"].kill(); n["proc"].wait()
            for q in (n["path"], n["path"] + ".tmp.npz"):
                if os.path.exists(q): os.remove(q)
        new = len(keep) < self.AHEAD and sum(n["proc"] is not None and n["proc"].poll() is None for n in keep) < self.SPINS and self._next_look < float("inf")
        if new:
            import subprocess
            d, lat = self._date_now(), self.env_built["lat"]; scen = self._any_scenario(); a, kw = self._syn_args(lat, scen)
            keep.append(dict(scen=scen, lat=lat, doy=d.timetuple().tm_yday, path=a[1], proc=subprocess.Popen(
                [sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "prespin.py"), json.dumps(dict(args=a, kw=kw, date=d.isoformat()))],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)))
        ids = [n["scen"] for n in keep]
        if ids != self._noted:
            with open(note + ".tmp", "w") as f: json.dump([{k: v for k, v in n.items() if k != "proc"} for n in keep], f)
            os.replace(note + ".tmp", note); self._noted = ids
        self.next_syn = keep

    @staticmethod
    def _any_scenario(): return 1 + int.from_bytes(os.urandom(4), "little") % 0x7FFFFFFE

    def _scen_path(self):
        return self.world_path[:-4] + ".scenario.json"

    def _load_scenario(self):
        try:
            with open(self._scen_path()) as f:
                n = int(json.load(f)["scenario"])
            log(f"weather scenario {n}")
            return n
        except FileNotFoundError:
            return 0
        except Exception as e:
            log(f"scenario file unreadable ({e!r}); the world's own weather"); return 0

    def _new_scenario(self):
        """Other large-scale weather, airmass, bands and layers. Snow (snow_mem), the clock and the terrain stay."""
        self.scen, self.scen_request = self.scen_request, None; self.new_weather = True
        if self.date_request is None and self.time_request is None and self.env == self.env_built: self.rebuild_reason = None
        self.snap = self.air_anom = self.bands = None; self.failed = False
        os.makedirs(self.state_dir, exist_ok=True)
        tmp = self._scen_path() + ".tmp"
        with open(tmp, "w") as f:
            json.dump(dict(scenario=self.scen), f)
        os.replace(tmp, self._scen_path())
        if self.syn is not None:
            self.syn = self._syn_driver(self.env_built["lat"])
        if self.next_syn: self.next_syn = [n for n in self.next_syn if n["scen"] != self.scen]
        self.unsaved = True
        log(f"new weather scenario {self.scen}")

    def _install_fixes(self):
        # ArWen's own commands turn its fast kernels on this way; a program that calls the model directly has to ask
        os.environ.setdefault("GPUWM_FAST_DEFAULTS", "1")
        import fastpatch
        if not self.args.stock_waits:
            fastpatch.late_guards()
            fastpatch.no_flux_sums()
        if not self.args.stock_surface:
            got = fastpatch.surface_fixes()
            if got: log("surface fixes: " + ", ".join(got))
        self._skin_before_check()

    SNOW_MEM_N = 48

    def _remember_snow(self, gid=1):
        """Keep the root's lying snow (host copy, world placed) so a later root over the same ground starts with it:
        teleporting away and back, or the root moving, does not reset the snow."""
        try:
            node = self.model.nodes_by_grid_id.get(gid) if self.model is not None else None
            fl = getattr(node.state.physics, "fields", None) if node is not None else None
            if not fl or fl.get("snow") is None:
                return
            x0, zs = self._origin(node, gid); d = node.cfg.run.dx
            sfc = {k: _host(fl[k]).astype(np.float32) for k in SNOW_FIELDS if fl.get(k) is not None}
            ny, nx = sfc["snow"].shape
            e = dict(x0=float(x0), zs=float(zs), d=float(d), sfc=sfc)
            cov = lambda o: (o["x0"] >= x0 and o["x0"] + o["sfc"]["snow"].shape[1] * o["d"] <= x0 + nx * d
                             and o["zs"] <= zs and o["zs"] - o["sfc"]["snow"].shape[0] * o["d"] >= zs - ny * d)
            self.snow_mem = [o for o in self.snow_mem if not cov(o)][-(self.SNOW_MEM_N - 1):] + [e]
        except Exception:
            traceback.print_exc(); log("snow memory: could not keep the root's snow")

    def _remember_rain(self, save=False):
        """The precipitation sums of the running grids go to their places in the world (rainsum.py)."""
        try:
            r = getattr(self, "_root_acc", None)
            if r is not None:
                self.rain_sum.put(1, _host(r[0]), *r[1:])
                for gid, h in self.prev_acc.items():
                    if gid == 1 or h.get("tot") is None:
                        continue
                    _, x0, zs = h["org"]; d = h["d"]; t = h["tot"]
                    self.rain_sum.put(gid, _host(t - self._root_tot_at(x0, zs, d, *t.shape)), x0, zs, d)
            if save:
                self.rain_sum.save()
        except Exception:
            traceback.print_exc(); log("precipitation sum: could not be kept")

    def _forget_rain(self):
        """The map's precipitation sum starts over, everywhere. Only that layer reads it: the model's own RAINNC, the
        rain rate and the ground (snow, floods) stay as they are."""
        for h in self.prev_acc.values():
            if h.get("tot") is not None:
                h["tot"] = h["tot"] * 0
        r = getattr(self, "_root_acc", None)
        if r is not None:
            self._root_acc = (r[0] * 0, *r[1:])
        self.rain_sum.clear()
        log("precipitation sum reset")

    def _nest_tot(self, gid, x0, zs, d, ny, nx):
        import cupy as cp
        t = self._root_tot_at(x0, zs, d, ny, nx)
        return None if t is None else cp.maximum(t + cp.asarray(self.rain_sum.get(gid, x0, zs, d, ny, nx), cp.float64), 0)

    def _snapshot(self):
        g = self.geo; out = {}
        for gid, node in self.model.nodes_by_grid_id.items():
            x0, zs = self._origin(node, gid)
            out[gid] = snapshot(node, x0, zs)
        out[1]["base"] = (np.array(self.base_snd["theta"]), float(self.base_snd["p_surf"]))
        log("carry-over snapshot", {k: (v["th"].shape, sorted(v["q"])) for k, v in out.items()})
        return out

    KEEP_S = 300.0

    def _save_world(self, wait=True):
        """The running weather (as a carry-over snapshot), the model clock and the starting airmass go to disk; the
        next session in this world builds carried from it."""
        try:
            tw = time.perf_counter()
            if self.model is not None:
                snap = self._snapshot()
                bad = [f"g{g} {k}" for g, d in snap.items() for k in ("th", "u", "v") if not bool(_xp(d[k]).isfinite(d[k]).all())]
                if bad:
                    log(f"world weather not saved: not finite in {bad}"); return
                self._remember_snow()
            elif self.snap is not None or self.unsaved:
                snap = self.snap or {}
            else:
                return
            arr = {}
            for n, e in enumerate(self.snow_mem):
                for k, v in e["sfc"].items():
                    arr[f"mem{n}_{k}"] = v
            for gid, d in snap.items():
                for k in SNAP_KEYS:
                    if k in d:
                        arr[f"g{gid}_{k}"] = _host(d[k])
                for part in ("q", "sfc", "soil"):
                    for k, v in d.get(part, {}).items():
                        arr[f"g{gid}_{part}_{k}"] = _host(v)
            meta = dict(version=1, grids={str(g): dict(x0=float(d["x0"]), zs=float(d["zs"]), d=float(d["d"]), q=sorted(d["q"]),
                                                     sfc=sorted(d.get("sfc", {})), soil=sorted(d.get("soil", {}))) for g, d in snap.items()},
                        clock=(self.clock_start + timedelta(seconds=self.model_total
                               + (self.elapsed if self.model is not None and self.running else 0.0))).isoformat(), clock_set=self.clock_set,
                        mode=self.mode, env=self.env_built, scale=[float(self.hello.get("h", 1.0)), float(self.hello.get("k", K))],
                        snow_mem=[dict(x0=e["x0"], zs=e["zs"], d=e["d"], sfc=sorted(e["sfc"])) for e in self.snow_mem], seed=self.seed, world=self.hello.get("world"), scenario=self.scen, season=float(getattr(self, "season_built", 0.0)))
            if self.air_anom is not None:
                arr["air_z"], arr["air_k"] = (np.asarray(a, np.float64) for a in self.air_anom)
            if (snap.get(1) or {}).get("base") is not None:
                arr["base_theta"], arr["base_p"] = snap[1]["base"][0], np.float64(snap[1]["base"][1])
            arr["meta"] = np.frombuffer(json.dumps(meta).encode(), np.uint8)
            del snap
            if self.keeper is not None:
                self.keeper.join()
            t_host = time.perf_counter() - tw
            self.unsaved = False; self.kept_t = time.perf_counter()
            if self.closed or wait:
                self.snap = None

            def write():
                try:
                    os.makedirs(os.path.dirname(self.world_path), exist_ok=True)
                    tmp = self.world_path + ".tmp.npz"
                    _savez_fast(tmp, arr)
                    os.replace(tmp, self.world_path)
                    log(f"world weather saved to {self.world_path} ({os.path.getsize(self.world_path) / 1e6:.0f} MB, "
                        f"model time {meta['clock']}, {time.perf_counter() - tw:.1f} s{'' if wait else f', model held {t_host:.2f} s'})")
                except Exception:
                    traceback.print_exc(); log("world weather: save failed")
            self.keeper = None
            if wait:
                write()
            else:
                self.keeper = threading.Thread(target=write, daemon=True, name="keep-weather"); self.keeper.start()
        except Exception:
            traceback.print_exc(); log("world weather: save failed")

    def _load_world(self):
        """Rejoining: the saved weather is carried into the first build, the model clock continues from it."""
        p = getattr(self, "world_path", None)
        if not p or not os.path.exists(p):
            return
        try:
            import cupy as cp
            with np.load(p, allow_pickle=False) as z:
                meta = json.loads(bytes(z["meta"]).decode())
                cur = [float(self.hello.get("h", 1.0)), float(self.hello.get("k", K))]
                sav = meta.get("scale") or ([1.0, 3.0] if self.hello.get("terrain") == "minecraft" else cur)
                if max(abs(a - b) for a, b in zip(sav, cur)) > 1e-6:
                    log(f"world weather in {p} was saved at {sav[0]:g}/{sav[1]:g} m per block, world now "
                        f"{cur[0]:g}/{cur[1]:g}; fresh start")
                    return
                snap = {}
                for g, gm in meta["grids"].items():
                    gid = int(g)
                    d = dict(x0=gm["x0"], zs=gm["zs"], d=gm["d"])
                    for k in SNAP_KEYS:
                        if f"g{gid}_{k}" in z.files:
                            d[k] = cp.asarray(z[f"g{gid}_{k}"])
                    d["q"] = {k: cp.asarray(z[f"g{gid}_q_{k}"]) for k in gm["q"]}
                    d["sfc"] = {k: cp.asarray(z[f"g{gid}_sfc_{k}"]) for k in gm.get("sfc", [])}
                    d["soil"] = {k: cp.asarray(z[f"g{gid}_soil_{k}"]) for k in gm.get("soil", [])}
                    snap[gid] = d
                if 1 in snap and "base_theta" in z.files:
                    snap[1]["base"] = (np.array(z["base_theta"]), float(z["base_p"]))
                self.snow_mem = [dict(x0=e["x0"], zs=e["zs"], d=e["d"],
                                      sfc={k: np.array(z[f"mem{n}_{k}"]) for k in e["sfc"]})
                                 for n, e in enumerate(meta.get("snow_mem", []))]
                same = int(meta.get("scenario", 0)) == self.scen
                if same and "air_z" in z.files:
                    self.air_anom = (np.array(z["air_z"]), np.array(z["air_k"]))
            pile = edge_pileup(snap[1]) if same and 1 in snap and "th" in snap[1] else 0.0
            if pile > 3.5:
                log(f"saved air has a runaway warm layer at its edges ({pile:.1f} K): the air is built anew from the synoptic state; "
                    "date, large-scale weather and snow are kept")
                snap = {}
            if same:
                self.resume = dict(snap=snap or None, env=meta.get("env"), season=float(meta.get("season", 0.0)))
            else:
                log("saved weather is from another scenario: only its snow and clock are used")
            self.clock_set = bool(meta.get("clock_set"))
            if self.mode != "realtime" or self.clock_set:
                self.clock_start = datetime.fromisoformat(meta["clock"]); self.model_total = 0.0
            log(f"world weather loaded from {p} (model time {meta['clock']}, grids {sorted(snap)})")
        except Exception:
            traceback.print_exc(); log("world weather: load failed; fresh start")
            self.resume = None

    def _origin(self, node, gid):
        """World metres of the node's west and south edges."""
        g = self.geo
        if gid == 1:
            return g["x_west"], g["z_south"]
        return (g["x_west"] + (node.cfg.i_parent_start - 1) * g["dx"],
                g["z_south"] - (node.cfg.j_parent_start - 1) * g["dx"])

    def _free(self):
        import cupy as cp
        self.model = self.runner = None
        gc.collect(); cp.get_default_memory_pool().free_all_blocks()

    def _stay(self, px, pz, dx):
        s = (self.snap or {}).get(1)
        if s is None or abs(s["d"] - dx) > 1e-3 or s["th"].shape != (NZ, NP, NP):
            return None
        xw, zn = round(s["x0"] / dx) * dx, round(s["zs"] / dx) * dx - NP * dx
        m = EDGE_MARGIN + NC / RATIO / 2 + 4
        ok = m <= (px - xw) / dx <= NP - m and m <= (pz - zn) / dx <= NP - m
        return (xw, zn) if ok else None

    def run_root(self):
        import cupy as cp
        from gpuwm.config import RunConfig, validate_run_config
        from gpuwm.physics_compat import single_domain_runtime_switches
        from gpuwm.experiment import DomainConfig, ExperimentConfig, VerticalConfig, ProjectionConfig, RelocationConfig
        from gpuwm.static.lambert import grids_from_projection_config
        from gpuwm.core.model import execute_experiment
        from gpuwm.core.relocation_runner import RelocationRunner
        from gpuwm.core.diagnostics import update_diagnostics
        from gpuwm.core.physics import initialize_physics
        from gpuwm.verify.cases.nest_ideal_common import (assemble_idealized_tree, _preserve_parent_map_policy,
                                                           consume_history_reflectivity)
        ql = self.quality; m = dict(MODES[self.mode], **env.STEPS.get(ql, {})); self.dts = m["dts"]
        dx = m["dx"]; hist = 10 * m["cadence"] if ql == 2 else self.args.hist
        self.status("building", mode=self.mode, dx_inner=dx / RATIO)

        L = NP * dx
        for it in range(4):
            px, pz = float(self.player["x"]), float(self.player["z"])
            x_west = round((px - L / 2) / dx) * dx; z_north = round((pz - L / 2) / dx) * dx
            stay = self._stay(px, pz, dx)
            if stay is not None:
                x_west, z_north = stay
            if it and (x_west, z_north) == prev:
                break
            t0 = time.perf_counter()
            head, arr, nmiss = self.root_terrain(x_west, z_north, dx, self.args.sub, (px, pz))
            prev = (x_west, z_north)
            log(f"terrain placement {it}: {nmiss} new chunks in {time.perf_counter() - t0:.1f} s")
            if nmiss == 0:
                break
        self.geo = dict(x_west=x_west, z_north=z_north, z_south=z_north + L, dx=dx)
        self.terr = self._map_terrain(head, arr, x_west, z_north, dx)
        if "tsl" in arr:
            clipped = float(np.mean(np.abs(arr["tsl"].astype(np.int32)) == 300))
            if clipped > 0.02:
                log(f"terrain climate planes clipped at +-3 C in {clipped:.0%} of samples (old mod jar); not used")
                arr = {k: v for k, v in arr.items() if k not in ("tsl", "lapse")}
        root, tinfo = terrain_to_root(head, arr, self.sea_y, dx, self.K)
        log("terrain", tinfo)
        res = apply_td_climate(root)
        root, cinfo = res if res else apply_climate(root, self.seed, x_west, self.geo["z_south"], dx,
                                                    float(self.hello.get("h", 1.0)))
        for kk in ("tclim", "sst") if not self.args.open_edges else ():
            if kk in root:
                root[kk] = taper_edges(np.asarray(root[kk], dtype=np.float64), TAPER, 0.0)
        log("climate", cinfo)
        self.terr_climate = (np.array(root["td_tsl"]), np.array(root["td_lapse"]), arr.get("rain")) if res else None
        dt_, dd_ = env.now["temp"], env.now["dew"]
        if dt_:
            root = dict(root, tclim=np.where(root["water"], np.maximum(root["tclim"] + dt_, 272.0), root["tclim"] + dt_),
                        sst=np.maximum(root["sst"] + dt_, 271.4))
        # worlds of type ArWen: Terrain Diffusion's climate is the mean of the year, the date makes it summer or
        # winter
        sl, sw = self._season(px, pz); self.season_built = sl
        if sl or sw:
            root = dict(root, tclim=np.where(root["water"], np.maximum(root["tclim"] + sw, 272.0), root["tclim"] + sl), sst=np.maximum(root["sst"] + sw, 271.4))
            log(f"season: land {sl:+.1f} K, sea {sw:+.1f} K")
        if dd_:
            root = dict(root, smois=np.where(root["water"], 1.0, np.clip(root["smois"] * (1 + 0.06 * dd_), 0.05, 0.45)))
        h = root["h"]; self.root = root
        self.fine = None
        if self.args.sub == RATIO and not self.args.no_fine_nest:
            self.fine, finfo = terrain_fine(head, arr, self.sea_y, dx, self.K, root)
            if dd_:
                f = self.fine
                f["smois"] = np.where(f["water"], 1.0, np.clip(f["smois"] * (1 + 0.06 * dd_), 0.05, 0.45))
            log("nest terrain", finfo)
        self.builds += 1
        old = (self.snap or {}).get(1)
        if old is not None and "th" in old:
            W = old["th"].shape[2] * old["d"]; S_ = old["th"].shape[1] * old["d"]
            ox = min(old["x0"] + W, x_west + L) - max(old["x0"], x_west); oz = min(old["zs"], z_north + L) - max(old["zs"] - S_, z_north)
            out = not (old["x0"] <= px <= old["x0"] + W and old["zs"] - S_ <= pz <= old["zs"])
            both = max(ox, 0.0) * max(oz, 0.0) / (L * L)
            if both < (0.9 if out else 0.1):
                self._fresh_air(); stay = None; log("far from the last place: the domain starts in the air mass that is here")
        if self.syn is not None and not self.syn.ready.is_set():
            log("waiting for the synoptic spin-up")
            t1 = time.perf_counter()
            while not self.syn.ready.wait(0.1) and time.perf_counter() - t1 < 90:
                self.check()
        e = self.syn.eml_at(px, pz) if self.syn is not None and self.syn.ready.is_set() else None
        SC.EML = None if e is None else float(e)
        snd = world_profile(root, self.wseed, dx, (self.clock_start - datetime(2000, 1, 1)).total_seconds() + self.model_total)
        self.snd_base = dict(snd); self.forcing = None; self.syn_s = None
        if self.syn is not None and self.syn.ready.is_set():
            self.syn.player_at(px, pz)
            s = self.syn.sample(px, pz)
            za = snd["z"]
            snd["u"], snd["v"] = wind_profile(s, za, np.maximum(za - float(np.mean(h)), 0.0)); snd["rh_s"] = air_rh(snd["rh_s"], s)
            if not self.snap:
                an = self.syn.profiles(s, za, za)["theta_anom"]; an = an * near_surface_share(za, float(self.syn.land.at(self.syn.land.inner, px, -pz)) if self.syn.use_land else 0.0, an)
                self.air_anom = (np.array(za), an)
                snd["theta"] = snd["theta"] + an
                ex = np.empty_like(za); ex[0] = 1.0
                for kk in range(1, za.size):
                    ex[kk] = ex[kk - 1] - G / 1004.5 * (za[kk] - za[kk - 1]) / (0.5 * (snd["theta"][kk] + snd["theta"][kk - 1]))
                snd["exner"] = ex
            snd["wdir"] = round(float(np.degrees(np.arctan2(-snd["u"][10], -snd["v"][10]))) % 360)
            log(f"synoptic at player: ps {s['ps'] / 100:+.1f} hPa, theta' {s['theta']:+.1f} K, w {s['w'] * 100:+.1f} cm/s, "
                f"air mass humidity x{np.exp(s['moist']):.2f}, season x{self.syn.amp:.2f}, wind 2.5 km ({s['u2']:+.1f},{s['v2']:+.1f}) 7.5 km ({s['u1']:+.1f},{s['v1']:+.1f})")
        old = (self.snap or {}).get(1)
        if stay is not None and old.get("base") is not None and old["base"][0].size == snd["z"].size:
            snd["theta"], snd["p_surf"] = np.array(old["base"][0], np.float64), float(old["base"][1])
        self.snd = snd
        log(f"world atmosphere: sea-level T {snd['t_mean'] - 273.15:.1f} C, anomaly "
            f"{snd['anom'].min():+.1f}..{snd['anom'].max():+.1f} K, surface RH {snd['rh_s'].min():.2f}.."
            f"{snd['rh_s'].max():.2f}, wind from {snd['wdir']} deg")
        snap = self.snap; carried = {}
        cr = 0.0
        if snap and 1 in snap and all(k in snap[1] for k in ("u", "v", "w", "z")):
            cr = air_cr(*(snap[1][k] for k in ("u", "v", "w", "z")), dx); cr = cr if np.isfinite(cr) else 0.0
        dt, sp = pick_dt(m, snd["u"], snd["v"], self.failed or self.hurry, cr); self.dt_now = dt; self.hurry = False
        log(f"time step {dt:g} s (large-scale |u|+|v| up to {sp:.0f} m/s = {sp * dt / dx:.2f} cells per step, the carried air {cr * dt:.2f}"
            f"{', shortest after a model failure' if self.failed else ''})")

        start = self.clock_start + timedelta(seconds=self.model_total)
        opts = single_domain_runtime_switches("thompson-mp8-shinhong-mm5-noah-rrtmg-legacy-v1")
        radt = max(self.args.radt, LIGHT_RADT) if ql == 2 else self.args.radt
        opts.update(radt=radt, radt_minutes=radt)
        if ql == 2:
            opts.update(mp_physics=6)
        radiation_batches(narrow=ql > 0 or not self.args.wide_radiation)
        opts.update(nx=NP, ny=NP, nz=NZ, dx=dx, dy=dx, ztop=ZTOP, dt=dt, p_surf=snd["p_surf"],
                    run_seconds=RUN_S, output_interval_s=hist, moist=True, open_x=False, open_y=False,
                    damp_opt=3, zdamp=5000.0, dampcoef=0.2, emdiv=0.01,
                    w_damping=1, epssm=0.5,
                    specified=False, terrain_opt=1, time_step_sound=self.args.sound or sound_steps(dt, dx), hailcast_opt=0, km_opt=4, diff_opt=1,
                    mix_full_fields=True, grid_id=1, ra_sw_eclipse=0)
        if self.args.open_edges:
            opts.update(specified=True, spec_bdy_width=10, relax_zone=9, spec_exp=0.0, relax_w=True, relax_timescale_s=0.0)
        rrun = RunConfig(**opts); validate_run_config(rrun)
        crun = replace(rrun, nx=NC, ny=NC, dx=dx / RATIO, dy=dx / RATIO,
                       dt=float(np.float32(dt) / np.float32(RATIO)), nested=True, grid_id=2,
                       specified=False, spec_bdy_width=5, spec_zone=1, relax_zone=4, spec_exp=0.0,
                       bldt=dt / 60.0 if self.args.pbl_once else 0.0)
        if self.args.radt_root > radt:
            rrun = replace(rrun, radt=self.args.radt_root, radt_minutes=self.args.radt_root)
        nxp = NC / RATIO
        ci0 = int(round((px - x_west) / dx - nxp / 2)); cj0 = int(round((self.geo["z_south"] - pz) / dx - nxp / 2))
        lo, hi = EDGE_MARGIN, NP - int(np.ceil(nxp)) - EDGE_MARGIN
        ci0, cj0 = int(np.clip(ci0, lo, hi)), int(np.clip(cj0, lo, hi))
        s2 = (snap or {}).get(2)
        if s2 is not None and s2["th"].shape == (NZ, NC, NC) and abs(s2["d"] - dx / RATIO) < 1e-3:
            ci, cj = round((s2["x0"] - x_west) / dx), round((self.geo["z_south"] - s2["zs"]) / dx)
            if max(abs(ci - ci0), abs(cj - cj0)) <= max(self.args.deadband, 2):
                ci0, cj0 = ci, cj
        root_dc = DomainConfig(grid_id=1, parent_id=0, i_parent_start=1, j_parent_start=1, parent_grid_ratio=1,
                               parent_time_step_ratio=1, history_interval_s=hist, run=rrun, time_step=int(dt))
        child_dc = DomainConfig(grid_id=2, parent_id=1, i_parent_start=ci0 + 1, j_parent_start=cj0 + 1,
                                parent_grid_ratio=RATIO, parent_time_step_ratio=RATIO, history_interval_s=hist,
                                run=crun)
        reloc = RelocationConfig(enabled=True, grid_id=2)
        runner_cfg = replace(reloc); object.__setattr__(runner_cfg, "cadence_seconds", m["cadence"])
        exp = ExperimentConfig(name="mc_weather", start_time=start, run_seconds=RUN_S,
                               vertical=VerticalConfig((), 0.0, 1, 0.2),
                               projection=ProjectionConfig("lambert", float(self.env_built["lat"]), 0.0, 30.0, 60.0, 0.0),
                               restart_interval_s=0.0, domains=(root_dc, child_dc), relocation=reloc)

        def cells_of(dc, n):
            if dc.grid_id == 1:
                return np.arange(NP), np.arange(NP)
            f = (np.arange(n) + 0.5) / RATIO
            return (np.clip((dc.j_parent_start - 1 + f).astype(int), 0, NP - 1),
                    np.clip((dc.i_parent_start - 1 + f).astype(int), 0, NP - 1))

        fine = self.fine

        def fine_idx(dc):
            return ((dc.j_parent_start - 1) * RATIO + np.arange(dc.run.ny),
                    (dc.i_parent_start - 1) * RATIO + np.arange(dc.run.nx))

        def refine(state, dc):
            import cupy as cp
            from gpuwm.core.grid import make_vertical_coord, make_base_state
            from gpuwm.core.nest_interp import blend_terrain
            from gpuwm.ingest.relocation_init import clamp_interpolation_undershoot
            from gpuwm.ingest.nest_init import seed_rk_time_t_copies
            J, I = fine_idx(dc); bs = self.base_snd
            hf = cp.asarray(fine["h"][np.ix_(J, I)], dtype=state.ht.dtype)
            blend_terrain(state.ht.copy(), hf, spec_bdy_width=dc.run.spec_bdy_width, blend_width=5)
            # clip both ends: blending/interpolation leaves sea-level cells at ~-3e-8 m, which make_base_state rejects
            hb = np.clip(cp.asnumpy(hf).astype(np.float64), 0.0, bs["ztop"] - 1000.0)
            coord = make_vertical_coord(bs["nz"], hybrid_opt=bs["hybrid_opt"], etac=bs["etac"])
            base = make_base_state(coord, lambda z: np.interp(z, bs["z"], bs["theta"]), bs["p_surf"], bs["ztop"],
                                   terrain_z=hb)
            state.load_base(coord, base)
            rebalance_state(state)
            update_diagnostics(state, dc.run.hypsometric_opt)
            clamp_interpolation_undershoot(state)
            seed_rk_time_t_copies(state)

        def prepare(state, dc, grid, start_time, do_refine=True):
            if fine is not None and do_refine and dc.grid_id == 2:
                refine(state, dc)
            if snap and dc.grid_id == 2 and 2 in snap and 2 not in carried:
                x0 = x_west + (dc.i_parent_start - 1) * dx; zs = self.geo["z_south"] - (dc.j_parent_start - 1) * dx
                carried[2] = round(apply_carry(state, dc.run, snap[2], x0, zs, 8, 12), 3)
            update_diagnostics(state, dc.run.hypsometric_opt)
            hh = state.ht.get().astype(np.float64)
            if fine is not None and dc.grid_id == 2:
                jj, ii = fine_idx(dc); src = fine
            else:
                (jj, ii), src = cells_of(dc, dc.run.nx), root
            lat, lon = grid.latlon_mass()
            return initialize_physics(state, dc.run, **surface_kwargs(src, jj, ii, hh, self.air_anom),
                                      radiation_start_time=start_time, radiation_latitude=lat,
                                      radiation_longitude=lon)

        import fastpatch; fastpatch.forget()
        tb = time.perf_counter()
        rs = self._root_state(rrun, h, snd, plain=not (snap and 1 in snap))
        if snap and 1 in snap:
            carried[1] = round(apply_carry(rs, rrun, snap[1], x_west, self.geo["z_south"], TAPER, TAPER,
                                                 ramp=3 * RAMP, match=True), 3)
        model = assemble_idealized_tree(exp, rs, grids=grids_from_projection_config(exp), domain_preparer=prepare)
        srcs = list(getattr(self, "snow_mem", [])) + ([snap.get(1), snap.get(2)] if snap else [])
        if any(srcs):
            for gid, node in model.nodes_by_grid_id.items():
                try:
                    gx0, gzs = self._origin(node, gid)
                    carried[f"snow{gid}"] = apply_snow(node.state, gx0, gzs, node.cfg.run.dx, srcs)
                except Exception:
                    traceback.print_exc(); log(f"snow carry g{gid} failed")
        for gid, node in model.nodes_by_grid_id.items() if snap else ():
            try:
                gx0, gzs = self._origin(node, gid); st = node.state
                if gid in snap and same_place(snap[gid], gx0, gzs, node.cfg.run.dx, st.thp.shape):
                    carried[f"ground{gid}"] = len(apply_soil(st, snap[gid]))
            except Exception:
                traceback.print_exc(); log(f"ground carry g{gid} failed")
        self.edges = None
        if self.args.open_edges:
            self.edges = EdgeFeed(self.syn if self.syn is not None and self.syn.ready.is_set() else None, rrun, log=log)
            if self.bands is None or self.bands.seed != self.wseed:
                self.bands = MoistBands(self.wseed)
            self.edges.bands = self.bands
            self._edge_attach(model.nodes_by_grid_id[1].state)
        cp.cuda.Device().synchronize()
        self.snap = snap = None
        log(f"built in {time.perf_counter() - tb:.1f} s, mode {self.mode}, start {start}, carried weather {carried}")

        def on_child_built(initialized, new_dc, parent_node):
            _preserve_parent_map_policy(parent_node.state, initialized.state)
            prepare(initialized.state, new_dc, initialized.grid, exp.start_time, do_refine=False)
            set_diff1_reference(initialized.state)

        nest_init = None
        if fine is not None:
            from gpuwm.ingest.nest_init import parent_only_init
            from gpuwm.core.relocation_runner import STRIP_FILL_SOURCE

            def nest_init(new_dc, parent_node, **extra):
                initialized = parent_only_init(new_dc, parent_node, **extra)
                refine(initialized.state, new_dc)
                return initialized
            nest_init.static_provenance = "mc-weather fine terrain (Minecraft samples, one per child cell)"
            nest_init.strip_fill_source = STRIP_FILL_SOURCE
            nest_init.donor_alignment_frame_width = 12

            def _post(*, source_state, target_state, plan):
                update_diagnostics(target_state, crun.hypsometric_opt)
                return {"rederived": "update_diagnostics"}
            nest_init.post_transplant = _post

        runner = RelocationRunner(config=runner_cfg, schedule=model.schedule, on_child_built=on_child_built,
                                  provider=self._provider, staging="device", initializer=nest_init,
                                  static_provenance=(nest_init.static_provenance if nest_init else None))
        self.model, self.runner = model, runner
        self.zcache = {}; self.prev_acc = {}; self._root_acc = None; self.acc_log = []
        self.push = None; self.support = 0.0
        self.moved = 0; self.wall_anchor = time.perf_counter(); self.model_anchor = 0.0
        self.last_export = 0.0; self.last_time = 0.0; self.start_dt = start; self.elapsed = 0.0
        self.rt_hist = []; t = time.perf_counter(); self._pace = (t + 30.0, None, 0)
        self._snap_t = {}
        self.prof = dict(t0=t, out=t, m0=0.0, step=0.0, export=0.0, gc=0.0, sleep=0.0, moves=0)
        zm = np.asarray(model.nodes_by_grid_id[1].state.height_half(), np.float64)
        zm = zm.mean(axis=(1, 2)) if zm.ndim == 3 else zm
        self.zm_root = zm; self.zagl_root = zm - float(np.mean(h)); self.syn_el = 0.0; self.syn_n = 0
        self.nudge = (cp.asarray(np.interp(zm, snd["z"], snd["u"]), dtype=cp.float32),
                      cp.asarray(np.interp(zm, snd["z"], snd["v"]), dtype=cp.float32), dt / max(self.args.nudge_tau, 1.0))
        self.status("running", mode=self.mode, speed=m["speed"], dx_inner=dx / RATIO, terrain=tinfo,
                    carried=bool(carried), fresh=self.new_weather)
        self.new_weather = False

        def history(mdl, node, ticks):
            consume_history_reflectivity(node, ticks)

        self.running = True
        try:
            execute_experiment(model, history_handler=history, progress_callback=self._progress,
                               relocation_runner=runner, validate_state=True)
        finally:
            self.model_total += self.elapsed; self.lasted = self.elapsed; self.running = False

    def _root_state(self, cfg, h, snd, plain=False):
        """plain (fresh start, nothing carried): one horizontally uniform airmass without any random perturbation;
        clouds, biome contrasts and moist bands then grow from terrain, surface fluxes and the inflow instead of being
        imposed at t = 0."""
        import cupy as cp
        from gpuwm.core.grid import make_vertical_coord, make_base_state
        from gpuwm.core.state import init_theta_perturbation, _rebalance_hydrostatic_terrain, DTYPE
        from gpuwm.core import constants as c
        coord = make_vertical_coord(cfg.nz, hybrid_opt=cfg.hybrid_opt, etac=cfg.etac)
        base = make_base_state(coord, lambda z: np.interp(z, snd["z"], snd["theta"]), snd["p_surf"], cfg.ztop,
                               terrain_z=h)
        # frozen copy: the nest rebuilds its base from the same sounding on its own terrain (bitwise per column)
        self.base_snd = dict(z=np.array(snd["z"], np.float64), theta=np.array(snd["theta"], np.float64),
                             p_surf=float(snd["p_surf"]), ztop=float(cfg.ztop), nz=cfg.nz, hybrid_opt=cfg.hybrid_opt,
                             etac=cfg.etac)
        def pert(x, z):
            hag = z - h[None]
            if plain:
                return np.zeros_like(z)
            a = snd["anom"][None]
            up = np.maximum(hag - 500.0, 0.0)
            fade = np.where(a > 0, np.clip(1.0 - up * 3e-3 / np.maximum(a, 1e-6), 0.0, 1.0), np.exp(-up / 1500.0))
            return a * fade

        s = init_theta_perturbation(cfg, coord, base, pert, terrain_z=h)
        z = s.height_half()
        th = np.asarray(base.thb, np.float64) + s.thp.get().astype(np.float64)
        if self.bands is None or self.bands.seed != self.wseed:
            self.bands = MoistBands(self.wseed)
        g = self.geo; n_ = h.shape[0]
        Xw, Zw = np.meshgrid(g["x_west"] + (np.arange(h.shape[1]) + 0.5) * g["dx"], g["z_south"] - (np.arange(n_) + 0.5) * g["dx"])
        if plain:
            sp = dict(snd, rh_s=np.full_like(snd["rh_s"], float(np.mean(snd["rh_s"]))))
            qv = world_moisture(sp, h, z, th, np.zeros_like(z))
        else:
            qv = world_moisture(snd, h, z, th, self.bands.field(Xw, Zw, z - h[None]))
        ph = _rebalance_hydrostatic_terrain(th * (1 + c.RVOVRD * qv), base, coord)
        s.php[...] = cp.asarray(ph - base.phb, dtype=DTYPE)
        s.qv[...] = cp.asarray(qv, dtype=DTYPE)
        if cfg.use_theta_m:
            s.thp[...] = cp.asarray(th * (1 + c.RVOVRD * qv) - base.thb, dtype=DTYPE)
            s.thp0[...] = s.thp
        zm = z.mean(axis=(1, 2))
        s.u[...] = cp.asarray(np.interp(zm, snd["z"], snd["u"]), dtype=s.u.dtype)[:, None, None]
        s.v[...] = cp.asarray(np.interp(zm, snd["z"], snd["v"]), dtype=s.v.dtype)[:, None, None]
        return s

    # Relocation provider
    def _place(self, nxp):
        g = self.geo; p = self.player
        pi = (float(p["x"]) - g["x_west"]) / g["dx"]; pj = (g["z_south"] - float(p["z"])) / g["dx"]
        lo, hi = EDGE_MARGIN + nxp / 2, NP - EDGE_MARGIN - nxp / 2
        return pi, pj, lo <= pi <= hi and lo <= pj <= hi

    def _provider(self, parent_state, fp, t, refinement=None):
        if self.player is None:
            return None
        nxp = fp.run.nx / RATIO; pi, pj, inside = self._place(nxp)
        if not inside:
            return None
        ci = fp.i_parent_start - 1 + nxp / 2; cj = fp.j_parent_start - 1 + nxp / 2
        di, dj = int(round(pi - ci)), int(round(pj - cj))
        if max(abs(di), abs(dj)) < self.args.deadband:
            return None
        return (di, dj)

    # Per root step
    SKIN_CAP = 350.0

    SKIN_OVER_AIR = 60.0

    def _skin_max(self, node):
        """The hottest the ground may be, per cell (K): SKIN_CAP, and SKIN_OVER_AIR more than the lowest air."""
        import cupy as cp
        s = node.state; th = s.thp[0] + (s.thb[0] if s.thb.ndim > 1 else s.thb[0:1])
        t = th * (cp.maximum(s.p[0], 1e4) / 1e5) ** 0.2857
        return cp.clip(cp.nan_to_num(t, nan=290.0) + self.SKIN_OVER_AIR, 283.0, self.SKIN_CAP).astype(cp.float32)

    @staticmethod
    def _skin_before_check():
        """The same cap right before the model looks at its own health (before every export), which comes ahead of
        _skin_guard."""
        import cupy as cp
        from gpuwm.core.health import StateHealthValidator as V
        if getattr(V.require_healthy, "_mcw", False): return
        stock = V.require_healthy
        def require_healthy(self, *, phase=None):
            fl = getattr(getattr(getattr(self, "state", None), "physics", None), "fields", None) or {}
            for k in ("tsk", "tslb"):
                a = fl.get(k)
                if a is not None: cp.minimum(a, a.dtype.type(Session.SKIN_CAP), out=a)
            return stock(self, phase=phase)
        require_healthy._mcw = True; V.require_healthy = require_healthy

    def _skin_guard(self):
        """Noah's skin and top soil can run away on bare, dry, high ground (thin air carries little heat off): TSK
        reached 404 K on a 7 km TD peak and the model's 400 K health gate killed the run. Cap them and log where."""
        import cupy as cp
        import fastpatch
        self._skin_n = getattr(self, "_skin_n", 0) + 1
        for gid, node in self.model.nodes_by_grid_id.items():
            fl = getattr(node.state.physics, "fields", None) or {}
            tsk, tslb = fl.get("tsk"), fl.get("tslb")
            if tsk is None:
                continue
            top = self._skin_max(node)
            if self._skin_n % 5 == 0:
                over = tsk - top; at = over.argmax()
                seen_by = lambda h, gid=gid, node=node: self._skin_log(gid, node, h)
                fastpatch.late(cp.stack([over.ravel()[at], tsk.ravel()[at], top.ravel()[at], at.astype(cp.float32)]), seen_by)
            cp.minimum(tsk, top, out=tsk)
            if tslb is not None:
                cp.minimum(tslb, tslb.dtype.type(self.SKIN_CAP), out=tslb)

    def _skin_log(self, gid, node, h):
        """Log a capped cell (arrives a step or two later; the other fields are read then)."""
        if not h[0] > 0 or self.model is None:
            return
        fl = getattr(node.state.physics, "fields", None) or {}; nx = fl["tsk"].shape[1]; j, i = divmod(int(h[3]), nx)
        seen = getattr(self, "_skin_seen", set())
        if (gid, j // 8, i // 8) in seen or len(seen) >= 40:
            return
        seen.add((gid, j // 8, i // 8)); self._skin_seen = seen
        of = node.state.physics.output_fields()
        pt = lambda n: round(float(of[n][j, i]), 1) if of.get(n) is not None else None
        f = lambda n: (round(float(fl[n][j, i]), 3) if fl.get(n) is not None and fl[n].ndim == 2 else None)
        log(f"skin guard g{gid} ({j},{i}) TSK {h[1]:.1f} K capped at {h[2]:.0f}: glw {f('glw')} rain {f('rainbl')} chs {f('chs')} ust {f('ust')} hgt {f('ht')} ivg {f('ivgtyp')} "
            f"isl {f('isltyp')} veg {f('vegfra')} snow {f('snow')} hfx {pt('HFX')} lh {pt('LH')} grd {pt('GRDFLX')} "
            f"u10 {pt('U10')} v10 {pt('V10')} psfc {pt('PSFC')} swdown {pt('SWDOWN')} t2 {pt('T2')}")

    def _step_alone(self, dt):
        """What a step costs without the game in the way: the 5th percentile of the last 300 steps, x1.15. New runner:
        starts over."""
        h = getattr(self, "_step_h", None)
        if h is None or self._step_of is not self.runner:
            h = self._step_h = collections.deque(maxlen=300); self._step_of = self.runner
        h.append(dt)
        return float("inf") if len(h) < 20 else 1.15 * sorted(h)[len(h) // 20]

    def _card_time(self):
        """Seconds the card worked on the step before this one. Python runs ahead of the card, so its own clock does not tell;
        this also keeps it from running ahead by more than one step."""
        import cupy as cp
        if self._marks_of is not self.runner:
            self._marks = []; self._marks_of = self.runner; self._begun = None
        if self._begun is not None:
            end = cp.cuda.Event(block=True); end.record(); self._marks.append((self._begun, end))
        if len(self._marks) < 2:
            return 0.0
        a, b = self._marks.pop(0); b.synchronize()
        return cp.cuda.get_elapsed_time(a, b) / 1e3

    _marks_of = None

    def _progress(self, model_elapsed_seconds=0.0, outer_step=0, **_):
        import cupy as cp
        card = self._card_time()
        t_in = time.perf_counter()
        prof = self.prof
        prof["step"] += t_in - prof["out"]
        self.elapsed = float(model_elapsed_seconds)
        if self.runner.moves_executed != self.moved:
            self.moved = self.runner.moves_executed
            gc.collect(); cp.get_default_memory_pool().free_all_blocks()
            prof["moves"] += 1
        prof["gc"] += time.perf_counter() - t_in
        if t_in - prof["t0"] >= 30.0:
            span = t_in - prof["t0"]; free, tot = card_memory()
            log("prof", {k: round(prof[k] / span, 3) for k in ("step", "export", "gc", "sleep")},
                dict(moves=prof["moves"], rate=round((self.elapsed - prof["m0"]) / span, 1),
                     vram_used_gb=round((tot - free) / 2**30, 1), pool_gb=round(cp.get_default_memory_pool().total_bytes() / 2**30, 1),
                     live_gb=round(cp.get_default_memory_pool().used_bytes() / 2**30, 1)))
            prof.update(t0=t_in, m0=self.elapsed, step=0.0, export=0.0, gc=0.0, sleep=0.0, moves=0)
        if self.closed:
            raise Closed()
        if self.elapsed > 0 and t_in > self._next_look:
            self._next_look = t_in + 5.0
            try: self._prepare_next()
            except Exception: traceback.print_exc(); self._next_look = float("inf")
        if self.fill is not None and self.elapsed > 0: self._fill_terrain(t_in)
        if self.player is not None and not self.rebuild_reason:
            pi, pj, inside = self._place(NC / RATIO)
            if not inside:
                self.rebuild_reason = (f"player near root edge ({pi:.0f},{pj:.0f})", True)
        if self.rebuild_reason:
            (r, keep), self.rebuild_reason = self.rebuild_reason, None
            raise Rebuild(r, carry=keep)
        if self.mode_request:
            raise Rebuild(f"mode -> {self.mode_request}", carry=True)
        self._keep_up(t_in)
        if t_in - self.kept_t > self.KEEP_S and self.elapsed > 0 and (self.keeper is None or not self.keeper.is_alive()):
            self._save_world(wait=False)
            cp.get_default_memory_pool().free_all_blocks()
            if self.syn is not None:
                self.syn.save()
        while not self.probe_q.empty():
            self._answer_probe(self.probe_q.get_nowait())
        while not self.bubble_q.empty():
            self._warm_bubble(self.bubble_q.get_nowait())
        if self.precip_reset:
            self.precip_reset = False; self._forget_rain()
        self._step_check(t_in)
        self._synoptic()
        self._nudge()
        self._skin_guard()
        if getattr(self, "edges", None) is not None:
            self._edge_flux_fix(self.edges.W)
        speed = MODES[self.mode]["speed"]
        now = time.perf_counter()
        target = self.wall_anchor + (self.elapsed - self.model_anchor) / speed
        if now > target + 5.0:
            self.wall_anchor, self.model_anchor = now, self.elapsed
        self.rt_hist.append((now, self.elapsed))
        t_ex = 0.0; own = min(card, 2.0, self._step_alone(card)) if card else 0.0
        while True:
            now = time.perf_counter()
            if now - self.last_time >= 0.5:
                self._send_time(); self.last_time = now
            # (one frame at a time: the next starts when the last has been sent)
            if now - self.last_export >= self.args.export_s and not (self.exporter is not None and self.exporter.is_alive()):
                if _TEST_EXPORT_DELAY:
                    time.sleep(_TEST_EXPORT_DELAY)
                self._export(); self.last_export = now; q = time.perf_counter() - now
                prof["export"] += q; t_ex += q
            duty = min(max(self.args.gpu_duty, 0.1), 1.0)
            rest = min(own / duty, 5.0) - (time.perf_counter() - prof["out"]) if duty < 1.0 else 0.0
            rem = max(target - time.perf_counter(), rest)
            if rem <= 0 or self.closed or self.rebuild_reason or self.mode_request:
                break
            t_s = time.perf_counter(); time.sleep(min(0.05, rem)); prof["sleep"] += time.perf_counter() - t_s
        prof["out"] = time.perf_counter()
        self._begun = cp.cuda.Event(block=True); self._begun.record()

    def _edge_flux_fix(self, W):
        import cupy as cp
        st = self.model.nodes_by_grid_id[1].state
        mu = st.total_mu(); ny, nx = mu.shape; d = W + 1
        c1 = st.c1h[:, None]; c2 = st.c2h[:, None]; dn = cp.abs(st.dnw)[:, None]
        mw = 0.5 * (mu[d:ny - d, d - 1] + mu[d:ny - d, d]); me = 0.5 * (mu[d:ny - d, nx - d - 1] + mu[d:ny - d, nx - d])
        ms = 0.5 * (mu[d - 1, d:nx - d] + mu[d, d:nx - d]); mn = 0.5 * (mu[ny - d - 1, d:nx - d] + mu[ny - d, d:nx - d])
        gw, ge, gs, gn = ((c1 * m[None] + c2) * dn for m in (mw, me, ms, mn))
        F = ((gw * st.u[:, d:ny - d, d]).sum(1) - (ge * st.u[:, d:ny - d, nx - d]).sum(1)
             + (gs * st.v[:, d, d:nx - d]).sum(1) - (gn * st.v[:, ny - d, d:nx - d]).sum(1))
        P = gw.sum(1) + ge.sum(1) + gs.sum(1) + gn.sum(1)
        dd = (-F / P).astype(st.u.dtype)[:, None]                                              # inward m/s per level
        R = FLUX_TAPER
        if R < 0:
            return
        n = min(d + R, min(nx, ny) // 2 - 1)
        w = np.array([0.0] + [1.0 if r <= d else 0.5 + 0.5 * np.cos(np.pi * (r - d) / (R + 1)) for r in range(1, n + 1)])
        ring_inflow(st.u, dd[:, 0], cp.asarray(w, dtype=st.u.dtype), 0); ring_inflow(st.v, dd[:, 0], cp.asarray(w, dtype=st.v.dtype), 1)

    def _synoptic(self):
        if getattr(self, "edges", None) is not None:
            st1 = self.model.nodes_by_grid_id[1].state
            if self.edges.due(st1):
                try:
                    self._edge_attach(st1)
                except Exception as e:
                    log(f"edge refresh failed: {e!r}")
                    self.edges.next = float(st1.elapsed_seconds) + 60.0
        if self.syn is None or not self.syn.ready.is_set():
            return
        import cupy as cp
        dtm = self.elapsed - self.syn_el; self.syn_el = self.elapsed
        stepped = self.syn.advance(dtm) if dtm > 0 else False
        if stepped or self.syn_s is None:
            px, pz = float(self.player["x"]), float(self.player["z"])
            self.syn.player_at(px, pz)
            self.syn_s = s = self.syn.sample(px, pz)
            u, v = wind_profile(s, self.zm_root, self.zagl_root)
            self.nudge = (cp.asarray(u, dtype=cp.float32), cp.asarray(v, dtype=cp.float32), self.nudge[2])
            S = self.args.wind_support * support(s); self.support = S
            self.push = None if S <= 0 else cp.asarray(S * support_depth(self.zagl_root) * max(1.0 / TAU_LOW - 1.0 / max(self.args.nudge_tau, 1.0), 0.0), dtype=cp.float32)
            if self.forcing is None:
                self.forcing = LocalForcing(self.syn, self.snd_base, log=log); self.syn_acc = 0.0
                ff = self.args.front_forcing
                self.fronts = FrontForcing(self.syn, log=log) if ff in ("on", "auto") else None
                log("synoptic coupling on")
            V = float(np.hypot(s["u2"], s["v2"])); L = NP * self.geo["dx"]
            self.forcing.up = None if S <= 0 else (S, float(self.syn.sample(px - s["u2"] / max(V, 1.0) * L / 2, pz + s["v2"] / max(V, 1.0) * L / 2)["moist"]), L / max(V, 5.0))
            if self.syn.use_land: self.forcing.inland = float(self.syn.land.at(self.syn.land.inner, px, -pz))
        if dtm > 0:
            self.syn_acc += dtm; self.syn_n += 1
            if self.syn_n % self.forcing.every == 0:
                # open edges bring the outer horizontal advection in through the edge tables
                self.forcing.edges_open = self.edges is not None
                self.forcing.apply(self.model.nodes_by_grid_id, self.syn_s, self.syn_acc)
                self._fronts(self.syn_acc); self.syn_acc = 0.0

    def _edge_attach(self, st):
        ef = self.edges
        if ef.drv is None and self.syn is not None and self.syn.ready.is_set():
            ef.drv = self.syn
        if self.player is not None:
            centre = (float(self.player["x"]), float(self.player["z"]))
        else:
            g = self.geo; centre = (g["x_west"] + NP * g["dx"] / 2, g["z_south"] - NP * g["dx"] / 2)
        if ef.drv is None:
            from gpuwm.ingest.lateral_bc import (LateralBoundaries, attach_lateral_boundaries,
                                                 build_lateral_interval_from_sides)
            now = float(st.elapsed_seconds); h = ef._held(st)
            iv = build_lateral_interval_from_sides(h, h, start_seconds=now, end_seconds=now + ef.hold)
            try:
                attach_lateral_boundaries(st, LateralBoundaries((iv,), ef.W, int(ef.cfg.spec_zone), int(ef.cfg.relax_zone)))
            finally:
                st.elapsed_seconds = now
            ef.next = now + ef.every; ef.last = dict(held=True)
        else:
            def anchor(zm, za):
                s = self.syn_s or self.syn.sample(*centre); pr = self.syn.profiles(s, zm, za)
                land = float(self.syn.land.at(self.syn.land.inner, centre[0], -centre[1])) if self.syn.use_land else 0.0
                return air_target(self.snd_base, pr, zm, land), pr["u"], pr["v"]
            ef.anchor = anchor
            ef.attach(st, self.geo, centre)
        if self.edge_n % 6 == 0:
            log(f"edges {ef.last}")
        self.edge_n += 1

    def _fronts(self, dt):
        """Outer cold/warm fronts crossing the domain: sharpen the local theta step along them (FrontForcing)."""
        ff = getattr(self, "fronts", None)
        if ff is None or self.player is None:
            return
        try:
            dx = self.geo["dx"]
            if getattr(self, "_front_seam", None) is None:
                self._front_seam = edge_weight(NP, 10, 10) if self.args.open_edges else edge_weight(NP, TAPER, RAMP)
            ff.apply(self.model.nodes_by_grid_id,
                     origin=lambda gid, node: (*self._origin(node, gid), dx if gid == 1 else dx / RATIO),
                     levels=self.forcing._levels, centre=(float(self.player["x"]), float(self.player["z"])),
                     dt=dt, seam=self._front_seam,
                     periodic=not self.args.open_edges)
        except Exception as e:
            log(f"front forcing failed: {e!r}"); self.fronts = None

    def _z500(self, places=None):
        """Height (m) of the 500 hPa surface in the world's own mean profile."""
        b = getattr(self, "snd_base", None) if places is None else places.base
        if b is None:
            return 5600.0
        p = float(b["p_surf"]) * np.asarray(b["exner"]) ** 3.5
        return float(np.interp(-np.log(5e4), -np.log(p), b["z"]))

    def _row0(self, pz):
        return 0.0 if self.syn.use_land else pz

    def _sea_pressure(self, X, Z, pz):
        """Outer sea-level pressure less 1013.25 (hPa) with the heat lows of dry land and the highs of cold land; for
        the charts and the domain's own map."""
        syn = self.syn; p = syn.chart_pressure(X, Z, self._row0(pz)) / 100.0
        if syn.use_land:
            g, day = syn.land, syn.date()
            p = p - 0.35 * np.clip(g.heat(X, -Z, day) - g.season(X, -Z, day, sea=True), -12, 12)
        return p

    def _places(self):
        """Every place's own climate (place.py), in worlds whose terrain follows the continents; None elsewhere."""
        syn = self.syn; tag = str(self.hello.get("continent") or "").split("_")
        if not (syn.use_land and syn.terrain_land) or len(tag) < 2: return None
        try:
            t_s = (syn.date() - datetime(2000, 1, 1)).total_seconds() // 3600 * 3600.0
            key = (id(syn), self.wseed, t_s, tuple(sorted(env.now.items())))
            with self._place_lock:
                if getattr(self, "_place_key", None) != key:
                    import place
                    self._climates = place.Places(syn.land, float(tag[1]), self.wseed, t_s, ZTOP); self._place_key = key
                return self._climates
        except Exception as e:
            log(f"climate of the places failed: {e!r}"); return None
    _place_lock = threading.Lock()

    def _zones(self, terr, climate):
        """Climate zones (koppen.py) of the domain's ground, in worlds whose terrain follows the continents; None
        elsewhere."""
        syn = self.syn
        if climate is None or syn is None or not (syn.use_land and syn.terrain_land): return None
        try:
            import koppen
            return koppen.local(syn.land, syn.lat, terr[0], terr[1], climate[0], climate[1], climate[2])
        except Exception as e:
            log(f"climate zones failed: {e!r}"); return None

    def _chart_fields(self, X, Z, px, pz):
        """Pressure, 500 hPa flow and the local products (synmaps) of the outer model at world points."""
        syn = self.syn; pl = self._places(); z5 = self._z500(pl); up = pl.cp.SynopticDriver.upper if pl else type(syn).upper
        dz5, u5, v5 = up(syn, X, Z, self._row0(pz), z5)
        f = dict(mslp=1013.25 + self._sea_pressure(X, Z, pz), z500=z5 + dz5, wx500=u5, wz500=-v5)
        gx, gy = float(X[0, 1] - X[0, 0]), float(Z[1, 0] - Z[0, 0])
        f["vort5"] = 1e5 * (np.gradient(np.asarray(v5, float), gx, axis=1) + np.gradient(np.asarray(u5, float), gy, axis=0))
        b = getattr(self, "snd_base", None)
        if b is not None:
            import synmaps
            smp = syn.sample_grid(X, Z); heat = None; sun = 0.0
            if syn.use_land:
                lnd = syn.land; day = syn.date(); heat = lnd.heat(X, -Z, day) - float(lnd.heat(px, -pz, day)); sun = float(lnd.sun(px, -pz, day))
                f["land"] = lnd.at(lnd.elev, X, -Z); f["dryline"] = syn.dryline(X, Z, smp)
            if pl is not None:
                import koppen; f["koppen"] = koppen.chart(syn.land, syn.lat, X, -Z, f["land"])
                smp["moist"] = smp["moist"] + 0.8 * lnd.at(lnd.dry, X, -Z)      # dry ground is in the place's own humidity already
                f.update(pl.sm.derive(syn, b, smp, 0.0, lnd.sun(X, -Z, day), 0.0, lnd.at(lnd.inner, X, -Z), np.maximum(f["land"], 0.0), pl.at(X, -Z, day, syn.eml_at(X, Z))))
            else:
                if syn.use_land: smp["moist"] = smp["moist"] - syn.at_player
                f.update(synmaps.derive(syn, b, smp, syn.north_south(Z, pz), heat, sun, lnd.at(lnd.inner, X, -Z) if syn.use_land else 0.0,
                                        np.maximum(f["land"], 0.0) if syn.terrain_land and syn.use_land else 0.0))
        return {k: np.asarray(v).astype(np.float32) for k, v in f.items()}

    def _synoptic_chart(self, n=128, span=3.2e6):
        """Outer-model sea-level pressure (hPa), 500 hPa height (m) and 500 hPa wind (m/s, +x east, +z south) on a
        wide grid centred on the player (grid id 0), plus the local products derived from it (synmaps). Redrawn per
        outer step."""
        if self.syn is None or not self.syn.ready.is_set() or self.player is None:
            return None
        px, pz = float(self.player["x"]), float(self.player["z"])
        key = (id(self.syn), self.syn.model.t, self.builds, round(px / 20e3), round(pz / 20e3))
        if getattr(self, "_chart_key", None) != key:
            d = span / n; c = (np.arange(n) + 0.5) * d - span / 2; X, Z = np.meshgrid(px + c, pz + c)
            self._chart = (dict(grid=0, n=n, dx=d, x0=px - span / 2, z0=pz - span / 2), self._chart_fields(X, Z, px, pz))
            self._chart_key = key
        return self._chart

    def _world_chart(self, n=160):
        """The same maps for the whole synoptic world (grid id 9), centred on the continent. Drawn on a thread, once
        per outer step, and sent once: the mod keeps it."""
        if "world" not in (self.hello.get("caps") or ()) or self.syn is None or not self.syn.ready.is_set() or self.player is None or getattr(self, "snd_base", None) is None:
            return None
        L = self.syn.L; px, pz = float(self.player["x"]), float(self.player["z"]); key = (id(self.syn), self.syn.model.t, self.builds, round(px / L), round(pz / L))
        out, self._world_out = getattr(self, "_world_out", None), None
        if getattr(self, "_world_key", None) != key and not getattr(self, "_world_busy", False):
            self._world_busy, self._world_key = True, key
            def draw():
                try:
                    d = L / n; c = (np.arange(n) + 0.5) * d - L / 2; x0, z0 = round(px / L) * L, round(pz / L) * L
                    self._world_out = (dict(grid=9, n=n, dx=d, x0=x0 - L / 2, z0=z0 - L / 2), self._chart_fields(*np.meshgrid(x0 + c, z0 + c), px, pz))
                except Exception as e:
                    log(f"world map failed: {e!r}")
                finally:
                    self._world_busy = False
            threading.Thread(target=draw, daemon=True, name="world map").start()
        return out

    exporter = None

    push = None
    support = 0.0

    hurry = False; dt_now = 0.0; _cr_t = 0.0

    def _step_check(self, now):
        """The wind over the ridges can outgrow the time step chosen at the build: go on with a shorter one before the
        model breaks (that cost the whole weather: fresh air, a jump of 15 K)."""
        if now - self._cr_t < 10.0 or self.elapsed <= 0 or self.dt_now <= self.dts[-1]:
            return
        self._cr_t = now
        st = self.model.nodes_by_grid_id[1].state
        phb = st.phb if st.phb.ndim == 3 else st.phb[:, None, None]
        zw = (phb + st.php) / G; cr = air_cr(st.u, st.v, st.w, 0.5 * (zw[1:] + zw[:-1]), self.geo["dx"]) * self.dt_now
        if cr > CR_RUN:
            self.hurry = True
            raise Rebuild(f"the wind crosses {cr:.2f} cells per step: on with a shorter step", carry=True)

    def _nudge(self):
        """Large-scale forcing stand-in: relax the root's domain-mean wind per level to the world profile. Only the
        mean moves, so storms, gusts and terrain flow keep their own structure."""
        if self.args.nudge_tau <= 0:
            return
        st = self.model.nodes_by_grid_id[1].state
        ut, vt, f = self.nudge
        st.u += ((ut - st.u[:, :, :-1].mean(axis=(1, 2))) * f).astype(st.u.dtype)[:, None, None]
        st.v += ((vt - st.v[:, :-1, :].mean(axis=(1, 2))) * f).astype(st.v.dtype)[:, None, None]
        if self.push is not None:
            g = self.push * float(self.model.nodes_by_grid_id[1].cfg.run.dt)
            du = (ut - st.u[:, :, :-1].mean(axis=(1, 2))) * g; dv = (vt - st.v[:, :-1, :].mean(axis=(1, 2))) * g
            for node in self.model.nodes_by_grid_id.values():
                q = node.state; q.u += du.astype(q.u.dtype)[:, None, None]; q.v += dv.astype(q.v.dtype)[:, None, None]

    def _rt_factor(self):
        h = [x for x in self.rt_hist[-200:]]
        if len(h) < 2 or h[-1][0] - h[0][0] < 1e-3:
            return None
        return (h[-1][1] - h[0][1]) / (h[-1][0] - h[0][0])

    def _send_time(self):
        now = self.start_dt + timedelta(seconds=self.elapsed)
        sod = now.hour * 3600 + now.minute * 60 + now.second + now.microsecond * 1e-6
        ticks = (sod / 86400.0 * 24000.0 + 18000.0) % 24000.0
        day = (now.date() - datetime(2000, 1, 1).date()).days
        rt = self._rt_factor()
        self.conn.send_json(TIME, dict(ticks=ticks, day=day, iso=now.isoformat(timespec="seconds"),
                                       speed=MODES[self.mode]["speed"], achieved=None if rt is None else round(rt, 2)))

    def _map_terrain(self, head, arr, x0, z0, dx):
        """Unsmoothed ground (m above sea, water as negative depth) at the sampling of the terrain request, rows
        increasing z like every exported field."""
        n = int(head["n"]) * int(head["sub"])
        g = arr["ground"].astype(np.float32); s = arr["surface"].astype(np.float32)
        k, sea = (1.0, 0.0) if head.get("unit") == "m" else (self.K, self.sea_y)
        h = np.where(s > g, -np.maximum((s - g) * k, 1.0), np.maximum((g - sea) * k, 0.6)).astype(np.float32)
        meta = dict(n=n, dx=dx / int(head["sub"]), x0=x0, z0=z0)
        b = arr.get("biome")
        if b is not None and b.shape == h.shape and int(b.max()) < min(len(head["biomes"]), 255):
            meta["biomes"] = [q["name"] for q in head["biomes"]]
            return meta, h, b.astype(np.uint8)
        return meta, h, None

    _po = {}

    def _export(self):
        t0 = time.perf_counter(); late = Later(); parts = []; charts = []
        for gid in (1, 2):
            node = self.model.nodes_by_grid_id.get(gid)
            if node is not None:
                parts.append((gid, self._node_fields(node, gid, late)))
        for no, c in ((0, self._synoptic_chart()), (9, self._world_chart())):
            if c is not None:
                charts.append((no, c))
        col = self._column(late); late.seal()
        climate = getattr(self, "terr_climate", None); terr, self.terr = getattr(self, "terr", None), None
        head = dict(t=self.model_total + self.elapsed, sea_y=self.sea_y, k=self.K); t1 = time.perf_counter()

        def finish():
            try:
                late.wait(); t2 = time.perf_counter(); heads = []; arrays = []
                for gid, f in parts:
                    f, h = f()
                    if gid == 1:
                        self.last_root = f
                    heads.append(h); arrays.extend((f"{gid}:{k}", v) for k, v in f.items())
                for no, (h, f) in charts:
                    heads.append(h); arrays.extend((f"{no}:{k}", v) for k, v in f.items())
                head["domains"] = heads; c = col()
                if c:
                    head["column"] = c; self.last_col = c
                if terr is not None:
                    head["terr"] = terr[0]; arrays.append(("terr:h", terr[1]))
                    if terr[2] is not None:
                        arrays.append(("terr:b", terr[2]))
                    zones = self._zones(terr, climate)
                    if zones is not None: arrays.append(("terr:k", zones))
                if not self.closed:
                    self.conn.send_binary(FIELDS, head, arrays)
                t3 = time.perf_counter()
                if t1 - t0 > 0.5 or t3 - t0 > 4.0:
                    log(f"slow export: model held {t1 - t0:.2f} s, GPU {t2 - t1:.2f}, host {t3 - t2:.2f} | {sum(v.nbytes for _, v in arrays) / 1e6:.1f} MB")
            except (OSError, ConnectionError):
                self.closed = True
            except Exception:
                traceback.print_exc(); log("export failed")
        self.exporter = threading.Thread(target=finish, daemon=True, name="export"); self.exporter.start()
        if self.args.diag_s and time.time() - getattr(self, "_diag_t", 0) > self.args.diag_s:
            self._diag_t = time.time(); self._diag(getattr(self, "last_col", None))

    def _diag(self, col):
        """One log line: model hour, root mean wind (lowest level and ~1.5 km), max |w|, max rain, column T."""
        import cupy as cp
        try:
            st = self.model.nodes_by_grid_id[1].state
            k = min(st.u.shape[0] - 1, 15)
            um = lambda kk: (float(st.u[kk, :, :-1].mean()), float(st.v[kk, :-1, :].mean()))
            u0, v0 = um(0); u1, v1 = um(k)
            wmax = float(cp.abs(st.w).max()) if hasattr(st, "w") else float("nan")
            msg = (f"diag h={self.elapsed / 3600:.2f} mean wind k0 ({u0:+.1f},{v0:+.1f}) k{k} ({u1:+.1f},{v1:+.1f}) "
                   f"target k{k} ({float(self.nudge[0][k]):+.1f},{float(self.nudge[1][k]):+.1f}) support {self.support:.2f} |w|max {wmax:.1f}")
            for gid in (1, 2):
                node = self.model.nodes_by_grid_id.get(gid)
                if node is not None:
                    th = node.state.thb + node.state.thp
                    msg += f" | g{gid} theta0 {float(th[0].min()):.1f}..{float(th[0].max()):.1f}"
            try:
                th0 = (st.thb + st.thp)[0] if st.thb.ndim == 3 else st.thb[0] + st.thp[0]
                sp0 = cp.hypot(0.5 * (st.u[0, :, 1:] + st.u[0, :, :-1]), 0.5 * (st.v[0, 1:, :] + st.v[0, :-1, :]))
                n = th0.shape[0]; R = slice(0, TAPER); I = slice(TAPER, TAPER + 6); Ir = slice(n - TAPER - 6, n - TAPER)
                parts = []
                for nm, sl in (("S", (I, slice(None))), ("N", (Ir, slice(None))), ("W", (slice(None), I)), ("E", (slice(None), Ir))):
                    parts.append(f"{nm} {float(th0[sl].mean()):.1f}K {float(sp0[sl].mean()):.1f}m/s")
                ring = cp.ones(th0.shape, bool); ring[TAPER:n - TAPER, TAPER:n - TAPER] = False
                inner = slice(n // 4, 3 * n // 4)
                msg += (f" | seam {', '.join(parts)}; ring {float(th0[ring].mean()):.1f}K {float(sp0[ring].mean()):.1f}m/s"
                        f"; centre {float(th0[inner, inner].mean()):.1f}K {float(sp0[inner, inner].mean()):.1f}m/s")
            except Exception as e:
                msg += f" | seam ? {e!r}"
            if col:
                msg += f" | col T {col['t'][0]:.1f} @y{col['y'][0]:.0f}, {col['t'][min(10, len(col['t'])-1)]:.1f} @y{col['y'][min(10, len(col['y'])-1)]:.0f}"
            if self.syn_s is not None and self.forcing is not None:
                s = self.syn_s; fl = getattr(self.forcing, "last", {})
                msg += (f" | syn day {self.syn.model.t / 86400:.2f} ps {1013.25 + s['ps'] / 100:.1f} theta' {s['theta']:+.1f}K "
                        f"w {s['w'] * 100:+.1f}cm/s dth {fl.get('dth_h', 0):.2f}K/h dq {fl.get('dq_h', 0):.3f}g/kg/h "
                        f"theta err {fl.get('thm_err', 0):+.2f}K")
                fs = getattr(getattr(self, "fronts", None), "last", None) or {}
                if fs.get("near") is not None:
                    msg += (f" | front {fs['near']:.0f}km dT {fs.get('dT', 0):.1f}K err {fs.get('err', 0):.2f}K "
                            f"dth {fs.get('dth_max', 0):.2f}K/h dun {fs.get('dun', 0):.1f}m/s/h")
            try:
                zm, za = self.forcing._levels(st) if self.forcing is not None else (None, None)
                if zm is not None:
                    from gpuwm.core import constants as cc
                    qm = cp.asnumpy(st.qv.mean(axis=(1, 2))).astype(np.float64)
                    thb = st.thb if st.thb.ndim == 3 else st.thb[:, None, None]
                    thm = cp.asnumpy((thb + st.thp).mean(axis=(1, 2))).astype(np.float64)
                    if getattr(st, "use_theta_m", False):
                        thm = thm / (1 + cc.RVOVRD * qm)
                    cum = getattr(self.forcing, "cum_dth", None)
                    parts = []
                    for a, b in ((0, 1000), (1000, 3000), (3000, 6000), (6000, 10000)):
                        m = (za >= a) & (za < b)
                        if m.any():
                            c_ = f"{float(np.mean(cum[m])):+.2f}" if cum is not None and np.shape(cum) == np.shape(za) else "?"
                            parts.append(f"{a // 1000}-{b // 1000}km th {thm[m].mean():.2f} qv {qm[m].mean() * 1e3:.2f} app {c_}")
                    rain = float(st.physics.output_fields()["RAINNC"].mean())
                    try:
                        Wb = TAPER; mu2 = st.total_mu(); ny_, nx_ = mu2.shape; dxx = self.geo["dx"]
                        uu = st.u[:, Wb:ny_ - Wb, :]; vv = st.v[:, :, Wb:nx_ - Wb]
                        fin = (uu[:, :, Wb] * mu2[Wb:ny_ - Wb, Wb]).sum(axis=1) - (uu[:, :, nx_ - Wb] * mu2[Wb:ny_ - Wb, nx_ - Wb - 1]).sum(axis=1) \
                            + (vv[:, Wb, :] * mu2[Wb, Wb:nx_ - Wb]).sum(axis=1) - (vv[:, ny_ - Wb, :] * mu2[ny_ - Wb - 1, Wb:nx_ - Wb]).sum(axis=1)
                        conv = cp.asnumpy(fin / (float(mu2[Wb:ny_ - Wb, Wb:nx_ - Wb].mean()) * (nx_ - 2 * Wb) * dxx)) * 1e6
                        cparts = [f"{a // 1000}-{b // 1000}:{conv[(za >= a) & (za < b)].mean():+.1f}" for a, b in
                                  ((0, 500), (500, 1500), (1500, 3000), (3000, 6000), (6000, 10000), (10000, 20000))]
                        msg += " | conv " + " ".join(cparts)
                    except Exception as e:
                        msg += f" | conv ? {e!r}"
                    nn = st.mup.shape[-1]; inn = slice(nn // 4, 3 * nn // 4)
                    k3 = int(np.argmin(np.abs(za - 3000.0)))
                    try:
                        jj_ = cp.arange(nn)[:, None]; ii_ = cp.arange(nn)[None, :]
                        dd = cp.minimum(cp.minimum(ii_, nn - 1 - ii_), cp.minimum(jj_, nn - 1 - jj_))
                        wb = []
                        for zk in (1000.0, 3000.0, 6000.0):
                            kk = int(np.argmin(np.abs(za - zk))); wk = 0.5 * (st.w[kk] + st.w[kk + 1])
                            wb.append(f"{int(zk) // 1000}km " + "/".join(f"{float(wk[(dd >= a) & (dd < b)].mean()) * 100:+.1f}"
                                      for a, b in ((0, 5), (5, 10), (10, 16), (16, 32), (32, 9999))))
                        msg += " | wbin " + " ".join(wb) + f" dx {self.geo['dx']}"
                    except Exception as e:
                        msg += f" | wbin ? {e!r}"
                    msg += (" | budget " + "; ".join(parts) + f"; rain {rain:.2f}mm; mup {float(st.mup.mean()):+.1f}Pa"
                            f" (centre {float(st.mup[inn, inn].mean()):+.1f}) w3km {float(st.w[k3].mean()) * 100:+.2f}cm/s"
                            f" (centre {float(st.w[k3][inn, inn].mean()) * 100:+.2f})")
            except Exception as e:
                msg += f" | budget ? {e!r}"
            log(msg)
            if self.args.metrics:
                self._metrics(st, wmax)
        except Exception as e:
            log(f"diag failed: {e!r}")

    def _metrics(self, st, wmax):
        import cupy as cp
        from gpuwm.core import constants as c
        f = getattr(self, "last_root", None)
        if f is None:
            return
        cr = slice(TAPER, NP - TAPER)
        th = (st.thb + st.thp) if st.thb.ndim == 3 else (st.thb[:, None, None] + st.thp)
        if self.model.nodes_by_grid_id[1].cfg.run.use_theta_m:
            th = th / (1 + c.RVOVRD * st.qv)
        th = th[:, cr, cr]; qv = st.qv[:, cr, cr]
        sp = np.hypot(f["wx"], f["wz"]); sp = sp[np.isfinite(sp)]
        water = self.root["water"][::-1][cr, cr]
        t2 = f["t2"] - 273.15
        now = self.start_dt + timedelta(seconds=self.elapsed)
        row = dict(wall=time.strftime("%H:%M:%S"), h=round(self.elapsed / 3600, 3), clock=now.strftime("%H:%M"),
                   th_lo=round(float(th[:10].mean()), 3), th_mid=round(float(th[10:35].mean()), 3),
                   qv_lo=round(float(qv[:10].mean()) * 1e3, 4), qv_all=round(float(qv.mean()) * 1e3, 4),
                   cloud=round(float((f["cover"] > 0.5).mean()), 3), cloud_any=round(float((f["cover"] > 0.05).mean()), 3),
                   rain=round(float((f["rain"] + f["snow"] > 0.1).mean()), 4), rain_max=round(float(np.nanmax(f["rain"] + f["snow"])), 2),
                   w10_p50=round(float(np.percentile(sp, 50)), 2) if sp.size else -1,
                   w10_p99=round(float(np.percentile(sp, 99)), 2) if sp.size else -1,
                   w10_max=round(float(sp.max()), 2) if sp.size else -1, wmax=round(wmax, 2),
                   u_mean=round(float(np.nanmean(f["wx"])), 2), v_mean=round(float(np.nanmean(-f["wz"])), 2))
        if water is not None and np.isfinite(t2).any():
            land = ~water
            row.update(t2_land=round(float(np.nanmean(t2[land])), 2), t2_water=round(float(np.nanmean(t2[water])), 2),
                       t2_p05=round(float(np.nanpercentile(t2[land], 5)), 2), t2_p95=round(float(np.nanpercentile(t2[land], 95)), 2))
        new = not os.path.exists(self.args.metrics)
        if new or getattr(self, "_mkeys", None) is None:
            self._mkeys = list(row)
        with open(self.args.metrics, "a") as fh:
            if new:
                fh.write(",".join(self._mkeys) + "\n")
            fh.write(",".join(str(row.get(k, "")) for k in self._mkeys) + "\n")

    def _send_probe(self, d):
        try:
            self.conn.send_json(PROBE, d)
        except OSError:
            self.closed = True

    def _warm_bubble(self, b):
        """/arwen bubble: a warm bubble (Weisman-Klemp shape) on every grid that holds it."""
        import cupy as cp
        from gpuwm.core import constants as c
        try:
            bx, bz = float(b["x"]), float(b["z"])
            dk = float(np.clip(float(b.get("dk", 2.0)), -10.0, 10.0))
            r = float(np.clip(float(b.get("r", 10000.0)), 500.0, 60000.0))
            hc = float(np.clip(float(b.get("h", 1500.0)), 100.0, 6000.0))
            hit = []
            for gid, node in self.model.nodes_by_grid_id.items():
                st = node.state; d = node.cfg.run.dx
                nz, ny, nx = st.thp.shape
                x0, zs = self._origin(node, gid)
                xs = x0 + (cp.arange(nx) + 0.5) * d; zn = zs - (cp.arange(ny) + 0.5) * d
                dh2 = ((xs[None, :] - bx) / r) ** 2 + ((zn[:, None] - bz) / r) ** 2
                if float(dh2.min()) >= 1.0:
                    continue
                phb = st.phb if st.phb.ndim == 3 else st.phb[:, None, None]
                zw = (phb + st.php) / G
                agl = 0.5 * (zw[1:] + zw[:-1]) - zw[0:1]
                rr = cp.sqrt(dh2[None] + ((agl - hc) / hc) ** 2)
                add = cp.where(rr < 1.0, dk * cp.cos(0.5 * np.pi * cp.minimum(rr, 1.0)) ** 2, 0.0)
                if node.cfg.run.use_theta_m:
                    add = add * (1 + c.RVOVRD * st.qv)
                st.thp[...] = st.thp + add.astype(st.thp.dtype)
                hit.append(f"g{gid} {int((rr < 1.0).sum())} cells")
            log(f"warm bubble {dk:+.1f} K r {r / 1000:.1f} km centre {hc:.0f} m agl at ({bx:.0f},{bz:.0f}):",
                ", ".join(hit) if hit else "outside the simulated area")
        except Exception:
            traceback.print_exc(); log("warm bubble failed")

    def _answer_probe(self, req):
        """Vertical profile at a map point (x, z world metres) from the finest grid that holds it."""
        import cupy as cp
        from gpuwm.core import constants as c
        try:
            px, pz = float(req["x"]), float(req["z"])
            for gid in (2, 1):
                node = self.model.nodes_by_grid_id.get(gid)
                if node is None:
                    continue
                n = node.cfg.run.nx; d = node.cfg.run.dx
                x0, zs = self._origin(node, gid)
                i = int((px - x0) // d); j = int((zs - pz) // d)
                cr = TAPER if gid == 1 else 0
                if cr <= i < n - cr and cr <= j < n - cr:
                    break
            else:
                return self._send_probe(dict(id=req.get("id"), ok=False, error="outside the simulated area"))
            st = node.state; col = lambda a: cp.asnumpy(a[:, j, i]).astype(np.float64)
            thb = st.thb if st.thb.ndim == 1 else st.thb[:, j, i]
            qv = col(st.qv)
            th = np.asarray(cp.asnumpy(thb), np.float64) + col(st.thp)
            if node.cfg.run.use_theta_m:
                th = th / (1 + c.RVOVRD * qv)
            p = col(st.p)
            phb = st.phb if st.phb.ndim == 1 else st.phb[:, j, i]
            zw = (np.asarray(cp.asnumpy(phb), np.float64) + col(st.php)) / G
            z = 0.5 * (zw[1:] + zw[:-1])
            t = th * (p / 1e5) ** 0.2857
            e = np.maximum(qv * p / (0.622 + qv), 1e-3); le = np.log(e / 611.2)
            td = 243.5 * le / (17.67 - le)
            es = 611.2 * np.exp(17.67 * (t - 273.15) / (t - 29.65))
            u = 0.5 * cp.asnumpy(st.u[:, j, i] + st.u[:, j, i + 1]).astype(np.float64)
            v = 0.5 * cp.asnumpy(st.v[:, j, i] + st.v[:, j + 1, i]).astype(np.float64)
            w = 0.5 * cp.asnumpy(st.w[1:, j, i] + st.w[:-1, j, i]).astype(np.float64)
            hyd = {}
            for k in ("qc", "qr", "qi", "qs", "qg"):
                q = getattr(st, k, None)
                if q is not None:
                    hyd[k] = [round(float(x) * 1000, 4) for x in col(q)]
            of = st.physics.output_fields()
            pt = lambda name: (float(cp.asnumpy(of[name][j, i])) if of.get(name) is not None else float("nan"))
            t2, q2, ps = pt("T2"), pt("Q2"), pt("PSFC")
            tsk = pt("TSK")
            if t2 > 150 and np.isfinite(ps) and ps > 1e4:
                q2 = q2 if np.isfinite(q2) and q2 > 0 else qv[0]
                e2 = max(q2 * ps / (0.622 + q2), 1e-3); le2 = np.log(e2 / 611.2)
                es2 = 611.2 * np.exp(17.67 * (t2 - 273.15) / (t2 - 29.65))
                u10, v10 = pt("U10"), pt("V10")
                z = np.r_[zw[0] + 2.0, z]; p = np.r_[ps, p]; t = np.r_[t2, t]
                td = np.r_[243.5 * le2 / (17.67 - le2), td]; e = np.r_[e2, e]; es = np.r_[es2, es]
                u = np.r_[u10 if np.isfinite(u10) else u[0], u]; v = np.r_[v10 if np.isfinite(v10) else v[0], v]
                w = np.r_[0.0, w]
                hyd = {k: [q[0]] + q for k, q in hyd.items()}
            r = lambda a, nd=2: [round(float(x), nd) for x in a]
            out = dict(id=req.get("id"), ok=True, grid=gid, dx=d, x=px, z=pz, t=self.elapsed,
                       ground=round(float(zw[0]), 1), height=r(z, 1), p=r(p / 100, 1), temp=r(t - 273.15),
                       dew=r(np.minimum(td, t - 273.15)), rh=r(np.clip(e / es, 0, 1.2), 3), u=r(u), v=r(v), w=r(w, 3),
                       q=hyd)
            self._send_probe(out)
            log(f"probe ({px:.0f},{pz:.0f}) g{gid} ground {zw[0]:.0f} m, T2 {t2 - 273.15:.1f} TSK {tsk - 273.15:.1f} "
                f"T(k0, {z[-len(col(st.qv))] - zw[0]:.0f} m agl) {t[-len(col(st.qv))] - 273.15:.1f} C, "
                + " ".join(f"{pl}:{np.interp(np.log(pl * 100.0), np.log(p[::-1]), t[::-1]) - 273.15:.1f}"
                           for pl in (850, 700, 500, 300) if p.min() < pl * 100.0 < p.max()) + " (ref 8.6 0.9 -13.9)")
        except Exception as e:
            traceback.print_exc()
            self._send_probe(dict(id=req.get("id"), ok=False, error=f"{type(e).__name__}: {e}"[:200]))

    def _column(self, late):
        """Vertical profile above the player from the finest grid: y (blocks), T (C), wind (blocks/s ~ m/s)."""
        import cupy as cp
        from gpuwm.core import constants as c
        if self.player is None:
            return lambda: None
        px, pz = float(self.player.get("rx", self.player["x"])), float(self.player.get("rz", self.player["z"])); g = self.geo
        for gid in (2, 1):
            node = self.model.nodes_by_grid_id.get(gid)
            if node is None:
                continue
            n = node.cfg.run.nx; d = node.cfg.run.dx
            if gid == 1:
                x0, zs = g["x_west"], g["z_south"]
            else:
                x0 = g["x_west"] + (node.cfg.i_parent_start - 1) * g["dx"]
                zs = g["z_south"] - (node.cfg.j_parent_start - 1) * g["dx"]
            i = int((px - x0) // d); j = int((zs - pz) // d)
            if not (0 <= i < n and 0 <= j < n):
                continue
            st = node.state
            th = st.thb[:, j, i] + st.thp[:, j, i] if st.thb.ndim == 3 else st.thb + st.thp[:, j, i]
            if node.cfg.run.use_theta_m:
                th = th / (1 + c.RVOVRD * st.qv[:, j, i])
            t = th * (st.p[:, j, i] / 1e5) ** 0.2857 - 273.15
            zh = (0.5 * (st.phb[1:, j, i] + st.phb[:-1, j, i]) + 0.5 * (st.php[1:, j, i] + st.php[:-1, j, i])) / G
            u = 0.5 * (st.u[:, j, i] + st.u[:, j, i + 1]); v = 0.5 * (st.v[:, j, i] + st.v[:, j + 1, i])
            q = [late(a) for a in (self.sea_y + zh / self.K, t, u, -v)]; r = lambda a: [round(float(x), 2) for x in a]
            return lambda: dict(grid=gid, y=r(q[0]), t=r(q[1]), wx=r(q[2]), wz=r(q[3]))
        return lambda: None

    def _extra_fields(self, st, of, zh, dz, ready, t2, acc, dx, k15):
        """Map-only 2-D diagnostics: humidity, pressure, radar, CAPE, updraft, water, surface fluxes."""
        import cupy as cp
        from gpuwm.core import constants as c
        import fastdiag as _fd
        nan = cp.float32(cp.nan)
        thb = st.thb if st.thb.ndim == 3 else st.thb[:, None, None]
        qv = cp.maximum(st.qv.astype(cp.float32), 0)
        th = (thb + st.thp).astype(cp.float32)
        if getattr(st, "use_theta_m", False):
            th = th / (1 + c.RVOVRD * qv)
        p = st.p.astype(cp.float32)
        t = th * (p / 1e5) ** 0.2857
        tv = t * (1 + 0.608 * qv)
        rho = p / (287.0 * tv)
        es = lambda tk: 611.2 * cp.exp(17.67 * (tk - 273.15) / (tk - 29.65))
        # 2 m humidity: WRF's Q2/PSFC when present, else the lowest model level
        q2 = of.get("Q2"); ps = of.get("PSFC")
        q2 = qv[0] if q2 is None else cp.where(q2 > 0, q2, qv[0])
        ps = p[0] if ps is None else cp.where(ps > 1e4, ps, p[0])
        e2 = cp.maximum(q2 * ps / (0.622 + q2), 1e-3)
        le = cp.log(e2 / 611.2)
        tc2 = t2 - 273.15
        td2 = cp.minimum(243.5 * le / (17.67 - le), tc2)
        rh2 = cp.clip(100 * e2 / es(t2), 0, 100)
        # sea-level pressure from the lowest level (hypsometric, standard lapse to sea level)
        z0 = zh[0]
        mslp = p[0] * cp.exp(G * z0 / (287.0 * (tv[0] + 0.0065 * z0 / 2))) / 100
        # radar: simple Rayleigh Z-q relations (rain, snow, graupel), composite maximum
        z = cp.zeros_like(p)
        for name, a in (("qr", 3.6e9), ("qs", 2.3e8), ("qg", 1.1e9)):
            q = getattr(st, name, None)
            if q is not None:
                z += a * (rho * cp.maximum(q.astype(cp.float32), 0)) ** 1.75
        dbz = 10 * cp.log10(cp.maximum(z.max(axis=0), 1e-3))
        dbz = cp.where(dbz < 0, nan, dbz)
        # the same at 1 km above the ground (z interpolated between the levels around it)
        agl1 = zh - st.phb[0].astype(cp.float32)[None] / G
        k1 = cp.clip((agl1 < 1000.0).sum(axis=0), 1, agl1.shape[0] - 1)[None]
        ga, gb = cp.take_along_axis(agl1, k1 - 1, 0)[0], cp.take_along_axis(agl1, k1, 0)[0]
        fr1 = cp.clip((1000.0 - ga) / cp.maximum(gb - ga, 1.0), 0, 1)
        z1 = (1 - fr1) * cp.take_along_axis(z, k1 - 1, 0)[0] + fr1 * cp.take_along_axis(z, k1, 0)[0]
        dbz1 = 10 * cp.log10(cp.maximum(z1, 1e-3))
        dbz1 = cp.where(dbz1 < 0, nan, dbz1)
        u10, v10 = of.get("U10"), of.get("V10")
        if u10 is not None and v10 is not None:
            uc = 0.5 * (st.u[:, :, 1:] + st.u[:, :, :-1]); vc = 0.5 * (st.v[:, 1:, :] + st.v[:, :-1, :])
            zg = st.phb[0].astype(cp.float32) / G
            nk = min(zh.shape[0], 30)
            zagl = zh[:nk] - zg[None]
            sp = cp.hypot(uc[:nk], vc[:nk]).astype(cp.float32)
            th_s = cp.where(ready, t2, th[0]) * (1e5 / ps) ** 0.2857
            xl = of.get("XLAND")
            land = (xl < 1.5) if xl is not None else zg > 1.0
            gst, gidx = _fd.gust(cp.hypot(u10, v10), th_s, zagl, sp, th[:nk], land, dbz)
            gst = cp.where(ready, gst, nan); gidx = cp.where(ready, gidx, nan)
        else:
            gst = gidx = cp.full_like(p[0], nan)
        # precipitable water, mm
        pw = (qv * rho * dz).sum(axis=0)
        # vertical motion ~1.5 km above ground
        w15 = 0.5 * (st.w[k15] + st.w[k15 + 1])
        # surface-based CAPE: lowest-level parcel, dry adiabat to saturation, then pseudo-adiabat
        q0 = qv[0]; cape = _fd.surface_cape(th[0], q0, p, tv, zh)
        zs = zh - st.phb[0].astype(cp.float32)[None] / G
        us = (0.5 * (st.u[:, :, 1:] + st.u[:, :, :-1])).astype(cp.float32)
        vs = (0.5 * (st.v[:, 1:, :] + st.v[:, :-1, :])).astype(cp.float32)
        if u10 is not None and v10 is not None:
            zs = cp.concatenate([cp.minimum(10.0, 0.5 * zs[:1]), zs])
            us = cp.concatenate([cp.where(ready, u10, us[0])[None].astype(cp.float32), us])
            vs = cp.concatenate([cp.where(ready, v10, vs[0])[None].astype(cp.float32), vs])
            up = lambda a: cp.concatenate([a[:1], a])                       # the 10 m level: the lowest layer's air
            pa, tha, qa = p[:1] + rho[:1] * G * (zs[1:2] - zs[:1]), up(th), up(qv); pa = cp.concatenate([pa, p])
        else: pa, tha, qa = p, th, qv
        storm = (cp.abs(st.w).max(axis=0) > 3.0) | (cp.nan_to_num(dbz, nan=0.0) > 25.0)
        stp = _fd.stp(*_fd.surroundings((pa, tha, qa, zs, us, vs), storm, max(4, round(4800.0 / dx))))
        qcl = cp.maximum(st.qc.astype(cp.float32), 0)
        qil = getattr(st, "qi", None)
        if qil is not None:
            qcl = qcl + cp.maximum(qil.astype(cp.float32), 0)
        lwc0 = qcl[0] * rho[0] * 1000.0                                 # g m-3
        nwet = cp.cumprod(qcl > 1e-5, axis=0).sum(axis=0)
        kt = cp.maximum(nwet - 1, 0)[None]
        zcl = (cp.take_along_axis(zh, kt, 0)[0] - zh[0] + 0.5 * (dz[0] + cp.take_along_axis(dz, kt, 0)[0]))
        vis_c = cp.where(lwc0 > 1e-3, 0.027 / cp.maximum(lwc0, 1e-3) ** 0.88, 20.0)
        frh = cp.clip((rh2 - 95.0) / 5.0, 0, 1)
        vis_h = cp.where(frh > 0, cp.exp(cp.log(5.0) + (cp.log(0.3) - cp.log(5.0)) * frh), 20.0)
        vis = cp.minimum(cp.minimum(vis_c, vis_h), 20.0)
        top = cp.where(nwet > 0, zcl, cp.where(frh > 0, dz[0] * (0.3 + 0.7 * frh), 0.0))
        fogvis = cp.where(ready, vis, 20.0); fogtop = cp.where(ready | (nwet > 0), top, 0.0)
        f = lambda name: of.get(name)
        snowh = f("SNOWH"); snowh = snowh * 100 if snowh is not None else (f("SNOW") / 3.0 if f("SNOW") is not None else None)
        qg = getattr(st, "qg", None)
        if qg is not None:
            qg = cp.maximum(qg.astype(cp.float32), 0)
            k15c = cp.argmin(cp.abs(t - 258.15), axis=0)[None]
            wm = 0.5 * (st.w[1:] + st.w[:-1]).astype(cp.float32)
            f1 = 0.042 * cp.maximum(cp.take_along_axis(wm, k15c, 0)[0], 0) * cp.take_along_axis(qg, k15c, 0)[0] * 1000
            ice = qg.copy()
            for name in ("qi", "qs"):
                q = getattr(st, name, None)
                if q is not None:
                    ice += cp.maximum(q.astype(cp.float32), 0)
            f2 = 0.20 * (ice * rho * dz).sum(axis=0)
            ltg = (0.95 * f1 + 0.05 * f2) / 5.0
            ltg = cp.where((f1 > 0.02) & (ltg > 1e-3), ltg, 0.0)
            # hail at the ground: largest stone (mm) and fall rate (mm/h of water), hail.py
            import hail as _hail
            hail_d, hail_r = _hail.ground_hail(cp, wm, t, qg, rho, zh, st.phb[0].astype(cp.float32) / G)
        else:
            ltg = cp.zeros_like(pw)
            hail_d = hail_r = None
        out = dict(td2=cp.where(ready, td2, nan), rh2=cp.where(ready, rh2, nan), mslp=mslp, dbz=dbz, dbz1=dbz1,
                   pw=pw, w15=w15, cape=cp.where(ready, cape, nan), acc=acc,
                   stp=cp.where(ready, stp, nan),
                   fogvis=fogvis, fogtop=fogtop, ltg=ltg, gust=gst, gidx=gidx)
        for key, name, scale in (("tsk", "TSK", 1.0), ("pblh", "PBLH", 1.0), ("hfx", "HFX", 1.0), ("lh", "LH", 1.0)):
            v = f(name)
            if v is not None:
                out[key] = v * scale
        if "tsk" in out:
            out["tsk"] = cp.where(out["tsk"] > 150, out["tsk"] - 273.15, nan)
        if snowh is not None:
            out["snowd"] = snowh
        if hail_d is not None:
            out["hail"] = hail_d; out["hailr"] = hail_r
        try:
            fl = getattr(st.physics, "fields", None) or {}
            sm = fl["snowh"] * 100 if fl.get("snowh") is not None else (fl["snow"] / 3.0 if fl.get("snow") is not None else None)
            if sm is not None and sm.ndim == 2:
                out["snowm"] = cp.where(ready, cp.maximum(sm.astype(cp.float32), 0), nan)
        except Exception:
            traceback.print_exc()
        return out

    def _root_tot_at(self, gx0, gzs, d, ny, nx, r=None, outside=None):
        """The root's accumulated precipitation sampled (nearest cell) at the cells of a grid with this origin. r:
        another root total (default the current root's); outside: value for cells beyond it (default nearest edge)."""
        import cupy as cp
        r = getattr(self, "_root_acc", None) if r is None else r
        if r is None:
            return None
        tot, rx0, rzs, rd = r
        fi = cp.floor((gx0 + (cp.arange(nx) + 0.5) * d - rx0) / rd).astype(cp.int64)
        fj = cp.floor((rzs - (gzs - (cp.arange(ny) + 0.5) * d)) / rd).astype(cp.int64)
        ii = cp.clip(fi, 0, tot.shape[1] - 1); jj = cp.clip(fj, 0, tot.shape[0] - 1)
        out = tot[jj][:, ii]
        if outside is not None:
            inside = ((fj >= 0) & (fj < tot.shape[0]))[:, None] & ((fi >= 0) & (fi < tot.shape[1]))[None, :]
            out = cp.where(inside, out, outside)
        return out

    def _node_fields(self, node, gid, late):
        """Queues the work on the GPU and the copies (late, a Later) and returns a function that, once those have
        arrived, gives the fields and their header. Nothing here waits for the GPU: beside the game every wait costs
        one of its frames."""
        import cupy as cp
        st = node.state; of = st.physics.output_fields()
        key = id(st)
        if key not in self.zcache:
            live = {id(n.state) for n in self.model.nodes_by_grid_id.values()}
            self.zcache = {k: v for k, v in self.zcache.items() if (k[1] if isinstance(k, tuple) else k) in live}
            zw = st.phb.astype(cp.float32) / G                         # (nz+1, ny, nx)
            zc = 0.5 * (zw[1:] + zw[:-1])
            self.zcache[key] = (zc, zw[1:] - zw[:-1], int(cp.argmin(cp.abs((zc - zc[0:1]).mean(axis=(1, 2)) - 1500.0))))
        zh, dz, k15 = self.zcache[key]
        n_ = node.cfg.run.nx; d_ = node.cfg.run.dx
        if gid == 1:
            gx0, gzs = self.geo["x_west"], self.geo["z_south"]
            u15, v15 = getattr(self, "_sg_vel", None) or (float(st.u[k15].mean()), float(st.v[k15].mean()))
            t0_, ox, oy = getattr(self, "_sg_drift", (self.elapsed, 0.0, 0.0))
            dtd = min(max(self.elapsed - t0_, 0.0), 600.0)
            self._sg_drift = (self.elapsed, ox + u15 * dtd, oy + v15 * dtd)
        else:
            gx0 = self.geo["x_west"] + (node.cfg.i_parent_start - 1) * self.geo["dx"]
            gzs = self.geo["z_south"] - (node.cfg.j_parent_start - 1) * self.geo["dx"]
        _, ox, oy = getattr(self, "_sg_drift", (0.0, 0.0, 0.0))
        cx = gx0 + (cp.arange(n_, dtype=cp.float32) + 0.5) * d_ - ox             # east, m (minus drift)
        cy = -(gzs - (cp.arange(n_, dtype=cp.float32) + 0.5) * d_) - oy          # north, m (model rows go north)
        qsub = self._subgrid_cloud(st, zh, cx[None, None, :], cy[None, :, None])
        vol = self._cloud_volume(st, zh, key, qsub) if self._wants_vol() else None
        cond = cp.maximum(st.qc, qsub)
        for name, w in (("qi", 1.0), ("qs", 0.25)):
            q = getattr(st, name, None)
            if q is not None:
                cond += w * q
        cloudy = cond > 1e-5
        anyc = cloudy.any(axis=0)
        nz = cond.shape[0]
        liq = st.qc.copy()
        qi = getattr(st, "qi", None)
        if qi is not None:
            liq += qi
        liq = cp.maximum(liq, qsub)
        def level(q, frac):
            m = q * dz; c = cp.cumsum(m, axis=0); tot = c[-1:]
            return cp.minimum(cp.argmax(c >= frac * cp.maximum(tot, 1e-12), axis=0), nz - 1)
        kb = cp.where((liq > 1e-5).any(axis=0), level(liq, 0.05), cp.argmax(cloudy, axis=0))
        kt = cp.maximum(level(cond, 0.97), kb)
        zb = cp.take_along_axis(zh, kb[None], 0)[0]; zt = cp.take_along_axis(zh, kt[None], 0)[0]
        wq = cond * 1.2 * cp.exp(-zh / 8500.0) * dz                  # condensate per level, kg m-2
        path = wq.sum(axis=0)                                         # kg m-2
        cover = 1.0 - cp.exp(-path / 0.02)
        # wind that carries the clouds: condensate-weighted mean over the column, else the wind ~1.5 km up
        uc = 0.5 * (st.u[:, :, 1:] + st.u[:, :, :-1]); vc = 0.5 * (st.v[:, 1:, :] + st.v[:, :-1, :])
        wsum = cp.maximum(path, 1e-9); thick = path / (path + 5e-3)
        cwx = thick * (wq * uc).sum(axis=0) / wsum + (1 - thick) * uc[k15]
        cwz = -(thick * (wq * vc).sum(axis=0) / wsum + (1 - thick) * vc[k15])
        acc = of["RAINNC"].astype(cp.float64); snw = of["SNOWNC"].astype(cp.float64)
        org = (key, float(gx0), float(gzs))                 # state, west edge x, south edge z (blocks-free metres)
        hist = self.prev_acc.get(gid)
        if hist is not None and (org != hist["org"] or (hist["q"] and self.elapsed < hist["q"][-1][0])):
            carry = None; tot = None
            if hist["rate"] is not None and self.elapsed >= hist["q"][-1][0]:
                dI = int(round((org[1] - hist["org"][1]) / d_))
                dJ = int(round((hist["org"][2] - org[2]) / d_))
                ny_, nx_ = acc.shape
                def shift(a):
                    jj = cp.clip(cp.arange(ny_) + dJ, 0, a.shape[0] - 1); ii = cp.clip(cp.arange(nx_) + dI, 0, a.shape[1] - 1)
                    return a[jj][:, ii]
                if max(abs(dI), abs(dJ)) < min(ny_, nx_):
                    carry = (shift(hist["rate"][0]), shift(hist["rate"][1]))
                    if hist.get("tot") is not None:
                        tot = shift(hist["tot"])
                        if gid != 1:
                            g1 = self._root_tot_at(gx0, gzs, d_, ny_, nx_)
                            if g1 is not None:
                                jj = cp.arange(ny_) + dJ; ii = cp.arange(nx_) + dI
                                inside = ((jj >= 0) & (jj < ny_))[:, None] & ((ii >= 0) & (ii < nx_))[None, :]
                                tot = cp.where(inside, tot, g1)
            hist = {"q": [], "rate": carry, "carry": carry, "tot": tot}
        if hist is None:
            hist = {"q": [], "rate": None, "carry": None}
        hist["org"] = org; hist["d"] = float(d_)
        if gid == 1:                                        # the last hour's, for the night after it
            L = self.acc_log
            if L and (L[-1][0] > self.elapsed or L[-1][2] != org): L.clear()
            if not L or self.elapsed - L[-1][0] >= 600.0:
                a4 = acc.astype(cp.float32)
                self.cape_due = True
                if L: self.wet_log.append((self.model_total + self.elapsed, float(cp.maximum(a4 - L[-1][1], 0).mean()) / (self.elapsed - L[-1][0]) * 3600.0)); del self.wet_log[:-24]
                L.append((self.elapsed, a4, org)); del L[:-7]
        q = hist["q"]
        if not q or self.elapsed > q[-1][0]:
            q.append((self.elapsed, acc, snw))
        while len(q) > 2 and q[1][0] <= self.elapsed - RAIN_WINDOW_S:
            q.pop(0)
        if len(q) >= 2:
            dtm = q[-1][0] - q[0][0]
            dr, ds = cp.maximum(acc - q[0][1], 0), cp.maximum(snw - q[0][2], 0)
            c = hist.get("carry")
            if c is not None and dtm < RAIN_WINDOW_S:
                rest = (RAIN_WINDOW_S - dtm) / 3600.0
                hist["rate"] = ((dr + c[0] * rest) / RAIN_WINDOW_S * 3600.0, (ds + c[1] * rest) / RAIN_WINDOW_S * 3600.0)
            else:
                hist["carry"] = None
                hist["rate"] = (dr / dtm * 3600.0, ds / dtm * 3600.0)
        tot = hist.get("tot")
        if tot is None or tot.shape != acc.shape:
            if gid != 1:
                tot = self._nest_tot(gid, gx0, gzs, d_, *acc.shape)
                tot = acc.copy() if tot is None else tot
            else:
                tot = cp.asarray(self.rain_sum.get(1, gx0, gzs, d_, *acc.shape), cp.float64) + acc
        elif len(q) >= 2 and q[-1][0] > hist.get("tot_t", -1e30):
            tot = tot + cp.maximum(acc - q[-2][1], 0)
        hist["tot"] = tot; hist["tot_t"] = q[-1][0] if q else self.elapsed
        if gid == 1:
            self._root_acc = (tot, float(gx0), float(gzs), float(d_))
            if time.perf_counter() - self._rain_kept > 300:
                self._rain_kept = time.perf_counter(); self._remember_rain(save=True)
        acc = tot
        rate, srate = hist["rate"] if hist["rate"] is not None else (cp.zeros_like(acc), cp.zeros_like(acc))
        if rate.shape != acc.shape:
            rate, srate = cp.zeros_like(acc), cp.zeros_like(acc)
        self.prev_acc[gid] = hist
        to_y = lambda z: self.sea_y + z / self.K
        t2 = of["T2"]; ready = t2 > 150.0
        extra = self._extra_fields(st, of, zh, dz, ready, t2, acc, float(d_), k15)
        if gid == 1 and self.cape_due and extra.get("cape") is not None and bool(ready.all()): self.cape_map = _host(cp.nan_to_num(extra["cape"])).astype(np.float32); self.cape_mean = float(self.cape_map.mean()); self.cape_due = False
        cold = cp.where(ready, cp.clip((274.65 - t2) / 1.5, 0, 1), 0)
        srate = cp.minimum(cp.maximum(srate, rate * cold), rate); rate = rate - srate
        out = dict(t2=cp.where(ready, t2, cp.nan), wx=cp.where(ready, of["U10"], cp.nan),
                   wz=cp.where(ready, -of["V10"], cp.nan), rain=rate, snow=srate, cover=cover,
                   base=cp.where(anyc, to_y(zb), cp.nan), top=cp.where(anyc, to_y(zt), cp.nan),
                   path=path, cwx=cwx, cwz=cwz,
                   elev=st.phb[0] / G,                          # model terrain, m above sea
                   **extra)
        if "mslp" in out:
            from cupyx.scipy.ndimage import gaussian_filter
            out["mslp"] = gaussian_filter(out["mslp"].astype(cp.float32), 2.0 if gid == 1 else 2.0 * RATIO, mode="nearest")
        out = {k: late(v.astype(cp.float32)) for k, v in out.items()}
        n = node.cfg.run.nx; d = node.cfg.run.dx; geo = self.geo
        if gid == 1:
            wx0, wz0 = geo["x_west"], geo["z_north"]
        else:
            wx0 = geo["x_west"] + (node.cfg.i_parent_start - 1) * geo["dx"]
            wz0 = geo["z_south"] - (node.cfg.j_parent_start - 1) * geo["dx"] - n * d
        po = None
        if self.syn is not None and self.syn.ready.is_set() and "mslp" in out:
            pz_ref = float(self.player["z"]); pk = (wx0, wz0, n, round(pz_ref / 5e3), self.syn.model.t)
            if self._po.get(gid, (None,))[0] != pk:
                self._po[gid] = (pk, self._sea_pressure(*np.meshgrid(wx0 + (np.arange(n) + 0.5) * d, wz0 + (np.arange(n) + 0.5) * d), pz_ref))
            po = self._po[gid][1]
        vol = None if vol is None else late(vol)
        sd = self.args.snap_dir; snap = None
        if sd and self.elapsed >= self._snap_t.get(gid, 0.0):
            self._snap_t[gid] = self.elapsed + float(self.args.snap_every); xs = {}
            if gid == 1:
                th3 = state_dry_theta(st, node.cfg.run); zw3, zc3 = state_heights(st)
                ww = 0.5 * (st.w[1:] + st.w[:-1]); uu = 0.5 * (st.u[..., 1:] + st.u[..., :-1])
                vv = 0.5 * (st.v[:, 1:] + st.v[:, :-1]); qq = st.qv
                cw = sum(getattr(st, a) for a in ("qc", "qr", "qi", "qs", "qg") if getattr(st, a, None) is not None)
                ny3, nx3 = th3.shape[1:]
                for nm, a in (("th", th3), ("z", zc3), ("u", uu), ("v", vv), ("w", ww), ("qv", qq), ("cw", cw)):
                    a = cp.asarray(a)
                    xs["xwe_" + nm] = late(a[:30, ny3 // 2, :].astype(cp.float32)); xs["xsn_" + nm] = late(a[:30, :, nx3 // 2].astype(cp.float32))
            qres = sum(getattr(st, a) for a in ("qc", "qi") if getattr(st, a, None) is not None)
            xs["res_qmax"] = late(qres.max(axis=0).astype(cp.float32))
            qp = sum(getattr(st, a) for a in ("qr", "qg") if getattr(st, a, None) is not None)
            if not isinstance(qp, int):
                xs["precip_qmax"] = late(qp.max(axis=0).astype(cp.float32))
            fs = getattr(getattr(self, "fronts", None), "last", None) or {}
            snap = (os.path.join(sd, f"g{gid}_{self.elapsed:07.0f}.npz"), xs, dict(moves=int(getattr(self, "moved", 0)),
                    front=json.dumps({k: v for k, v in fs.items() if isinstance(v, (int, float, type(None)))}), px=float(self.player["x"]), pz=float(self.player["z"])))
        return lambda: self._finish_fields(gid, out, vol, po, n, d, wx0, wz0, snap)

    def _finish_fields(self, gid, out, vol, po, n, d, x0, z0, snap):
        """The host's share of an export, on the export thread."""
        out = {k: v[::-1] for k, v in out.items()}
        if gid == 1:
            j_, i_ = n // 2, n // 2; b = (slice(j_ - 2, j_ + 3), slice(i_ - 2, i_ + 3))
            self._sg_vel = (float(out["cwx"][b].mean()), float(-out["cwz"][b].mean()))
        if po is not None:
            if gid == 1:
                c = TAPER; self.mslp_ref = float(np.nanmean(out["mslp"][c:n - c, c:n - c]))
            if getattr(self, "mslp_ref", None) is not None:
                out["mslp"] = (out["mslp"] - self.mslp_ref + 1013.25 + po).astype(np.float32)
        if vol is not None:
            vol = vol[:, ::-1]
        if gid == 1:
            c = TAPER
            out = {k: v[c:n - c, c:n - c] for k, v in out.items()}
            if vol is not None:
                vol = vol[:, c:n - c, c:n - c]
            x0, z0 = x0 + c * d, z0 + c * d
            n -= 2 * c
        head = dict(grid=gid, n=n, dx=d, x0=x0, z0=z0)
        if snap is not None:
            try:
                fn, xs, meta = snap; os.makedirs(os.path.dirname(fn), exist_ok=True)
                if "precip_qmax" in xs:
                    xs["precip_qmax"] = xs["precip_qmax"][::-1]
                if vol is not None:
                    xs["vol_max"] = vol.max(axis=0)
                np.savez(fn, head=json.dumps(head), **meta, **xs, **out)
            except Exception as e:
                log(f"snap failed {e!r}")
        if vol is not None:
            out["cvol"] = vol
            head["vol"] = dict(nv=VOL_N, a=VOL_A, c=VOL_C, lwc_max=VOL_LWC_MAX)
        return out, head

    def _wants_vol(self):
        return "cvol" in ((self.hello or {}).get("caps") or ())

    def _subgrid_cloud(self, st, zh, cx=None, cy=None):
        """Display-only cloud the grid does not resolve: a cell is only cloudy in the model once all of it is
        saturated, while real air at 80-95 % RH is partly cloudy (cumulus, stratocumulus, cirrus)."""
        import cupy as cp
        from gpuwm.core import constants as c
        qv = cp.maximum(st.qv.astype(cp.float32), 0)
        thb = st.thb if st.thb.ndim == 3 else st.thb[:, None, None]
        th = (thb + st.thp).astype(cp.float32)
        if getattr(st, "use_theta_m", False):
            th = th / (1 + c.RVOVRD * qv)
        p = st.p.astype(cp.float32)
        t = th * (p / 1e5) ** 0.2857
        tw = cp.where(t < 253.15, 1.0, 0.0)
        es = cp.where(tw > 0, 611.2 * cp.exp(22.46 * (t - 273.15) / (t - 0.53)),
                      611.2 * cp.exp(17.67 * (t - 273.15) / (t - 29.65)))
        qs = 0.622 * es / cp.maximum(p - es, 1.0)
        rh = qv / cp.maximum(qs, 1e-9)
        hag = zh - zh[0:1] + 0.5 * (zh[1:2] - zh[0:1])
        rhc = 0.95 - 0.10 * cp.clip((hag - 300.0) / 1200.0, 0.0, 1.0)
        cf = 1.0 - cp.sqrt(cp.clip((1.0 - rh) / (1.0 - rhc), 0.0, 1.0))
        gnd = cp.clip((hag - 250.0) / 350.0, 0.0, 1.0)
        if cx is None:
            return gnd * cf * cf * cp.clip(0.015 * qs, 1e-5, 6e-5)
        nse = _cell_noise(cx + 0.0 * zh, cy + 0.0 * zh, zh, self.wseed)
        cov = 0.8 * cf * cf
        m = cp.clip((cov - nse) / 0.06 + 0.5, 0.0, 1.0) * cp.clip(cov / 0.05, 0.0, 1.0)
        return gnd * m * cp.clip(0.04 * qs, 3e-5, 1.6e-4)

    def _cloud_volume(self, st, zh, key, qsub=None):
        """Ice counts a third (larger crystals, less extinction per mass); snow and graupel a sixth and only above the
        liquid cloud base, so falling snow is not drawn as a wall to the ground (precipitation is drawn as shafts)."""
        import cupy as cp
        ck = ("vol", key)
        if ck not in self.zcache:
            nz = zh.shape[0]
            zt = VOL_A * cp.arange(VOL_N, dtype=cp.float32) + VOL_C * cp.arange(VOL_N, dtype=cp.float32) ** 2
            lo = cp.empty((VOL_N,) + zh.shape[1:], cp.int32); w = cp.empty((VOL_N,) + zh.shape[1:], cp.float32)
            for k in range(VOL_N):
                i = (zh < zt[k]).sum(axis=0).astype(cp.int32)
                ok = (i > 0) & (i < nz)
                l = cp.clip(i - 1, 0, nz - 2)
                z0 = cp.take_along_axis(zh, l[None], 0)[0]; z1 = cp.take_along_axis(zh, (l + 1)[None], 0)[0]
                lo[k] = l; w[k] = cp.where(ok, cp.clip((zt[k] - z0) / cp.maximum(z1 - z0, 1.0), 0, 1), cp.nan)
            self.zcache[ck] = (lo, w)
        lo, w = self.zcache[ck]
        q = st.qc.astype(cp.float32)
        qi = getattr(st, "qi", None)
        if qi is not None:
            q = q + qi / 3.0
        qs = getattr(st, "qs", None)
        if qs is not None:
            liq = st.qc + (qi if qi is not None else 0)
            ab = cp.cumsum(liq[::-1], axis=0)[::-1] > 1e-5
            q = q + cp.where(ab, qs, 0) / 6.0
            qg = getattr(st, "qg", None)
            if qg is not None:
                q = q + cp.where(ab, qg, 0) / 6.0
        if qsub is not None:
            q = cp.maximum(q, qsub)
        lwc = cp.maximum(q, 0) * 1.2 * cp.exp(-zh / 8500.0) * 1000.0   # g m-3
        a = cp.take_along_axis(lwc, lo, 0); b = cp.take_along_axis(lwc, lo + 1, 0)
        v = a + (b - a) * cp.nan_to_num(w)
        v = cp.where(cp.isnan(w), 0, v)
        return (255.0 * cp.sqrt(cp.clip(v / VOL_LWC_MAX, 0, 1)) + 0.5).astype(cp.uint8)


VOL_N, VOL_A, VOL_C, VOL_LWC_MAX = 64, 100.0, 2.1, 3.0   # cloud volume: levels, z = a k + c k^2 (m), lwc scale


def check_arwen():
    from importlib.metadata import PackageNotFoundError, version
    try:
        have = version("gpuwm")
    except PackageNotFoundError:
        have = "none"
    if have != ARWEN:
        sys.exit(f"This sidecar needs ArWen {ARWEN}, found {have}. Run this in the project folder, then start it again:\n"
                 f"  {sys.executable} -m pip install -r requirements.txt")


def main():
    check_arwen()
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1"); ap.add_argument("--port", type=int, default=25599)
    ap.add_argument("--no-fine-nest", action="store_true", help="nest uses the parent's interpolated terrain")
    ap.add_argument("--sub", type=int, default=3, help="terrain samples per root cell edge")
    ap.add_argument("--gpu-duty", type=float, default=0.6,
                    help="largest share of wall time the model may keep the GPU busy (leaves frames for the game)")
    ap.add_argument("--export-s", type=float, default=2.0, help="wall seconds between FIELDS frames")
    ap.add_argument("--deadband", type=int, default=2)
    ap.add_argument("--wind-support", type=float, default=1.0, help="how much lows and warm inflow drive the mean low-level wind and humidity (0 = off)")
    ap.add_argument("--nudge-tau", type=float, default=7200.0, help="s; relax the mean wind to the world profile (0 = off)")
    ap.add_argument("--no-synoptic", dest="synoptic", action="store_false",
                    help="no outer synoptic model (fixed world wind profile, no airmass changes)")
    ap.add_argument("--state-dir", default="", help="where the outer model's state is kept (default sidecar/state)")
    ap.add_argument("--full-terrain", action="store_true", help="Terrain Diffusion worlds: wait for the 30 m detail of the whole domain before the model starts")
    ap.add_argument("--once", action="store_true", help="exit after the first client")
    ap.add_argument("--periodic-edges", dest="open_edges", action="store_false",
                    help="wrap the root round instead of feeding its edges from the outer model")
    ap.add_argument("--front-forcing", choices=("auto", "on", "off"), default="auto",
                    help="sharpen outer fronts inside the domain (auto = on)")
    ap.add_argument("--snap-dir", default="", help="dump the exported 2-D fields + centre cross-sections here (testing)")
    ap.add_argument("--snap-every", type=float, default=900.0, help="model seconds between --snap-dir dumps")
    ap.add_argument("--pbl-every-step", dest="pbl_once", action="store_false", help="nest: surface and boundary-layer schemes every 2 s step instead of every root step")
    ap.add_argument("--radt-root", type=float, default=4.0, help="the same as --radt for the outer grid")
    ap.add_argument("--wide-radiation", action="store_true", help="let ArWen widen its radiation batches while the card has free memory")
    ap.add_argument("--diag-s", type=float, default=120.0, help="wall seconds between diagnostic log lines (each waits for the GPU some 60 times)")
    ap.add_argument("--sound", type=int, default=0, help="acoustic steps per model step (0 = as many as the step needs)")
    ap.add_argument("--hist", type=float, default=300.0, help="model seconds between ArWen's own (unused) history frames")
    ap.add_argument("--stock-surface", action="store_true", help="leave the calm sunny exchange of the MM5 surface layer as it is")
    ap.add_argument("--stock-waits", action="store_true", help="testing: ArWen's blocking checks")
    ap.add_argument("--radt", type=float, default=2.0, help="model minutes between radiation updates (the ArWen profile has 12)")
    ap.add_argument("--metrics", default="", help="CSV path: one row of realism metrics per diag line (testing)")
    ap.add_argument("--terrain-dir", default="", help="cache TERRAIN replies here, keyed by seed and region (testing)")
    args = ap.parse_args()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, args.port)); srv.listen(1)
    log(f"listening on {args.host}:{args.port}")
    while True:
        sock, addr = srv.accept(); log("client", addr)
        s = None
        try:
            s = Session(Conn(sock), args); s.run()
        except Closed:
            log("client closed")
        except Exception:
            traceback.print_exc()
        finally:
            try:
                sock.close()
            except OSError:
                pass
            if s is not None:
                s.release_lock()
            try:
                import cupy as cp
                gc.collect(); cp.get_default_memory_pool().free_all_blocks()
            except Exception:
                pass
        if args.once:
            break


if __name__ == "__main__":
    main()
