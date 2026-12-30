"""Precipitation since the world's first weather, stored by place in tiles, so that it survives moved domains,
rebuilds and restarts."""
import os
import numpy as np

T = 64                                    # cells per side of a tile
CAP = 4096


class RainSum:
    def __init__(self, path=None, log=print):
        self.path, self.log = path, log
        self.lv = {}
        self.dirty = False
        self.load()

    # rows of the model run north from the south edge zs (z south, m); here j counts cells southward: j = floor(z / d)
    def put(self, level, tot, x0, zs, d):
        """tot[row, col] of a grid with west edge x0 and south edge zs."""
        L = self._level(level, d); a = np.asarray(tot, np.float32)[::-1]
        i0 = int(round(x0 / d)); j0 = int(round(zs / d)) - a.shape[0]
        for tj in range(j0 // T, (j0 + a.shape[0] - 1) // T + 1):
            for ti in range(i0 // T, (i0 + a.shape[1] - 1) // T + 1):
                t = L.pop((ti, tj), None)
                if t is None:
                    t = np.full((T, T), np.nan, np.float32)
                r0, r1 = max(j0, tj * T), min(j0 + a.shape[0], (tj + 1) * T); c0, c1 = max(i0, ti * T), min(i0 + a.shape[1], (ti + 1) * T)
                s = a[r0 - j0:r1 - j0, c0 - i0:c1 - i0]; ok = np.isfinite(s)
                t[r0 - tj * T:r1 - tj * T, c0 - ti * T:c1 - ti * T][ok] = s[ok]
                L[(ti, tj)] = t
        while len(L) > CAP:
            L.pop(next(iter(L)))
        self.dirty = True

    def get(self, level, x0, zs, d, ny, nx):
        """The same for a grid, 0 where nothing is known."""
        out = np.zeros((ny, nx), np.float32); e = self.lv.get(level)
        if e is None or abs(e["d"] - d) > 1e-3 * d:
            return out
        i0 = int(round(x0 / d)); j0 = int(round(zs / d)) - ny
        for tj in range(j0 // T, (j0 + ny - 1) // T + 1):
            for ti in range(i0 // T, (i0 + nx - 1) // T + 1):
                t = e["t"].get((ti, tj))
                if t is None:
                    continue
                r0, r1 = max(j0, tj * T), min(j0 + ny, (tj + 1) * T); c0, c1 = max(i0, ti * T), min(i0 + nx, (ti + 1) * T)
                out[r0 - j0:r1 - j0, c0 - i0:c1 - i0] = np.nan_to_num(t[r0 - tj * T:r1 - tj * T, c0 - ti * T:c1 - ti * T])
        return out[::-1].copy()

    def clear(self):
        self.lv = {}; self.dirty = True
        self.save()

    def _level(self, level, d):
        e = self.lv.get(level)
        if e is None or abs(e["d"] - d) > 1e-3 * d:
            e = self.lv[level] = dict(d=float(d), t={})
        return e["t"]

    def save(self):
        if not self.path or not self.dirty:
            return
        try:
            arr = {}
            for n, e in self.lv.items():
                if e["t"]:
                    arr[f"d{n}"] = np.float64(e["d"]); arr[f"k{n}"] = np.array(list(e["t"]), np.int64)
                    arr[f"t{n}"] = np.round(np.stack(list(e["t"].values())) * 32) / 32           # 1/32 mm packs well
            os.makedirs(os.path.dirname(self.path), exist_ok=True)
            tmp = self.path + ".tmp.npz"
            np.savez_compressed(tmp, **arr); os.replace(tmp, self.path); self.dirty = False
        except Exception as e:
            self.log(f"precipitation sum: could not be saved ({e!r})")

    def load(self):
        if not self.path or not os.path.exists(self.path):
            return
        try:
            with np.load(self.path, allow_pickle=False) as z:
                for n in (int(k[1:]) for k in z.files if k[0] == "d"):
                    t = z[f"t{n}"]
                    self.lv[n] = dict(d=float(z[f"d{n}"]), t={(int(a), int(b)): t[i].copy() for i, (a, b) in enumerate(z[f"k{n}"])})
            self.log(f"precipitation sum loaded ({sum(len(e['t']) for e in self.lv.values())} tiles)")
        except Exception as e:
            self.log(f"precipitation sum: {self.path} not readable ({e!r}), starts at 0"); self.lv = {}
