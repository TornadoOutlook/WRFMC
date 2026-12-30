"""Large-scale weather: a two-layer quasi-geostrophic channel on a beta plane. A jet makes highs and lows
grow, travel east and decay, with fronts, ridges and troughs. Runs on the CPU."""
import numpy as np
from scipy import fft as _fft

DAY = 86400.0


def _halfway(a, ax, k):
    b = np.roll(a, -1, ax); w = np.arange(k) / k; o = np.stack([(1 - f) * a + f * b for f in w], ax + 1)
    return o.reshape([q * (k if i == ax else 1) for i, q in enumerate(a.shape)])


class Synoptic:
    single = False

    def _to_single(self):
        self.single = True
        for k in ("kx", "ky", "K2", "inv_bt", "inv_bc", "filt", "tau", "uv", "w"): setattr(self, k, getattr(self, k).astype(np.float32))
        self.qh = self.qh.astype(np.complex64); self._gkey = None; self._set_jet(); return self

    def __init__(self, n=256, L=8192e3, f0=1.0e-4, beta=1.6e-11, lam=5.0e5, U1=26.0, U2=10.0,
                 drag_days=0.8, rad_days=5.0, moist=0.5, dt=900.0, dz=5000.0, theta0=290.0, rho0=1.2, seed=None,
                 jet_var=0.3, belt=None, doy=80.0, ground=None):
        self.ground = ground; self._gkey = None; self._gust = None; self.tm, self.tm_age = np.zeros((n, n)), 0.0
        self.belt, self.doy = belt, float(doy)
        self.n, self.L, self.f0, self.beta = n, L, f0, beta
        self.F = 1.0 / (2.0 * lam * lam)
        self.U1_0, self.U2_0, self.jet_var = U1, U2, jet_var
        # slow jet-strength cycle (calm and stormy spells): three incommensurate periods, phases from the seed
        jr = np.random.default_rng(((seed or 0) * 104729 + 3) & 0xFFFFFFFF)
        self._jet_ph = jr.uniform(0, 2 * np.pi, 3)
        self._jet_per = np.array([7.3, 17.9, 41.0]) * DAY
        self.rr = 1.0 / (rad_days * DAY); self.moist = moist
        self.r, self.dt, self.dz, self.theta0, self.rho0 = 1.0 / (drag_days * DAY), dt, dz, theta0, rho0
        self.gp = f0 * f0 / (self.F * dz)
        self.dx = L / n
        k = 2 * np.pi * np.fft.fftfreq(n, d=self.dx)
        l = 2 * np.pi * np.fft.rfftfreq(n, d=self.dx)
        self.ky, self.kx = np.meshgrid(k, l, indexing="ij")
        self.K2 = self.kx ** 2 + self.ky ** 2
        K2 = self.K2.copy(); K2[0, 0] = 1.0
        self.inv_bt = -1.0 / K2
        self.inv_bc = -1.0 / (K2 + 2 * self.F)
        self.inv_bt[0, 0] = 0.0; self.inv_bc[0, 0] = 0.0
        kd = np.sqrt(self.K2) * self.dx
        cut = 0.65 * np.pi
        self.filt = np.where(kd > cut, np.exp(-23.6 * (kd - cut) ** 4), 1.0)
        self.dealias = ((np.abs(self.kx) * self.dx < 2 * np.pi / 3) & (np.abs(self.ky) * self.dx < 2 * np.pi / 3))
        self._nda = -self.dealias.astype(np.float32)
        self.seed = seed
        self.t = 0.0
        self._set_jet()
        rng = np.random.default_rng(seed)
        kk = np.sqrt(self.K2) * L / (2 * np.pi)             # seed: random large-scale waves (wavenumbers 1-8)
        amp = np.where((kk >= 1) & (kk <= 8), 1.0, 0.0)
        ph = amp * (rng.standard_normal((2,) + amp.shape) + 1j * rng.standard_normal((2,) + amp.shape))
        psi = _fft.irfft2(ph, s=(n, n)); psi *= 2e5 / max(psi.std(), 1e-30)
        self.qh = self._q_of_psi(_fft.rfft2(psi))
        self.t = 0.0; self._lh = None
        self._diag(None)

    def jet_factor(self, t=None):
        """Background jet scale at model time t: 1 on average, about 1 -/+ jet_var at the extremes."""
        t = self.t if t is None else t
        a = np.sin(2 * np.pi * t / self._jet_per + self._jet_ph) @ np.array([0.5, 0.35, 0.45])
        return float(1.0 + self.jet_var * np.tanh(a / 0.75))

    def _set_jet(self):
        """Scale both layer winds (and so the shear, i.e. the north-south temperature gradient) together: a strong jet
        means faster steering and more baroclinic growth, a weak one slow, quiet weather."""
        self.jet = self.jet_factor()
        if self.belt is None:
            self.U1, self.U2 = self.U1_0 * self.jet, self.U2_0 * self.jet; cv = 0.0
        else:
            if getattr(self, "_bkey", None) != (self.n, round(self.doy)):
                self._bkey = self.n, round(self.doy); self._b0 = self.belts(np.arange(self.n) * self.dx)
                self._b2 = np.fft.irfft(-(2 * np.pi * np.fft.rfftfreq(self.n, d=self.dx)) ** 2 * np.fft.rfft(self._b0, axis=1), n=self.n, axis=1)
                self._bc = np.cumsum(np.roll(self._b0, 1, axis=1) + self._b0, axis=1) * 0.5 * self.dx; self._bL = self._bc[:, -1].copy(); self._bc -= self._bc[:, :1]
            self.U1, self.U2 = (self._b0 * self.jet)[:, :, None]; cv = (self._b2 * self.jet)[:, :, None]
        self.dU = self.U1 - self.U2
        self.Qy = np.array([self.beta + self.F * self.dU, self.beta - self.F * self.dU]) - cv
        self.U = np.array([self.U1, self.U2]); self._set_ground()
        if self.single: self.U, self.Qy = self.U.astype(np.float32), self.Qy.astype(np.float32)
        self.Umax = float(np.abs(self.U).max())

    lands = moist_ground = True

    def _set_ground(self):
        """What lies below, by season. Mountains: air driven up a slope is squeezed and turns clockwise, down the lee
        it is stretched and turns into a trough (potential vorticity f0 h / dz of the lower layer)."""
        if self.ground is None or not (self.lands or self.moist_ground): self._hx = self._te = self._wet = None; return
        key = self.n, round(self.doy / 3.0), self.single
        if self._gkey == key: return
        self._gkey = key; h, te, q = self.ground(self.n, self.doy); F = _fft.rfft2; tc = self.f0 * self.theta0 / (9.81 * self.dz)
        real, cpl = (np.float32, np.complex64) if self.single else (np.float64, np.complex128)
        self._wet = q.astype(real) if self.moist_ground else None
        if not self.lands: self._hx = self._te = None; return
        hh = F(h * self.f0 / self.dz); g = lambda k: _fft.irfft2(1j * k * hh, s=(self.n, self.n)).astype(real)
        self._hx, self._hy, self._te = g(self.kx), g(self.ky), (F(te / tc) * self.filt).astype(cpl)

    west = 2.7
    polar, polar_off = (0.5, 0.35), 20.0

    def belts(self, y):
        """Mean west wind (2, ny) of the two layers at outer y."""
        lat, y0 = self.belt; half = 0.5 * self.L; d = (np.asarray(y, float) - y0 + half) % self.L - half
        p = lat + d / 111.2e3; p = np.abs(np.where(p > 90, 180 - p, p)); w = np.cos(2 * np.pi * (self.doy - 35) / 365.25)
        seam = np.sin(0.5 * np.pi * np.clip((half - np.abs(d)) / 700e3, 0, 1)) ** 2
        g = lambda c, s: np.exp(-0.5 * ((p - c) / s) ** 2); c = 37.5 - 6.0 * w; j = np.maximum(g(c, np.where(p < c, 12.0 - 2.0 * abs(w), 8.0)), (self.polar[0] + self.polar[1] * abs(w)) * g(c + self.polar_off, 8.0)) * seam
        dU = self.U1_0 - self.U2_0; low = 1.0 - 3.0 * np.clip((27.0 - p) / 10.0, 0, 1) * seam
        u2 = low + 10.0 * j + self.west * g(50.0, 8.0) * seam; return np.stack([u2 + 3.0 + (1.65 - 0.5 * max(w, 0.0) - 0.3 * max(-w, 0.0)) * dU * j, u2])

    calm = True
    rim = 900e3           # m

    def calm_rate(self, y):
        """How fast (1/s) highs and lows die at outer y."""
        lat, y0 = self.belt; half = 0.5 * self.L; d = (np.asarray(y, float) - y0 + half) % self.L - half
        p = lat + d / 111.2e3; p = np.abs(np.where(p > 90, 180 - p, p)); s = lambda a: 0.5 - 0.5 * np.cos(np.pi * np.clip(a, 0, 1))
        return np.maximum(s((self.rim - (half - np.abs(d))) / self.rim), s((24.0 - p) / 12.0)) / (0.4 * DAY)

    def _hush(self, dt):
        """Damp the waves (not the background wind) for dt seconds by calm_rate."""
        if self.belt is None or not self.calm: return
        if getattr(self, "_cmk", None) != (self.n, dt): self._cmk = self.n, dt; self._cm = np.exp(-dt * self.calm_rate(np.arange(self.n) * self.dx))[None, :, None]
        self.qh = self._masked(self.qh, self._cm)

    def _masked(self, qh, m):
        ph = _fft.irfft2(self._psi_of_q(qh), s=(self.n, self.n)); ph *= m.astype(ph.dtype)
        return self._q_of_psi(_fft.rfft2(ph))

    def calmed(self, qh):
        """A state from before calm_rate, with the tropics and the seam as calm as they would have become."""
        return self._masked(np.asarray(qh).astype(np.complex128), np.exp(-0.7 * DAY * self.calm_rate(np.arange(self.n) * self.dx))[None, :, None])

    def U_at(self, y):
        """Background wind of both layers at outer y."""
        if self.belt is None: return self.U1, self.U2
        g = np.asarray(y, float) / self.dx; i = np.floor(g).astype(int); f = g - i; b = self._b0 * self.jet
        return tuple((1 - f) * q[i % self.n] + f * q[(i + 1) % self.n] for q in b)

    def S_at(self, y, ref):
        """Integral of the background wind of both layers from outer y = ref to y (not wrapped)."""
        if self.belt is None: d = np.asarray(y, float) - ref; return self.U1 * d, self.U2 * d
        def c(q, k):
            g = np.asarray(q, float) / self.dx; i = np.floor(g).astype(int); f = g - i; b = self._b0[k]; j = i % self.n
            return self._bc[k][j] + (i // self.n) * self._bL[k] + self.dx * f * (b[j] + 0.5 * f * (b[(j + 1) % self.n] - b[j]))
        return tuple(self.jet * (c(y, k) - c(ref, k)) for k in (0, 1))

    # Core
    def _psi_of_q(self, qh):
        bt = 0.5 * (qh[0] + qh[1]) * self.inv_bt
        bc = 0.5 * (qh[0] - qh[1]) * self.inv_bc
        return np.stack([bt + bc, bt - bc])

    def _q_of_psi(self, ph):
        bt = 0.5 * (ph[0] + ph[1]); bc = 0.5 * (ph[0] - ph[1])
        qbt = -self.K2 * bt; qbc = -(self.K2 + 2 * self.F) * bc
        return np.stack([qbt + qbc, qbt - qbc])

    def _rhs(self, qh):
        ph = self._psi_of_q(qh)
        if getattr(self, "_ikl", (None,))[0] is not self.kx: self._ikl = self.kx, 1j * self.kx, 1j * self.ky
        _, ik, il = self._ikl
        irf = lambda a: _fft.irfft2(a, s=(self.n, self.n), overwrite_x=True)
        v = irf(ik * ph); qx = irf(ik * qh); qy = irf(il * qh); u = irf(il * ph); np.negative(u, out=u)
        if self.belt is None:
            rhs = -(_fft.rfft2(u * qx + v * qy) * self.dealias) - ik * self.U[:, None, None] * qh - ik * self.Qy[:, None, None] * ph
        else:
            if self._hx is not None: qx[1] += self._hx; qy[1] += self._hy          # the ground's slope counts like a gradient of vorticity
            u += self.U; u *= qx; qy += self.Qy; qy *= v; u += qy
            rhs = _fft.rfft2(u, overwrite_x=True); rhs *= self._nda
        rhs[1] += self.r * self.K2 * ph[1]
        if self._gust is not None: rhs[1] -= self._gust
        th = ph[1] - ph[0]
        if self._te is not None: th += self._te
        th = self.F * th * self.rr
        if self.moist > 0 and self._lh is not None:
            th = th + self._lh
        rhs[0] -= th; rhs[1] += th
        return rhs

    def step(self):
        q = self.qh
        vmax = float(np.abs(self.uv).max()) + self.Umax
        dt = self.dt / max(1, int(np.ceil(vmax * self.dt / (0.9 * self.dx))))
        tau_old, t_end = self.tau, self.t + self.dt
        while self.t < t_end - 1e-6:
            k1 = self._rhs(q); k2 = self._rhs(q + 0.5 * dt * k1)
            k3 = self._rhs(q + 0.5 * dt * k2); k4 = self._rhs(q + dt * k3)
            q = (q + dt / 6 * (k1 + 2 * k2 + 2 * k3 + k4)) * self.filt
            self.t += dt
        self.qh, self.t = q, t_end
        self._hush(self.dt)
        self._set_jet()
        self._diag(tau_old)
        self._set_lh(); self._set_gust(); self._mean(self.dt)

    calm_wind = 18.0      # m/s

    def _set_gust(self):
        """Friction grows with the wind: r holds up to calm_wind in the lower layer, twice that wind is braked twice
        as fast. Without it a single storm in 100 days fell to 928 hPa in May."""
        if self._hx is None: self._gust = None; return
        u, v = self.uv[0, 1], self.uv[1, 1]; k = self.r * np.maximum(np.hypot(u, v) / self.calm_wind - 1.0, 0.0)
        self._gust = ((1j * self.kx * _fft.rfft2(k * v) - 1j * self.ky * _fft.rfft2(k * u)) * self.filt).astype(self.qh.dtype)

    def _mean(self, dt, T=20 * DAY):
        """tm: the slow mean of tau's departure from its latitude: what the land and sea below keep there. The places'
        own climate has it already."""
        self.tm_age = min(self.tm_age + dt, T); self.tm = self.tm + dt / self.tm_age * (self.tau - self.tau.mean(1, keepdims=True) - self.tm)

    def _set_lh(self):
        # condensation in rising air thickens the column: d(tau)/dt = moist * (g'/f0) * max(w,0)
        if self.moist <= 0:
            self._lh = None; return
        rate = self.moist * (self.gp / self.f0) * np.maximum(self.w, 0.0)
        if self._wet is not None: rate = rate * self._wet
        self._lh = self.F * _fft.rfft2(rate) * self.filt

    def _old_step(self):
        dt, q = self.dt, self.qh
        tau_old = self.tau
        k1 = self._rhs(q); k2 = self._rhs(q + 0.5 * dt * k1)
        k3 = self._rhs(q + 0.5 * dt * k2); k4 = self._rhs(q + dt * k3)
        self.qh = (q + dt / 6 * (k1 + 2 * k2 + 2 * k3 + k4)) * self.filt
        self.t += dt
        self._diag(tau_old)

    def advance_to(self, t, max_steps=400):
        """Step until the model clock reaches t (seconds). Returns the number of steps taken."""
        n = 0
        while self.t + 0.5 * self.dt <= t and n < max_steps:
            self.step(); n += 1
        return n

    # Diagnostics on the grid
    def _diag(self, tau_old):
        irf = lambda a: _fft.irfft2(a, s=(self.n, self.n))
        ph = self._psi_of_q(self.qh)
        ik, il = 1j * self.kx, 1j * self.ky
        self.psi = irf(ph)
        self.uv = np.stack([irf(-il * ph), irf(ik * ph)])
        self.zeta = irf(-self.K2 * ph)
        self.tau = self.psi[0] - self.psi[1]
        th = ph[0] - ph[1]; mh = 0.5 * (ph[0] + ph[1])
        um, vm = irf(-il * mh), irf(ik * mh)
        tx, ty = irf(ik * th), irf(il * th)
        Um = 0.5 * (self.U1 + self.U2)
        # horizontal geostrophic advection of total thickness (background tau_bg = -dU * y)
        adv = um * tx + vm * (ty - self.dU) + Um * tx
        if tau_old is None:
            p = self._psi_of_q(self._rhs(self.qh)); dtau = irf(p[0] - p[1])
        else:
            dtau = (self.tau - tau_old) / self.dt
        self.dtau = dtau
        self.w = -(self.f0 / self.gp) * (dtau + adv)
        # diabatic thickness source used during the step just taken: latent heat + Newtonian cooling
        lh = _fft.irfft2(self._lh, s=(self.n, self.n)) / self.F if getattr(self, "_lh", None) is not None else 0.0
        Q = lh - self.rr * (self.tau if self._te is None else self.tau - irf(self._te))
        self.w_true = -(self.f0 / self.gp) * (dtau + adv - Q)          # mid-level QG vertical motion, m/s
        self.dtheta_dry = (self.f0 * self.theta0 / (9.81 * self.dz)) * (dtau - lh)   # K/s without condensation
        self.Tc = self.f0 * self.theta0 / (9.81 * self.dz)            # K per unit tau
        self.adv_theta = -self.Tc * adv                               # K/s, horizontal temperature advection

    # Fronts
    def front_fields(self, smooth=90e3):
        """Fields for front detection (Hewson 1998 thermal front parameter) on the native grid, from the layer-mean
        temperature (thickness incl. the background gradient), Gaussian-smoothed by `smooth` metres."""
        irf = lambda a: _fft.irfft2(a, s=(self.n, self.n))
        ik, il = 1j * self.kx, 1j * self.ky
        flt = np.exp(-0.5 * self.K2 * smooth * smooth)
        th = _fft.rfft2(self.tau) * flt * self.Tc
        gx = irf(ik * th); gy = irf(il * th) - self.dU * self.Tc
        G = np.hypot(gx, gy) + 1e-12
        Gh = _fft.rfft2(G) * flt
        tfp = -(irf(ik * Gh) * gx + irf(il * Gh) * gy) / G
        Th = _fft.rfft2(tfp) * flt
        loc = (irf(ik * Th) * gx + irf(il * Th) * gy) / G
        dT = irf(_fft.rfft2(getattr(self, "dtau", np.zeros_like(self.tau))) * flt) * self.Tc
        return dict(T=irf(th), gx=gx, gy=gy, G=G, tfp=tfp, loc=loc, dTdt=dT)

    # Sampling
    def _bilin(self, a, x, y):
        """Bilinear sample of a periodic (n, n) field at physical x (east), y (north) in metres."""
        gx = np.asarray(x) / self.dx; gy = np.asarray(y) / self.dx
        i0 = np.floor(gx).astype(int); j0 = np.floor(gy).astype(int); fx = gx - i0; fy = gy - j0
        n = self.n; i0 %= n; j0 %= n; i1 = (i0 + 1) % n; j1 = (j0 + 1) % n
        return ((1 - fx) * (1 - fy) * a[j0, i0] + fx * (1 - fy) * a[j0, i1]
                + (1 - fx) * fy * a[j1, i0] + fx * fy * a[j1, i1])

    def surface_pressure(self, x, y, y_ref=None):
        """Surface pressure anomaly (Pa) from psi extrapolated to z=0 (layer centres at dz/2 and 3dz/2), plus the
        background geostrophic gradient of the mean surface wind relative to y_ref."""
        ps = 1.5 * self.psi[1] - 0.5 * self.psi[0]
        s1, s2 = self.S_at(y, 0.5 * self.L if y_ref is None else y_ref)
        return self.rho0 * self.f0 * (self._bilin(ps, x, y) - (1.5 * s2 - 0.5 * s1))

    def sample(self, x, y):
        b = lambda a: float(self._bilin(a, x, y))
        U1, U2 = self.U_at(y); u1 = float(U1 + b(self.uv[0, 0])); v1 = b(self.uv[1, 0])
        u2 = float(U2 + b(self.uv[0, 1])); v2 = b(self.uv[1, 1])
        zs = b(1.5 * self.zeta[1] - 0.5 * self.zeta[0])
        w_ek = float(np.clip(np.sqrt(5.0 / (2 * self.f0)) * zs, -0.03, 0.03))   # Ekman pumping (K = 5 m2/s)
        return dict(t=self.t, u1=u1, v1=v1, u2=u2, v2=v2, ps=float(self.surface_pressure(x, y, y)),
                    theta=b(self.tau) * self.Tc, adv_theta=b(self.adv_theta), w=b(self.w_true), w_ek=w_ek,
                    dtheta=b(self.dtheta_dry), jet=self.jet,
                    zeta_s=zs)

    def mslp_map(self, m=96):
        """Coarse sea-level pressure map (hPa) of the whole outer domain for display (eddies only: the periodic domain
        cannot hold the mean-wind gradient across 8000 km)."""
        s = max(1, self.n // m)
        ps = 1.5 * self.psi[1] - 0.5 * self.psi[0]
        return 1013.25 + self.rho0 * self.f0 * ps[::s, ::s] / 100.0

    def upsampled(self, n2, dt):
        """A copy at higher resolution (spectral zero padding), e.g. after a cheap coarse spin-up."""
        o = Synoptic.__new__(Synoptic); o.__dict__.update(self.__dict__); o.single = False
        Synoptic.__init__(o, n=n2, L=self.L, f0=self.f0, beta=self.beta, lam=1 / np.sqrt(2 * self.F),
                          U1=self.U1_0, U2=self.U2_0, jet_var=self.jet_var, drag_days=1 / (self.r * DAY), rad_days=1 / (self.rr * DAY),
                          moist=self.moist, dt=dt, dz=self.dz, theta0=self.theta0, rho0=self.rho0, seed=0, belt=self.belt, doy=self.doy, ground=self.ground)
        o._jet_ph, o.seed = self._jet_ph, self.seed; k = n2 // self.n; g = self.tm
        for a in (0, 1): g = _halfway(g, a, k)
        o.tm, o.tm_age = g.astype(float), self.tm_age
        n, h = self.n, self.n // 2
        q = np.zeros_like(o.qh)
        q[:, :h, :h + 1] = self.qh[:, :h, :h + 1]
        q[:, n2 - h:, :h + 1] = self.qh[:, n - h:, :h + 1]
        o.qh = q * (n2 * n2) / (n * n); o.t = self.t; o._set_jet(); o._diag(None); o._lh = None
        return o

    def spin_up(self, days, coarse=128, coarse_dt=1800.0):
        """Run `days` at coarse resolution and return the upsampled model (about 10 s for 50 days)."""
        c = Synoptic(n=coarse, L=self.L, f0=self.f0, beta=self.beta, lam=1 / np.sqrt(2 * self.F),
                     U1=self.U1_0, U2=self.U2_0, jet_var=self.jet_var, drag_days=1 / (self.r * DAY), rad_days=1 / (self.rr * DAY),
                     moist=self.moist, dt=coarse_dt, dz=self.dz, theta0=self.theta0, rho0=self.rho0,
                     seed=self.seed, belt=self.belt, doy=self.doy, ground=self.ground)
        c._to_single().advance_to(days * DAY, max_steps=10 ** 7)
        o = c.upsampled(self.n, self.dt); o.t = 0.0; o._set_jet()
        return o

    def rewind(self, sec):
        """Back in time by sec: the same waves, without the friction, cooling and rain that cannot be undone."""
        dt = self.dt; keep = self.r, self.rr, self.moist
        self.r = self.rr = self.moist = 0.0; self._lh = self._gust = None; q = self.qh
        try:
            for _ in range(int(round(sec / dt))):
                vmax = float(np.abs(self.uv).max()) + self.Umax
                k = max(1, int(np.ceil(vmax * dt / (0.9 * self.dx)))); h = -dt / k
                for _ in range(k):
                    a = self._rhs(q); b = self._rhs(q + 0.5 * h * a); c = self._rhs(q + 0.5 * h * b); d = self._rhs(q + h * c)
                    q = (q + h / 6 * (a + 2 * b + 2 * c + d)) * self.filt
                self.t -= dt; self.qh = q; self._set_jet(); self._diag(None)
        finally:
            self.r, self.rr, self.moist = keep
        self._diag(None)

    def coarse_run(self, sec, n2=128, dt=1800.0):
        """sec ahead at low resolution (about 0.25 s a day), for jumps so long that only the kind of weather
        matters."""
        c = Synoptic(n=n2, L=self.L, f0=self.f0, beta=self.beta, lam=1 / np.sqrt(2 * self.F), U1=self.U1_0, U2=self.U2_0,
                     jet_var=self.jet_var, drag_days=1 / (self.r * DAY), rad_days=1 / (self.rr * DAY), moist=self.moist, dt=dt,
                     dz=self.dz, theta0=self.theta0, rho0=self.rho0, seed=self.seed, belt=self.belt, doy=self.doy, ground=self.ground)
        c._jet_ph = self._jet_ph; n, h = self.n, n2 // 2; q = np.zeros_like(c.qh)
        q[:, :h, :h] = self.qh[:, :h, :h]; q[:, n2 - h + 1:, :h] = self.qh[:, n - h + 1:, :h]
        c.qh = q * (n2 * n2) / (n * n); c.t = self.t; k = n // n2; c.tm, c.tm_age = np.array(self.tm[::k, ::k]), self.tm_age; c._set_jet(); c._diag(None); c._lh = None
        c.advance_to(self.t + sec, max_steps=10 ** 7)
        o = c.upsampled(n, self.dt); self.tm, self.tm_age = o.tm, o.tm_age; self.put(o.qh, o.t)

    def put(self, qh, t):
        self.qh = np.asarray(qh).astype(np.complex128); self.t = float(t); self._lh = self._gust = None; self._set_jet(); self._diag(None)

    # Persistence
    def state(self):
        return dict(qh=self.qh, t=np.float64(self.t), tm=self.tm.astype(np.float32), tm_age=np.float64(self.tm_age))

    def load(self, d):
        qh = np.asarray(d["qh"])
        if qh.shape != self.qh.shape or not np.isfinite(qh).all():
            return False
        ok = "tm" in d and np.shape(d["tm"]) == (self.n, self.n)
        self.tm, self.tm_age = (np.array(d["tm"], float), float(d["tm_age"])) if ok else (np.zeros((self.n, self.n)), 20 * DAY)
        self.qh = qh.astype(np.complex128); self.t = float(d["t"]); self._lh = self._gust = None; self._set_jet(); self._diag(None)
        return True
