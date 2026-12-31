"""In-memory patches for gpuwm 3.1.4 that avoid blocking GPU reads and adjust a surface formula. Nothing
on disk changes. They depend on that version's internals."""
import numpy as np
import cupy as cp
import cupyx


_LATE = []


def late(value, verdict):
    """The copy is ordered with the launches, so later writes to the array do not matter."""
    settle()
    v = value if value.flags.c_contiguous else value.copy()
    host = cupyx.empty_pinned(v.shape, v.dtype)
    v.get(out=host, blocking=False)
    ev = cp.cuda.Event(disable_timing=True); ev.record()
    _LATE.append((ev, host, verdict, v))


def settle(wait=False):
    """Look at every check the GPU has finished; wait=True: at all of them."""
    while _LATE and (wait or _LATE[0][0].done):
        ev, host, verdict, _ = _LATE.pop(0)
        if wait:
            ev.synchronize()
        try:
            verdict(np.array(host))
        except Exception:
            _LATE.clear(); raise


def forget():
    _LATE.clear()


def late_guards():
    """The radiation guards (cloud abort words, day columns, seeds, radii) and the full-state health scan, read when
    ready."""
    import gpuwm.core.deferred_device_checks as dd
    from gpuwm.core.health import StateHealthValidator as V
    import contextlib
    dd.check = late

    @contextlib.contextmanager
    def deferred():
        yield
    dd.deferred = deferred
    if getattr(V.require_healthy, "_late", False):
        return
    stock = V.require_healthy

    def require_healthy(self, *, phase=None):
        if not (phase or "").startswith("post-d01-sync"):
            return stock(self, phase=phase)
        from gpuwm.core.kernels import get_kernel
        self._refresh()
        n = len(self.fields)
        if n:
            get_kernel("health", "validate_full_state")((self._chunk_count, n), (256,), (
                self._ptr, self._aux, self._size, self._bounds, self._flags, self._planes, self._status, self._rim, self._result,
                np.int32(n), np.uint64(self._chunk)))

            def verdict(words):
                if int(words.view(np.uint64)[1]) != (1 << 64) - 1:
                    stock(self, phase=phase + " (found one check late)")
                    raise FloatingPointError("the model state was not healthy at " + str(phase))
            late(self._result, verdict)
        self.fields = ()
    require_healthy._late = True
    V.require_healthy = require_healthy


def no_flux_sums():
    """The energy sums at the top and bottom of the atmosphere (ACSWDNB, ACHFX ...): some 25 small launches per grid
    and step for history variables nothing here reads."""
    import gpuwm.core.physics as ph
    for c in vars(ph).values():
        if isinstance(c, type) and "accumulate_radiation_boundary_fluxes" in vars(c):
            c.accumulate_radiation_boundary_fluxes = lambda self, cfg: None
            c.accumulate_surface_energy = lambda self, cfg: None


def surface_fixes():
    """Calm sunny ground: the MM5 surface layer nearly cuts the ground off from the air above it."""
    from gpuwm.core.physics import PhysicsDriver
    run = PhysicsDriver._run_sfclay
    if getattr(run, "_mcw", False):
        return []
    k = cp.ElementwiseKernel("T sw, T land, T snow", "T chs, T chs2, T cqs2", """
        if (land < 1.5f && sw > 50.0f && snow < 1.0f) {     // (snow cannot get warmer than 0 C: stable air over it is real)
            T m = 0.008f * fminf(sw / 400.0f, 1.0f);
            if (chs < m) { chs2 = fmaxf(chs2, 1.3f * m); cqs2 = fmaxf(cqs2, 1.3f * m); chs = m; }
        }""", "mcw_sunlit_exchange")

    def surface(self, *a, **kw):
        r = run(self, *a, **kw)
        f = self.fields
        if f.get("swdown") is not None and f.get("chs") is not None:
            k(f["swdown"], f["xland"], f["snow"], f["chs"], f["chs2"], f["cqs2"])
        return r
    surface._mcw = True; PhysicsDriver._run_sfclay = surface
    return ["calm sun"]
