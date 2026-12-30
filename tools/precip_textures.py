"""Draws the rain and snow textures: 128 px per block, 4 blocks tall, tiling both ways. Usage:
precip_textures.py OUTDIR"""
import sys, os, numpy as np
from PIL import Image
W, H = 128, 512
OUT = sys.argv[1]

def canvas(): return np.zeros((H, W), np.float32)

def stamp(a, cx, cy, sx, sy, amp):
    """Wrapped anisotropic gaussian, max-combined."""
    rx, ry = int(3 * sx) + 2, int(3 * sy) + 2
    xs = np.arange(int(cx) - rx, int(cx) + rx + 1); ys = np.arange(int(cy) - ry, int(cy) + ry + 1)
    gx = np.exp(-0.5 * ((xs + 0.5 - cx) / sx) ** 2); gy = np.exp(-0.5 * ((ys + 0.5 - cy) / sy) ** 2)
    blk = amp * gy[:, None] * gx[None, :]
    sub = a[np.ix_(ys % H, xs % W)]
    a[np.ix_(ys % H, xs % W)] = np.maximum(sub, blk)

def streak(a, cx, cy, length, width, amp):
    """Vertical streak, head (bottom, +y) brightest, tail fading up; sub-pixel x, soft ends."""
    ys = np.arange(int(cy - length) - 2, int(cy) + 3)
    t = (cy - (ys + 0.5)) / length
    prof = np.where(t < 0, np.exp(-(t * length / 1.2) ** 2), np.clip(1 - t, 0, 1) ** 0.8)
    xs = np.arange(int(cx) - 3, int(cx) + 4)
    gx = np.exp(-0.5 * ((xs + 0.5 - cx) / (0.45 * width)) ** 2)
    blk = amp * prof[:, None] * gx[None, :]
    sub = a[np.ix_(ys % H, xs % W)]
    a[np.ix_(ys % H, xs % W)] = np.maximum(sub, blk)

def save(name, a, gamma=1.0):
    a = np.clip(a, 0, 1) ** gamma
    img = np.zeros((H, W, 4), np.uint8); img[..., :3] = 255; img[..., 3] = (a * 255 + 0.5).astype(np.uint8)
    Image.fromarray(img, "RGBA").save(os.path.join(OUT, name + ".png"))
    open(os.path.join(OUT, name + ".png.mcmeta"), "w").write('{"texture":{"blur":true}}\n')

def rain(name, seed, n, lmin, lmax, wmin, wmax, amin, amax):
    r = np.random.default_rng(seed); a = canvas()
    for _ in range(n):
        streak(a, r.uniform(0, W), r.uniform(0, H), r.uniform(lmin, lmax), r.uniform(wmin, wmax), r.uniform(amin, amax))
    save(name, a)

rain("rain_drizzle", 1, 420, 5, 11, 0.9, 1.2, 0.25, 0.5)
rain("rain_light", 2, 110, 18, 30, 1.0, 1.5, 0.45, 0.75)
rain("rain_heavy", 3, 170, 30, 48, 1.3, 2.4, 0.55, 0.9)

# torrential sheet: streaky low-alpha veil, smooth in x (2-12 px stripes), long in y
r = np.random.default_rng(4); a = canvas()
for _ in range(900):
    streak(a, r.uniform(0, W), r.uniform(0, H), r.uniform(60, 160), r.uniform(2.5, 7), r.uniform(0.10, 0.30))
xs = np.arange(W); band = 0.6 + 0.4 * np.sin(2 * np.pi * (xs / W * 3 + 0.2)) * np.sin(2 * np.pi * xs / W * 5 + 1)
save("rain_sheet", a * band[None, :])

# sleet: small icy pellets with a short tail
r = np.random.default_rng(5); a = canvas()
for _ in range(90):
    x, y = r.uniform(0, W), r.uniform(0, H)
    streak(a, x, y, r.uniform(5, 10), 1.6, 0.45); stamp(a, x, y, 1.1, 1.1, r.uniform(0.75, 0.95))
save("sleet", a)

# hail: hard, bright pellets (sharp-edged discs, not soft blobs) with a thin fast streak above
def pellet(a, cx, cy, rad, amp):
    """Solid disc with a one-pixel anti-aliased edge, max-combined."""
    R = int(rad) + 2
    xs = np.arange(int(cx) - R, int(cx) + R + 1); ys = np.arange(int(cy) - R, int(cy) + R + 1)
    d = np.hypot(xs[None, :] + 0.5 - cx, ys[:, None] + 0.5 - cy)
    blk = amp * np.clip(rad + 0.5 - d, 0, 1)
    sub = a[np.ix_(ys % H, xs % W)]
    a[np.ix_(ys % H, xs % W)] = np.maximum(sub, blk)
r = np.random.default_rng(6); a = canvas()
for _ in range(60):
    x, y, s = r.uniform(0, W), r.uniform(0, H), r.uniform(0.9, 2.0)
    streak(a, x, y, r.uniform(14, 26), 0.9 * s, 0.30); pellet(a, x, y, s, 1.0)
save("hail", a)

# fine dry snow / diamond dust: many tiny dots
r = np.random.default_rng(7); a = canvas()
for _ in range(520):
    s = r.uniform(0.5, 0.9); stamp(a, r.uniform(0, W), r.uniform(0, H), s, s, r.uniform(0.45, 0.95))
save("snow_fine", a)

# ordinary flakes: 3-5 px, slightly irregular (2-3 blobs)
def flakes(name, seed, n, smin, smax, parts, amin, amax, spread, hard=0.0):
    r = np.random.default_rng(seed); a = canvas()
    for _ in range(n):
        x, y, s, am = r.uniform(0, W), r.uniform(0, H), r.uniform(smin, smax), r.uniform(amin, amax)
        for _p in range(r.integers(parts[0], parts[1] + 1)):
            stamp(a, x + r.normal(0, spread * s), y + r.normal(0, spread * s), s * r.uniform(0.6, 1.0), s * r.uniform(0.6, 1.0), am)
    if hard:
        a = np.clip((a - 0.12) * (1 + hard * 2.5), 0, 1)
    save(name, a)

flakes("snow_flake", 8, 140, 1.0, 1.7, (2, 3), 0.7, 1.0, 0.5, 0.4)
flakes("snow_big", 9, 55, 1.4, 2.4, (3, 6), 0.8, 1.0, 0.8, 1.0)

# blizzard: dense fine grains (they stretch into streaks along the slanted columns)
r = np.random.default_rng(10); a = canvas()
for _ in range(700):
    stamp(a, r.uniform(0, W), r.uniform(0, H), r.uniform(0.5, 0.8), r.uniform(0.8, 2.0), r.uniform(0.4, 0.9))
save("snow_blizzard", a)

# drifting snow veil for blizzards: big soft low-alpha puffs
r = np.random.default_rng(11); a = canvas()
for _ in range(120):
    s = r.uniform(6, 18); stamp(a, r.uniform(0, W), r.uniform(0, H), s, s * r.uniform(1, 2.5), r.uniform(0.12, 0.3))
save("snow_veil", a)
print("ok")
