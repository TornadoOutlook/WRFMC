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
| Weather model | [ArWen 3.0.4](https://github.com/recastsystems/arwen/releases/tag/v3.0.4), exactly this version |

The weather model alone takes about 4 GB of graphics memory on the Light setting and 9.5 GB on Full. Minecraft and
Terrain Diffusion need more on top. A card with 12 GB is an estimated minimum: so far the project has only been
tested on an RTX 5090.

## Installation

There are two parts. The **sidecar** runs the weather model, in Windows itself or in WSL, and the **mod** shows the weather
in Minecraft.

### 1. The sidecar

#### In Windows, without WSL

Install Python from [python.org](https://www.python.org/downloads/), download this project, unpack it and
double-click `install-sidecar.bat`. It puts ArWen and NVIDIA's libraries into the folder `.venv` beside it. Then go on
with the mod. Windows may warn of a file from the internet ("Windows protected your PC"): choose *More info*, then
*Run anyway*.

This way is new and was tested on one PC (Windows 11, RTX 3080), without Minecraft: please report how it goes.

#### With WSL2

In a WSL terminal, download this project and go into its folder. Then install
[ArWen 3.0.4](https://github.com/recastsystems/arwen/releases/tag/v3.0.4) into a Python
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

1. Start the sidecar and leave its window open. In Windows, double-click `run-sidecar.bat`; in WSL:

   ```bash
   ./run-sidecar.sh
   ```

2. Start Minecraft and open a world. With Terrain Diffusion installed, you can pick the world type **ArWen**, which
   has continents, climate zones and a latitude of your choice.
3. Minecraft may warn about experimental settings when you open such a world. That is normal for custom terrain.
4. Wait until the chat says that the model is running. The very first start takes longest: the weather then stands still
   for a few minutes while programs for your graphics card are built.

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

If the weather falls behind (`F7`), try these in the settings, in this order:

1. **Model → Weather quality:** Balanced or Light.
2. **Clouds & sky → Cloud resolution:** Very low (the default is Low, 35%).
3. **Model → Outer and inner domain:** smaller.

Changes on the Climate and Model tabs take effect with **Apply**.

## Troubleshooting

**The game has no ArWen weather.** Check that the sidecar is running and says `listening on 127.0.0.1:25599`. The mod
connects by itself, also when the sidecar is started later.

**The sidecar stops with an error about `gpuwm`.** Check the version with `.venv/bin/pip show gpuwm`. It has to be
3.0.4, because the sidecar adjusts parts of ArWen that other versions may have changed.

**The sidecar runs on another computer.** Start it with `--host 0.0.0.0` and add `-Darwen.host=ADDRESS` to
Minecraft's Java arguments. The connection has no password or encryption, so only do this in a network you trust.

**The weather stands still after the very first start.** Your graphics card's programs are being built. This happens
once and took about two minutes on a fast PC. Later starts skip it.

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
