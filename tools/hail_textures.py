"""Draws the hail layer and hailstone textures. Usage: hail_textures.py [OUTDIR]"""
import os, sys
import numpy as np
from PIL import Image

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "mod/src/client/resources/assets/arwenweather/textures/block")
rng = np.random.default_rng(7)
L = np.array([-0.45, -0.55, 0.70]); L /= np.linalg.norm(L)


def stone(nx, ny, nz, r):
    """Colour of a stone's surface point (normal), radius r in px."""
    diff = np.clip(nx * L[0] + ny * L[1] + nz * L[2], 0, 1)
    rim = np.clip(1 - nz, 0, 1)
    core = np.array([0.66, 0.73, 0.80])
    shell = np.array([0.93, 0.95, 0.98])
    c = core[None] * (1 - rim[..., None] ** 0.7) + shell[None] * rim[..., None] ** 0.7
    c = c * (0.55 + 0.5 * diff[..., None])
    h = np.clip(nx * L[0] + ny * L[1] + nz * L[2], 0, 1) ** 24
    return np.clip(c + 0.45 * h[..., None], 0, 1)


def cover(n=32):
    img = np.zeros((n, n, 3)); zb = np.full((n, n), -1e9)
    gap = np.array([0.30, 0.32, 0.33])
    yy, xx = np.mgrid[0:n, 0:n] + 0.5
    img[:] = gap * (0.85 + 0.3 * rng.random((n, n)))[..., None]
    # dart-throw stones, big first, wrapped so the tile repeats
    placed = []
    for r0 in [3.4] * 8 + [2.7] * 20 + [2.0] * 45 + [1.5] * 90:
        for _ in range(40):
            cx, cy = rng.random(2) * n
            r = r0 * (0.85 + 0.3 * rng.random())
            ok = all(min(np.hypot(*(((np.array([cx, cy]) - p[:2] + n / 2) % n) - n / 2)), 99) > (r + p[2]) * 0.82 for p in placed)
            if ok: placed.append((cx, cy, r)); break
    for cx, cy, r in placed:
        dx = ((xx - cx + n / 2) % n) - n / 2; dy = ((yy - cy + n / 2) % n) - n / 2
        q = (dx * dx + dy * dy) / (r * r)
        m = q < 1
        nz = np.sqrt(np.clip(1 - q, 0, 1)); h = r * nz          # height of the stone's top surface
        m &= h > zb
        col = stone(dx / r, dy / r, nz, r)
        img[m] = col[m]; zb[m] = h[m]
    # contact shadow: darken gap pixels next to stones (lower right of each)
    sh = np.roll(np.roll(zb > -1e9, 1, 0), 1, 1) & ~(zb > -1e9)
    img[sh] *= 0.75
    return img


def particle(n=16):
    yy, xx = np.mgrid[0:n, 0:n] + 0.5
    r = n / 2 - 1; dx = (xx - n / 2) / r; dy = (yy - n / 2) / r
    q = dx * dx + dy * dy
    nz = np.sqrt(np.clip(1 - q, 0, 1))
    c = stone(dx, dy, nz, r)
    a = np.clip((1 - q) * 6, 0, 1)
    return np.concatenate([c, a[..., None]], -1)


Image.fromarray((cover() * 255 + 0.5).astype(np.uint8)).convert("RGBA").save(f"{OUT}/hail.png")
Image.fromarray((particle() * 255 + 0.5).astype(np.uint8), "RGBA").save(f"{OUT}/hail_stone.png")
print("written", OUT)
