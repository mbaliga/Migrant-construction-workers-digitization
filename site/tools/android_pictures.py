"""Writes the pictures the Android apps use as Android vector files, from the site's own pictures, so there is one set.

    python3 site/tools/android_pictures.py        (needs the fonttools package)

Android vectors know few transforms and no dashed lines. Every shape is written out in plain coordinates, and the printed grain (the dashed
lines) is left out: at the size of a phone picture it only adds weight.
"""
import json, math, pathlib, re
import xml.etree.ElementTree as ET
from fontTools.misc.transform import Identity, Transform
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.svgLib.path import parse_path

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / 'apps/core-android/src/main/res/drawable'
NAMES = ['birth', 'marriage', 'pension', 'benefits', 'death', 'accident', 'funeral', 'training', 'hospital', 'disability', 'aids', 'woman', 'cheat', 'help', 'form', 'renew', 'nominee',
         # with no ground, for the top of a page (site/BRAND.md)
         'workerclear', 'fieldclear', 'smsclear', 'codeclear', 'secretclear', 'deskclear']
INHERITED = ('fill', 'stroke', 'stroke-width', 'stroke-linecap', 'stroke-linejoin', 'fill-opacity', 'stroke-opacity', 'opacity')

def matrix(text):
    t = Identity
    for name, args in re.findall(r'(\w+)\(([^)]*)\)', text or ''):
        a = [float(x) for x in re.findall(r'-?(?:\d+\.?\d*|\.\d+)(?:e-?\d+)?', args)]
        if name == 'translate': t = t.translate(*a)
        elif name == 'scale': t = t.scale(*a)
        elif name == 'matrix': t = t.transform(Transform(*a))
        elif name == 'rotate':
            x, y = a[1:] or (0, 0)
            t = t.translate(x, y).rotate(math.radians(a[0])).translate(-x, -y)
        else: raise ValueError(name)
    return t

def colour(c, opacity, group):
    c = c.lstrip('#'); c = ''.join(x * 2 for x in c) if len(c) == 3 else c
    # the pale shadow is one faded group of overlapping shapes, which Android cannot fade as one: it gets the colour it has on the white page
    c = ''.join(f'{round(255 + (int(c[i:i + 2], 16) - 255) * float(group)):02X}' for i in (0, 2, 4))
    return f'#{round(float(opacity) * 255):02X}{c}'

def draw(node, t, style, out):
    a = dict(node.attrib); t = t.transform(matrix(a.pop('transform', '')))
    style = {**style, **{k: a.pop(k) for k in INHERITED if k in a}}
    if node.tag in ('svg', 'g'):
        if a: raise ValueError(f'cannot draw {a}')
        for child in node: draw(child, t, style, out)
        return
    if node.tag != 'path' or 'opacity' in node.attrib: raise ValueError(f'cannot draw {node.tag} {node.attrib}')
    d, dashes = a.pop('d'), a.pop('stroke-dasharray', None)
    if a: raise ValueError(f'cannot draw {a}')
    pen = SVGPathPen(None, ntos=lambda v: f'{v:.1f}'.removesuffix('.0').replace('-0.', '-.').removeprefix('0') or '0')
    parse_path(d, TransformPen(pen, t))
    at = [f'android:pathData="{pen.getCommands()}"']
    if style.get('fill', '#000') != 'none': at.append(f'android:fillColor="{colour(style.get("fill", "#000"), style.get("fill-opacity", 1), style.get("opacity", 1))}"')
    if style.get('stroke', 'none') != 'none' and not dashes:
        width = float(style.get('stroke-width', 1)) * math.sqrt(abs(t[0] * t[3] - t[1] * t[2]))
        at += [f'android:strokeColor="{colour(style["stroke"], style.get("stroke-opacity", 1), style.get("opacity", 1))}"', f'android:strokeWidth="{width:.1f}"']
        at += [f'android:stroke{k}="{style[s]}"' for k, s in (('LineCap', 'stroke-linecap'), ('LineJoin', 'stroke-linejoin')) if s in style]
    if len(at) > 1: out.append(f'    <path {" ".join(at)} />')

def main():
    art = json.loads((ROOT / 'site/src/pictures.json').read_text(encoding='utf-8'))
    OUT.mkdir(parents=True, exist_ok=True)
    for name in NAMES:
        w, h, svg = art[name] if isinstance(art[name], list) else (256, 256, art[name])
        out = []; draw(ET.fromstring(f'<svg>{svg}</svg>'), Identity, {}, out)
        (OUT / f'pic_{name}.xml').write_text('<?xml version="1.0" encoding="utf-8"?>\n<!-- Made by site/tools/android_pictures.py from site/src/pictures.json. Do not edit. -->\n'
            f'<vector xmlns:android="http://schemas.android.com/apk/res/android"\n    android:width="{w / 4:g}dp" android:height="{h / 4:g}dp" android:viewportWidth="{w}" android:viewportHeight="{h}">\n'
            + '\n'.join(out) + '\n</vector>\n', encoding='utf-8')

main()
