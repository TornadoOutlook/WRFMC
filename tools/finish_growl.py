"""Evens out the loudness of gen_growl.py's files and lets them fade. Usage: finish_growl.py INDIR OUTDIR"""
import sys, subprocess
from concurrent.futures import ProcessPoolExecutor
import numpy as np
from scipy.ndimage import gaussian_filter1d
import gen_thunder_sounds as G, gen_thunder3 as T, gen_growl as L
def one(a):
    c, i = a; G.OUT = sys.argv[2]
    y = np.frombuffer(subprocess.run(["ffmpeg", "-v", "error", "-i", f"{sys.argv[1]}/thunder_{c}{i}.ogg", "-ar", str(G.SR), "-f", "f32le", "-"], capture_output=True).stdout, np.float32).astype(float)
    n = int(.05 * G.SR); m = len(y) // n; e = np.sqrt((y[:m * n].reshape(m, n) ** 2).mean(1)) + 1e-5
    s = np.log(gaussian_filter1d(e, 6)); w = gaussian_filter1d(e, 50); g = np.clip(.45 * (s - np.log(w)), -.8, .5) - np.linspace(0, 1, m) * (9 if c == "growl" else 7) / 8.686
    y *= np.exp(np.interp(np.arange(len(y)), (np.arange(m) + .5) * n, g))
    y = T.level(y, L.CL[c][1], 9); G.write(f"thunder_{c}{i}", y); G.write(f"thunder_{c}_in{i}", T.inside(y, np.random.default_rng(i))); return c, i, G.loudness(y)
if __name__ == "__main__":
    with ProcessPoolExecutor(6) as ex:
        for r in ex.map(one, [(c, i) for c in L.CL for i in range(1, 7)]): print("%s%d %.1f dB" % r, end="  ", flush=True)
