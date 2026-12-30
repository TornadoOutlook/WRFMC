"""Minecraft biomes to MODIS-IGBP land use, soil and vegetation. Works by keywords in the biome name, so
modded biomes map too."""
import numpy as np

# (keywords, ivgtyp, isltyp, vegfra %, soil moisture)
RULES = [
    (("frozen_ocean", "deep_frozen"), 15, 16, 0, 0.30),
    (("ocean", "river", "lake", "beach_water"), 17, 14, 0, 1.0),
    (("ice_spikes", "frozen_peaks", "jagged_peaks", "glacier", "snowy_slopes", "ice"), 15, 16, 0, 0.30),
    (("stony_peaks", "stony_shore", "windswept_gravelly", "peaks", "stone", "cliff"), 16, 16, 3, 0.15),
    (("desert", "dune"), 16, 1, 2, 0.06),
    (("badlands", "mesa"), 7, 3, 10, 0.08),
    (("beach", "shore"), 16, 1, 2, 0.12),
    (("mangrove", "swamp", "marsh", "bog", "wetland"), 11, 12, 70, 0.45),
    (("jungle", "rainforest", "tropical"), 2, 9, 90, 0.38),
    (("dark_forest", "birch", "flower_forest", "old_growth_birch"), 4, 6, 80, 0.30),
    (("taiga", "pine", "spruce", "grove", "boreal", "conifer", "redwood"), 1, 4, 75, 0.28),
    (("cherry", "forest", "woods", "woodland"), 5, 6, 80, 0.30),
    (("savanna", "shrub", "steppe", "dry"), 9, 3, 30, 0.12),
    (("snowy", "tundra", "cold", "frozen"), 15, 4, 0, 0.30),
    (("meadow", "plains", "field", "prairie", "grass", "sunflower", "mushroom"), 10, 6, 60, 0.25),
    (("windswept", "hill", "highland", "mountain"), 10, 4, 40, 0.20),
]
DEFAULT = (10, 6, 50, 0.25)


def classify(name, temp=None):
    n = name.split(":")[-1].lower()
    if n == "grove" and temp is not None and temp > 1: n = "savanna"
    for keys, *vals in RULES:
        if any(k in n for k in keys):
            return tuple(vals)
    return DEFAULT


def table(biomes):
    """biomes: list of dicts {name, temp, downfall} -> arrays indexed by biome id."""
    cls = [classify(b["name"], b.get("temp")) for b in biomes]
    return dict(ivg=np.array([c[0] for c in cls]), isl=np.array([c[1] for c in cls]),
                veg=np.array([c[2] for c in cls], float), smois=np.array([c[3] for c in cls], float),
                temp=np.array([float(b.get("temp", 0.8)) for b in biomes]),
                wet=np.array([float(b.get("downfall", 0.4)) for b in biomes]))


def mc_temp_to_kelvin(t):
    """Minecraft biome temperature -> near-surface air K at the biome's own height (no seasons in MC, so a mild
    'summer-ish' mean): frozen peaks -22 C, snowy plains -10, taiga 0, ocean 10, forest 16, plains 19, jungle 26,
    desert/savanna/badlands 33."""
    mc = [-0.7, -0.5, 0.0, 0.25, 0.5, 0.7, 0.8, 0.95, 2.0]
    tc = [-22., -18., -10., 0., 10., 16., 19., 26., 33.]
    return 273.15 + np.interp(np.asarray(t, float), mc, tc)
