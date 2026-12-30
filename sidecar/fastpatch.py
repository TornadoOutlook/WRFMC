"""In-memory patches for gpuwm 3.0.4 that avoid blocking GPU reads and adjust a few surface formulas. Nothing
on disk changes. They depend on that version's internals."""
import numpy as np
import cupy as cp
import cupyx


def shinhong_deferred():
    import gpuwm.core.physics as ph
    import gpuwm.core.shinhong as sh
    from gpuwm.core.kernels import get_kernel
    names = sh._SH480_VALIDATED
    passengers = sh.SHINHONG_PASSENGER_OUTPUTS
    tpb = sh._VALIDATE_TPB
    fix = cp.ElementwiseKernel("T floor", "T v", "if (!isfinite(v)) v = floor;", "mcw_fix_nonfinite")
    slots = {}

    def check(s):
        ev = s["ev"]
        if ev is None:
            return
        ev.synchronize()
        s["ev"] = None
        bits = int(s["host"][0])
        fatal = [n for b, n in enumerate(names) if bits >> b & 1 and n not in passengers]
        if fatal:
            raise FloatingPointError(f"Shin-Hong returned non-finite {fatal[0]} tendency (previous step)")

    def invalid_deferred(out, status):
        s = slots.get(status.data.ptr)
        if s is None:
            s = slots[status.data.ptr] = {"dev": cp.zeros(1, cp.uint32),
                                          "host": cupyx.zeros_pinned(1, np.uint32), "ev": None}
        check(s)
        dev = s["dev"]
        dev.fill(0)
        n3, n2 = out["du"].size, out["hpbl"].size
        get_kernel("shinhong_480", "shinhong480_validate_outputs")(
            ((max(n3, n2) + tpb - 1) // tpb,), (tpb,),
            tuple(out[n] for n in names) + (dev, np.int64(n3), np.int64(n2)))
        dev.get(out=s["host"], blocking=False)
        ev = cp.cuda.Event(disable_timing=True)
        ev.record()
        s["ev"] = ev
        for name, floor in (("tke", sh.SHINHONG_TKE_FLOOR), ("el", 0.0)):
            v = out[name]
            fix(v.dtype.type(floor), v)
        return ()

    ph.invalid_shinhong480_outputs = invalid_deferred
    return invalid_deferred


def step_ledger_poll():
    import sys
    from gpuwm.core.health_ledger import HealthLedger
    if getattr(HealthLedger.drain, "_mcw", False):
        return
    stock = HealthLedger.drain

    def drain(self):
        f = sys._getframe(1).f_code
        if f.co_name == "on_step" and f.co_filename.endswith("model.py"):
            return self.poll()
        return stock(self)

    drain._mcw = True
    HealthLedger.drain = drain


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


def tke_floor():
    """Shin-Hong's entry check reads min(e_sgs) back on every call, i.e. the CPU waited for the whole step to finish
    and the GPU then idled while Python launched the next (25 % of the simulation thread's time)."""
    import inspect, textwrap
    import gpuwm.core.physics as ph
    cls = next(c for c in vars(ph).values() if isinstance(c, type) and c.__module__ == ph.__name__ and "_run_shinhong" in vars(c))
    if getattr(cls._run_shinhong, "_mcw", False):
        return True
    old = "entry_min = float(e_sgs.min())"
    src = textwrap.dedent(inspect.getsource(cls._run_shinhong))
    if src.count(old) != 1:
        return False
    k = cp.ElementwiseKernel("T floor", "T v", "if (!(v >= floor) || !isfinite(v)) v = floor;", "mcw_tke_floor")
    ph._mcw_tke_floor = k
    ns = {}
    exec(compile(src.replace(old, "_mcw_tke_floor(entry_floor, e_sgs); entry_min = float(entry_floor)"), ph.__file__, "exec"), ph.__dict__, ns)
    f = ns["_run_shinhong"]; f._mcw = True; cls._run_shinhong = f
    return True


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
    """Freezing rain: Noah gives the ground the heat of ALL the rain that could freeze (50 mm/h: 4600 W/m2) and lets
    the result run far past 0 C, although nothing freezes once the ground is at 0."""
    import gpuwm.core.kernels as kn
    import gpuwm.core.physics as ph
    done = []
    if not getattr(kn.module_source, "_mcw", False):
        stock = kn.module_source
        old = "        real t12 = (sfctmp + t12a + t12b) / denom;\n"
        new = ("        real t12 = (sfctmp + t12a + t12b) / denom;\n"
               "        if (flx2 < 0.0f && t12 > NTFREEZ) {\n"
               "            real cond = rch * rr * denom;\n"
               "            real less = fminf(-flx2, (t12 - NTFREEZ) * cond);\n"
               "            flx2 += less; t12 -= less / cond;\n"
               "        }\n")

        def module_source(name, **kw):
            src = stock(name, **kw)
            return src.replace(old, new) if name == "noah" and src.count(old) == 1 else src
        module_source._mcw = True
        if stock("noah").count(old) == 1:
            kn.module_source = module_source; done.append("freezing rain")
    if not getattr(ph.launch_sfclay, "_mcw", False):
        cls = next(c for c in vars(ph).values() if isinstance(c, type) and c.__module__ == ph.__name__ and "_run_shinhong" in vars(c))
        k = cp.ElementwiseKernel("T sw, T land, T snow", "T chs, T chs2, T cqs2", """
            if (land < 1.5f && sw > 50.0f && snow < 1.0f) {     // (snow cannot get warmer than 0 C: stable air over it is real)
                T m = 0.008f * fminf(sw / 400.0f, 1.0f);
                if (chs < m) { chs2 = fmaxf(chs2, 1.3f * m); cqs2 = fmaxf(cqs2, 1.3f * m); chs = m; }
            }""", "mcw_sunlit_exchange")
        name = next((n for n, f in vars(cls).items() if callable(f) and hasattr(f, "__code__") and "launch_sfclay" in f.__code__.co_names), None)
        if name:
            run = vars(cls)[name]

            def surface(self, *a, **kw):
                r = run(self, *a, **kw)
                f = self.fields
                if f.get("swdown") is not None and f.get("chs") is not None:
                    k(f["swdown"], f["xland"], f["snow"], f["chs"], f["chs2"], f["cqs2"])
                return r
            setattr(cls, name, surface); ph.launch_sfclay._mcw = True; done.append("calm sun")
    return done
