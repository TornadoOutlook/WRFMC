"""Stand-in for the mod: a synthetic world and a player flying east. Logs what the sidecar sends."""
import argparse, json, socket, threading, time
import numpy as np
from protocol import Conn, decode_json, decode_binary, HELLO, TERRAIN_REQ, TERRAIN, PLAYER, TIME, FIELDS, STATUS, BYE, CONFIG

BIOMES = [dict(name="minecraft:ocean", temp=0.5, downfall=0.5), dict(name="minecraft:plains", temp=0.8, downfall=0.4),
          dict(name="minecraft:forest", temp=0.7, downfall=0.8), dict(name="minecraft:stony_peaks", temp=1.0, downfall=0.3),
          dict(name="minecraft:snowy_slopes", temp=-0.3, downfall=0.9), dict(name="minecraft:river", temp=0.5, downfall=0.5)]


def world(x, z):
    """Tectonic-ish heights in blocks: sea 63, peaks ~500."""
    h = 0.0
    for k, (a, l, px, pz) in enumerate([(160, 9000, 0.3, 1.1), (90, 4100, 2.0, 0.4), (45, 1700, 4.1, 2.2), (20, 700, 1.3, 5.0)]):
        h += a * np.sin(x / l * 2 * np.pi + px + 0.7 * np.sin(z / (1.3 * l))) * np.cos(z / (0.9 * l) * 2 * np.pi + pz)
    h = 63 + 90 + h
    y = np.clip(h, 30, 560).astype(np.int16)
    surf = np.maximum(y, 63).astype(np.int16)
    biome = np.where(surf > y, 0, np.where(y < 120, 1, np.where(y < 260, 2, np.where(y < 380, 3, 4)))).astype(np.uint16)
    return y, surf, biome


def main():
    ap = argparse.ArgumentParser(); ap.add_argument("--mode", default="day1h"); ap.add_argument("--speed", type=float, default=30.0)
    ap.add_argument("--seconds", type=float, default=180); ap.add_argument("--port", type=int, default=25599)
    ap.add_argument("--switch-at", type=float, default=-1); ap.add_argument("--teleport-at", type=float, default=-1)
    ap.add_argument("--env", default="", help="JSON env object sent in HELLO"); ap.add_argument("--env2", default="", help="JSON env sent as CONFIG at --env-at")
    ap.add_argument("--env-at", type=float, default=-1)
    a = ap.parse_args()
    s = socket.create_connection(("127.0.0.1", a.port)); c = Conn(s)
    c.send_json(HELLO, dict(mode=a.mode, seed=12345, sea_level=63, version="fake", **({"env": json.loads(a.env)} if a.env else {})))
    pos = dict(x=1000.0, y=120.0, z=-500.0, dim="minecraft:overworld"); t0 = time.time(); stats = dict(fields=0, bytes=0)

    def player_loop():
        last = time.time()
        while time.time() - t0 < a.seconds:
            now = time.time(); pos["x"] += a.speed * (now - last); last = now
            if 0 <= a.teleport_at <= now - t0 and not pos.get("tp"):
                pos["x"] += 60000; pos["tp"] = True
            c.send_json(PLAYER, {k: pos[k] for k in ("x", "y", "z", "dim")}); time.sleep(1.0)
            if 0 <= a.switch_at <= now - t0 and not pos.get("sw"):
                c.send_json(CONFIG, dict(mode="realtime" if a.mode == "day1h" else "day1h")); pos["sw"] = True
            if 0 <= a.env_at <= now - t0 and a.env2 and not pos.get("ev"):
                c.send_json(CONFIG, dict(env=json.loads(a.env2))); pos["ev"] = True
        c.send_json(BYE, {}); s.shutdown(socket.SHUT_WR)
    threading.Thread(target=player_loop, daemon=True).start()
    try:
        while True:
            typ, p = c.read(); el = time.time() - t0
            if typ == TERRAIN_REQ:
                r = decode_json(p); n, sub = r["n"] * r["sub"], r["sub"]; step = r["dx"] / sub; tt = time.perf_counter()
                xs = r["x0"] + (np.arange(n) + 0.5) * step; zs = r["z0"] + (np.arange(n) + 0.5) * step
                X, Z = np.meshgrid(xs, zs)
                g, sf, b = world(X, Z)
                c.send_binary(TERRAIN, dict(id=r["id"], n=r["n"], sub=sub, biomes=BIOMES, ms=round((time.perf_counter() - tt) * 1e3)),
                              [("ground", g), ("surface", sf), ("biome", b)])
                print(f"{el:6.1f} TERRAIN_REQ {r}", flush=True)
            elif typ == STATUS:
                print(f"{el:6.1f} STATUS {decode_json(p)}", flush=True)
            elif typ == TIME:
                stats["time"] = decode_json(p)
            elif typ == FIELDS:
                head, arr = decode_binary(p); stats["fields"] += 1; stats["bytes"] += len(p)
                if stats["fields"] % 10 == 1:
                    d2 = [d for d in head["domains"] if d["grid"] == 2]
                    summ = {k: (round(float(np.nanmin(v)), 2), round(float(np.nanmax(v)), 2)) for k, v in arr.items() if k.startswith("2:")}
                    cov = float(np.nanmean(arr["2:cover"])) if "2:cover" in arr else None
                    print(f"{el:6.1f} FIELDS t={head['t']:.0f}s inner={d2} cover_mean={cov:.3f} {summ} TIME={stats.get('time')}", flush=True)
    except ConnectionError as e:
        print("closed:", e)
    print("frames", stats)


if __name__ == "__main__":
    main()
