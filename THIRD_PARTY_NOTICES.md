# Third-party notices

## Terrain Diffusion

The noise settings of the world type "ArWen"
(`mod/src/main/resources/resourcepacks/arwen_world/data/arwenweather/worldgen/noise_settings/arwen.json`)
and the configuration file in `modpack/overrides/config` are based on files from
[Terrain Diffusion](https://modrinth.com/mod/terrain-diffusion), which is published under the MIT License.

```
Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## ArWen

The sidecar runs [ArWen](https://github.com/recastsystems/arwen) (Python package `gpuwm`), published under the
Apache License 2.0. ArWen is installed separately; none of its files are included here. While it runs, the sidecar
replaces some of ArWen's functions in memory (`sidecar/fastpatch.py`, `sidecar/sidecar.py`).

## Voxy and Mod Menu

The mod is compiled against [Voxy](https://modrinth.com/mod/voxy) (all rights reserved) and
[Mod Menu](https://modrinth.com/mod/modmenu) (MIT). Neither is included. The modpack only links to the mods on
Modrinth, and each keeps its own licence.

## Map colours

The colour scales of the weather maps in `Bars.java` follow those of the maps on
[Pivotal Weather](https://www.pivotalweather.com).
