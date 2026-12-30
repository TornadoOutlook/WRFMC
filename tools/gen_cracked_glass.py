#!/usr/bin/env python3
"""Writes the crack overlay texture and the blockstates, models, names and tags of all cracked glass blocks.
The models refer to the glass textures of the game and copy none."""
import json, math, os, random
from PIL import Image

MOD = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'mod')
A = f'{MOD}/src/client/resources/assets/arwenweather'
D = f'{MOD}/src/main/resources/data'
COLORS = ['white', 'orange', 'magenta', 'light_blue', 'yellow', 'lime', 'pink', 'gray', 'light_gray', 'cyan',
          'purple', 'blue', 'brown', 'green', 'red', 'black']


def crack_png(path, seed):
    """16x16: a hit point, 5-7 jagged radial cracks, a broken ring around it. Opaque light lines, transparent
    elsewhere."""
    rnd = random.Random(seed)
    n = 16
    px = {}
    cx, cy = rnd.uniform(5, 11), rnd.uniform(5, 11)

    def put(x, y, c):
        x, y = int(round(x)), int(round(y))
        if 0 <= x < n and 0 <= y < n and (x, y) not in px or (x, y) in px and c[0] > px[(x, y)][0]:
            if 0 <= x < n and 0 <= y < n:
                px[(x, y)] = c

    hi, mid = (236, 244, 248, 255), (176, 194, 204, 235)
    k = rnd.randint(5, 7)
    base = rnd.uniform(0, 2 * math.pi)
    for i in range(k):
        a = base + 2 * math.pi * i / k + rnd.uniform(-0.35, 0.35)
        x, y, r = cx, cy, 0.0
        length = rnd.uniform(6, 13)
        while r < length:
            a += rnd.uniform(-0.25, 0.25)
            x += math.cos(a) * 0.5; y += math.sin(a) * 0.5; r += 0.5
            put(x, y, hi if r < length * 0.7 or rnd.random() < 0.5 else mid)
            if rnd.random() < 0.06:
                b = a + rnd.choice([-1, 1]) * rnd.uniform(0.5, 1.0)
                bx, by = x, y
                for _ in range(rnd.randint(3, 6)):
                    bx += math.cos(b) * 0.7; by += math.sin(b) * 0.7
                    put(bx, by, mid)
    rr = rnd.uniform(2.0, 3.0)
    for j in range(40):
        t = 2 * math.pi * j / 40
        if math.sin(3 * t + seed) > -0.2:
            put(cx + math.cos(t) * rr, cy + math.sin(t) * rr, mid)
    put(cx, cy, hi)
    im = Image.new('RGBA', (n, n), (0, 0, 0, 0))
    for (x, y), c in px.items():
        im.putpixel((x, y), c)
    im.save(path)


def w(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'w') as f:
        json.dump(obj, f, indent=2)
        f.write('\n')


E = 0.05


def templates():
    m = f'{A}/models/block'
    c = 'arwenweather:block/glass_crack'
    faces = {d: {'uv': [0, 0, 16, 16], 'texture': '#crack', 'cullface': d}
             for d in ['down', 'up', 'north', 'south', 'west', 'east']}
    w(f'{m}/template_cracked_glass.json', {
        'parent': 'minecraft:block/cube_all', 'textures': {'crack': c},
        'elements': [
            {'from': [0, 0, 0], 'to': [16, 16, 16],
             'faces': {d: {'texture': '#all', 'cullface': d} for d in faces}},
            {'from': [-E, -E, -E], 'to': [16 + E, 16 + E, 16 + E], 'faces': faces}]})
    # panes: vanilla's pane geometry, plus the crack on each glass face just off it
    w(f'{m}/template_cracked_pane_post.json', {
        'parent': 'minecraft:block/template_glass_pane_post', 'textures': {'crack': c}})
    w(f'{m}/template_cracked_pane_side.json', {
        'ambientocclusion': False, 'textures': {'particle': '#pane', 'crack': c},
        'elements': [
            {'from': [7, 0, 0], 'to': [9, 16, 7], 'faces': {
                'down': {'uv': [7, 0, 9, 7], 'texture': '#edge'}, 'up': {'uv': [7, 0, 9, 7], 'texture': '#edge'},
                'north': {'uv': [7, 0, 9, 16], 'texture': '#edge', 'cullface': 'north'},
                'west': {'uv': [16, 0, 9, 16], 'texture': '#pane'}, 'east': {'uv': [9, 0, 16, 16], 'texture': '#pane'}}},
            {'from': [7 - E, 0, 0], 'to': [9 + E, 16, 7], 'faces': {
                'west': {'uv': [16, 0, 9, 16], 'texture': '#crack'}, 'east': {'uv': [9, 0, 16, 16], 'texture': '#crack'}}}]})
    w(f'{m}/template_cracked_pane_side_alt.json', {
        'ambientocclusion': False, 'textures': {'particle': '#pane', 'crack': c},
        'elements': [
            {'from': [7, 0, 9], 'to': [9, 16, 16], 'faces': {
                'down': {'uv': [7, 0, 9, 7], 'texture': '#edge'}, 'up': {'uv': [7, 0, 9, 7], 'texture': '#edge'},
                'south': {'uv': [7, 0, 9, 16], 'texture': '#edge', 'cullface': 'south'},
                'west': {'uv': [7, 0, 0, 16], 'texture': '#pane'}, 'east': {'uv': [0, 0, 7, 16], 'texture': '#pane'}}},
            {'from': [7 - E, 0, 9], 'to': [9 + E, 16, 16], 'faces': {
                'west': {'uv': [7, 0, 0, 16], 'texture': '#crack'}, 'east': {'uv': [0, 0, 7, 16], 'texture': '#crack'}}}]})
    w(f'{m}/template_cracked_pane_noside.json', {
        'ambientocclusion': False, 'textures': {'particle': '#pane', 'crack': c},
        'elements': [
            {'from': [7, 0, 7], 'to': [9, 16, 9], 'faces': {'north': {'uv': [9, 0, 7, 16], 'texture': '#pane'}}},
            {'from': [7, 0, 7 - E], 'to': [9, 16, 9], 'faces': {'north': {'uv': [9, 0, 7, 16], 'texture': '#crack'}}}]})
    w(f'{m}/template_cracked_pane_noside_alt.json', {
        'ambientocclusion': False, 'textures': {'particle': '#pane', 'crack': c},
        'elements': [
            {'from': [7, 0, 7], 'to': [9, 16, 9], 'faces': {'east': {'uv': [7, 0, 9, 16], 'texture': '#pane'}}},
            {'from': [7, 0, 7], 'to': [9 + E, 16, 9], 'faces': {'east': {'uv': [7, 0, 9, 16], 'texture': '#crack'}}}]})


