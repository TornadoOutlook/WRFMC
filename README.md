# WRFMC

Real weather for Minecraft. A weather model runs on your graphics card, uses the terrain of your world, and sends
its clouds, wind, rain and storms into the game while you play.

This is an unofficial project. It is not affiliated with ArWen, Terrain Diffusion or Mojang.

- [What it does](#what-it-does)
- [Requirements](#requirements)
- [Installation](#installation)
- [Playing](#playing)
- [Commands](#commands)
- [Performance](#performance)
- [Troubleshooting](#troubleshooting)
- [Building the mod](#building-the-mod)
- [How it works](#how-it-works)
- [Contributors](#contributors)
- [Licence](#licence)

## What it does

- **Clouds and sky:** volumetric clouds from the model, fog, whiteouts, and a sky that follows the sun and the haze.
- **Storms:** thunderstorms that grow, move and die, with lightning, hail and gusts.
- **Snow:** snow builds up, drifts in the wind and melts again.
- **Floods:** heavy rain fills low ground, and streams rise in the valleys.
- **Damage:** storms can fell trees, hail breaks glass and crops, and lightning scars what it hits. Each kind can be
  switched off.
- **Your body:** cold, heat, wind, wet clothes and effort matter. Shelter, fire and water help.
- **Large-scale weather:** highs, lows and fronts cross the world, with seasons and climate zones.
- **Tools:** weather maps, soundings, and weather stations that record their readings.

## Requirements

| | |
|---|---|
| Graphics card | NVIDIA. AMD and Intel cards do not work, because the model needs CUDA. |
| System | Windows 10 or 11 ([Installation](#installation) says where WSL2 is needed) |
| Python | 3.12, 3.13 or 3.14, where the sidecar runs |
| Minecraft | 1.21.11 with Fabric, single player |
| Weather model | [ArWen 3.1.4](https://github.com/recastsystems/arwen/releases/tag/v3.1.4), exactly this version |

The weather model picks a quality that fits your graphics card (**Auto**, the default):

| Card | Quality | Inner domain | Cells there | Graphics memory of the model | Speed |
|---|---|---|---|---|---|
| 24 GB and more | Full | 51 km | 200 m | 10.2 GB | 17 x |
| 10 to 16 GB | Balanced | 30 km | 200 m | 2.9 GB | 71 x |
| 8 GB | Compact | 43 km | 300 m | 2.9 GB | 101 x |
| 6 GB | Small | 34 km | 300 m | 2.1 GB | 126 x |
| any, when nothing else keeps up | Light | 48 km | 400 m | 2.2 GB | 173 x |

Speed is how many times faster than real time the model runs with the whole card for itself, measured on an RTX 5070 Ti.
The default mode needs 24, and the game gets 40 % of the card: Full does not keep up with it on that card. In the mode
`realtime` it does, and there Auto takes it from 16 GB on. The memory is the most that was seen, also after a teleport.
Minecraft and Terrain Diffusion need graphics memory on top. The 8 and 6 GB settings were measured on that card with the
rest of its memory blocked, not on real 6 or 8 GB cards: please report how they do.

## Installation

There are two parts. The **sidecar** runs the weather model in WSL, and the **mod** shows the weather in Minecraft.

### 1. The sidecar

In a WSL terminal, download this project and go into its folder. Then install
[ArWen 3.1.4](https://github.com/recastsystems/arwen/releases/tag/v3.1.4) into a Python
environment there. The second command downloads it for you:

```bash
python3 -m venv .venv
```

```bash
.venv/bin/pip install -r requirements.txt
```

This takes about 4 GB of disk space. `requirements.txt` holds the versions this project was tested with.

### 2. The mod

**With the modpack:** download the `.mrpack` file from the releases page and open it in the Modrinth App. It installs
WRFMC and downloads the other mods, including Terrain Diffusion, Sodium and Voxy.

**By hand:** put `WRFMC-1.0.2.jar` and [Fabric API](https://modrinth.com/mod/fabric-api) into your `mods`
folder. [Terrain Diffusion](https://modrinth.com/mod/terrain-diffusion) is strongly recommended, because its
realistic mountains and valleys are what the weather is made for.

## Playing

1. Start the sidecar and leave the terminal open:

   ```bash
   ./run-sidecar.sh
   ```

2. Start Minecraft and open a world. With Terrain Diffusion installed, you can pick the world type **ArWen**, which
   has continents, climate zones and a latitude of your choice.
3. Minecraft may warn about experimental settings when you open such a world. That is normal for custom terrain.
4. Wait until the chat says that the model is running. The very first start takes longest: it downloads about 100 MB of
   ready-made programs for your graphics card.

| Key | Action |
|---|---|
| `M` | Weather map |
| `F7` | Show how fast the model runs |
| not set | Weather settings, also reachable through Mod Menu |

Some other map mods also open with `M`. The first time you start the game with both, WRFMC keeps `M` and moves
Xaero's World Map to `[`. Other mods lose that shortcut and can get a new key under Options → Controls. Keys you have
set yourself are never changed.

The weather station is in the creative inventory. Place one and right-click it to see its readings.

The weather of each world is saved in `sidecar/state` when you leave it, and continues when you come back.

## Commands

| Command | What it does |
|---|---|
| `/arwen status` | Shows what the model is doing |
| `/arwen restart` | Starts new weather |
| `/arwen date <date>` | Sets the date: `2026-07-15`, `summer`, or `now` for today |
| `/arwen time <time>` | Sets the time: `14:30`, `sunrise`, `noon`, `sunset` or `midnight` |
| `/arwen mode day1h` | One day of weather per hour (default) |
| `/arwen mode realtime` | Weather at the speed of real life |
| `/arwen domain fixed` | Keeps the weather domain where you stand |
| `/arwen domain follow` | Lets the weather domain follow you again |
| `/arwen body` | Shows your body temperature and what affects it |

`restart` and `domain` need cheats. In a world open to LAN, only the host and operators can change the date, time and mode. With cheats on, `/arwen snow`, `flood`, `hail`, `blow`, `wind` and `strike` create weather for testing.

## Performance

On **Auto** the weather goes one quality down by itself when it stays far behind, and says so in the chat. It remembers that for
your card; set another quality once, then Auto again, to let it try anew. If it still falls
behind (`F7`), or the game stutters, try these in the settings, in this order:

1. **Model → Weather quality:** Compact, Small or Light.
2. **Clouds & sky → Cloud resolution:** Very low (the default is Low, 35%).
3. **Model → Outer and inner domain:** smaller.

Changes on the Climate and Model tabs take effect with **Apply**.

The weather takes at most 60 % of the graphics card's time, the game gets the rest. Another share can be set when the sidecar
is started, for example 80 % with `./run-sidecar.sh --gpu-duty 0.8`.

## Troubleshooting

**The game has no ArWen weather.** Check that the sidecar is running and says `listening on 127.0.0.1:25599`. The mod
connects by itself, also when the sidecar is started later.

**The sidecar stops with an error about `gpuwm`.** Check the version with `.venv/bin/pip show gpuwm`. It has to be
3.1.4, because the sidecar adjusts parts of ArWen that other versions may have changed.

**The sidecar runs on another computer.** Start it with `--host 0.0.0.0` and add `-Darwen.host=ADDRESS` to
Minecraft's Java arguments. The connection has no password or encryption, so only do this in a network you trust.

**The chat says that the weather waits.** The game and other programs left less than 2.7 GB of graphics memory, too little
for the smallest quality. Close other programs that use the graphics card, or lower the view distance. The weather starts
by itself when there is room.

**The chat says that another quality was taken.** The one you chose does not fit into the graphics memory that is free.
Close other programs that use the graphics card and set the quality again.

**The weather stands still for minutes after the very first start.** The ready-made programs for your graphics card could not be
downloaded, and are being built. This happens once and took about two minutes on a fast PC. Later starts skip it.

## Building the mod

You need JDK 21 or newer. Two optional mods are needed to compile, and you have to download them yourself:

1. Put [Mod Menu 17.0.1](https://modrinth.com/mod/modmenu) into `mod/libs`.
2. Download [Voxy 0.2.16-beta](https://modrinth.com/mod/voxy) and prepare a copy to compile against:

   ```bash
   python3 tools/prepare_voxy.py path/to/voxy.jar
   ```

3. Build:

   ```bash
   cd mod && ./gradlew build
   ```

The mod is then in `mod/build/libs`. To make the modpack as well, run this in the project folder:

```bash
python3 tools/build_modpack.py
```

## How it works

```
Minecraft + mod  <── TCP, port 25599 ──>  sidecar  ──>  ArWen on the graphics card
```

The mod sends the player's position and, on request, the height, biomes and climate of the terrain. The sidecar
builds a coarse outer and a fine inner domain over it, by default 154 km and 51 km wide in the model. Around them, a
simpler model of the whole region moves highs, lows and fronts. Every few seconds the sidecar sends back the clouds,
wind, rain and temperatures.

| Folder | Contents |
|---|---|
| `mod` | The Fabric mod |
| `sidecar` | The Python program that runs the weather model |
| `modpack` | List of mods and settings for the modpack |
| `tools` | Scripts that made the sounds and textures, and that build the modpack |

All sounds are synthesised and all textures drawn by the scripts in `tools`.

## Contributors

- [TornadoOutlook](https://github.com/TornadoOutlook): idea, direction and play testing
- [Claude](https://github.com/claude) by Anthropic: code

## Licence

[MIT](LICENSE). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the projects this one builds on.
