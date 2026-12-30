"""Makes the copy of Voxy that the mod is compiled against. Usage: prepare_voxy.py VOXY_JAR

Voxy is built with a newer Loom than this project, and Loom refuses such jars. The copy differs only in the Loom
version named in its manifest. It is for compiling only: do not play with it or share it.
"""
import re
import sys
import zipfile
from pathlib import Path

LOOM = "1.14.10"
source = Path(sys.argv[1])
libs = Path(__file__).resolve().parent.parent / "mod" / "libs"
libs.mkdir(exist_ok=True)
target = libs / f"{source.stem}-compile.jar"
with zipfile.ZipFile(source) as old, zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as new:
    for entry in old.infolist():
        data = old.read(entry)
        if entry.filename == "META-INF/MANIFEST.MF":
            data = re.sub(rb"(Fabric-Loom-Version: )[^\r\n]+", rb"\g<1>" + LOOM.encode(), data)
        new.writestr(entry, data)
print("wrote", target)