def kind(name, glass_tex, top_tex, lang):
    """name: e.g. cracked_glass / cracked_red_stained_glass. Writes its block + pane models and blockstates."""
    m = f'{A}/models/block'
    w(f'{m}/{name}.json', {'parent': 'arwenweather:block/template_cracked_glass', 'textures': {'all': glass_tex}})
    pane = name + '_pane'
    for part in ['post', 'side', 'side_alt', 'noside', 'noside_alt']:
        t = {'pane': glass_tex}
        if part in ('post', 'side', 'side_alt'):
            t['edge'] = top_tex
        w(f'{m}/{pane}_{part}.json', {'parent': f'arwenweather:block/template_cracked_pane_{part}', 'textures': t})
    w(f'{A}/blockstates/{name}.json', {'variants': {'': [{'model': f'arwenweather:block/{name}', 'y': r} for r in (0, 90, 180, 270)]}})
    mp = lambda part, **k: dict({'model': f'arwenweather:block/{pane}_{part}'}, **k)
    w(f'{A}/blockstates/{pane}.json', {'multipart': [
        {'apply': mp('post')},
        {'when': {'north': 'true'}, 'apply': mp('side')},
        {'when': {'east': 'true'}, 'apply': mp('side', y=90)},
        {'when': {'south': 'true'}, 'apply': mp('side_alt')},
        {'when': {'west': 'true'}, 'apply': mp('side_alt', y=90)},
        {'when': {'north': 'false'}, 'apply': mp('noside')},
        {'when': {'east': 'false'}, 'apply': mp('noside_alt')},
        {'when': {'south': 'false'}, 'apply': mp('noside_alt', y=90)},
        {'when': {'west': 'false'}, 'apply': mp('noside', y=270)}]})
    lang[f'block.arwenweather.{name}'] = 'Cracked ' + name[len('cracked_'):].replace('_', ' ').title()
    lang[f'block.arwenweather.{pane}'] = 'Cracked ' + pane[len('cracked_'):].replace('_', ' ').title()
    return name, pane


def main():
    os.makedirs(f'{A}/textures/block', exist_ok=True)
    crack_png(f'{A}/textures/block/glass_crack.png', 7)
    templates()
    lp = f'{A}/lang/en_us.json'
    lang = json.load(open(lp))
    blocks, panes = [], []
    b, p = kind('cracked_glass', 'minecraft:block/glass', 'minecraft:block/glass_pane_top', lang)
    blocks.append(b); panes.append(p)
    for c in COLORS:
        b, p = kind(f'cracked_{c}_stained_glass', f'minecraft:block/{c}_stained_glass',
                    f'minecraft:block/{c}_stained_glass_pane_top', lang)
        blocks.append(b); panes.append(p)
    w(lp, lang)
    # the conventional glass tags (hail and the wind find them as glass) and vanilla's impermeable
    w(f'{D}/c/tags/block/glass_blocks.json', {'replace': False, 'values': [f'arwenweather:{x}' for x in blocks]})
    w(f'{D}/c/tags/block/glass_panes.json', {'replace': False, 'values': [f'arwenweather:{x}' for x in panes]})
    w(f'{D}/minecraft/tags/block/impermeable.json', {'replace': False, 'values': [f'arwenweather:{x}' for x in blocks]})
    print(len(blocks) + len(panes), 'blocks')


if __name__ == '__main__':
    main()
