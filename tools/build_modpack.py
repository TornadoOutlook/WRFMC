"""Packs the built mod and the list of mods it is played with into dist/WRFMC-VERSION.mrpack.

The other mods are not in the file: launchers download them from Modrinth, as listed in modpack/modrinth.index.json.
"""
import json
import zipfile
from pathlib import Path

root = Path(__file__).resolve().parent.parent
index = json.loads((root / "modpack/modrinth.index.json").read_text())
version = index["versionId"]
jar = root / f"mod/build/libs/WRFMC-{version}.jar"
overrides = root / "modpack/overrides"
target = root / f"dist/WRFMC-{version}.mrpack"
target.parent.mkdir(exist_ok=True)
with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as pack:
    pack.writestr("modrinth.index.json", json.dumps(index, indent=2))
    pack.write(jar, f"overrides/mods/{jar.name}")
    for file in sorted(overrides.rglob("*")):
        if file.is_file():
            pack.write(file, f"overrides/{file.relative_to(overrides).as_posix()}")
print("wrote", target)
