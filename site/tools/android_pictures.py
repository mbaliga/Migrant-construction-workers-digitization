"""Writes the drawings the Android apps use as Android vector files, from the site's own drawings, so there is one set of pictures.

    python3 site/tools/android_pictures.py        (needs node and the fonttools package)

Android vectors have no shapes, only paths, and few transforms, so every shape becomes a path in plain 64 x 64 coordinates.
"""
import json, math, pathlib, re, subprocess
import xml.etree.ElementTree as ET
from fontTools.misc.transform import Identity, Transform
from fontTools.pens.recordingPen import RecordingPen
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.svgLib.path import parse_path

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / 'apps/core-android/src/main/res/drawable'
PEOPLE = ['worker', 'field', 'birth', 'marriage', 'pension', 'benefits']
THINGS = ['death', 'accident', 'funeral', 'training', 'phonecall', 'sms', 'code', 'secret', 'desk', 'finger']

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

def outline(tag, a):
    n = lambda k, d=0.0: float(a.get(k, d))
    if tag == 'path': return a['d']
    if tag in ('circle', 'ellipse'):
        rx, ry = (n('r'), n('r')) if tag == 'circle' else (n('rx'), n('ry'))
        return f"M{n('cx') - rx} {n('cy')}a{rx} {ry} 0 1 0 {2 * rx} 0a{rx} {ry} 0 1 0 {-2 * rx} 0z"
    if tag == 'rect':
        x, y, w, h, r = n('x'), n('y'), n('width'), n('height'), min(n('rx'), n('width') / 2, n('height') / 2)
        if not r: return f'M{x} {y}h{w}v{h}h{-w}z'
        c = lambda dx, dy: f'a{r} {r} 0 0 1 {dx} {dy}'
        return f'M{x + r} {y}h{w - 2 * r}{c(r, r)}v{h - 2 * r}{c(-r, r)}h{2 * r - w}{c(-r, -r)}v{2 * r - h}{c(r, -r)}z'
    raise ValueError(tag)

def dashed(d, on, off):
    """Android has no dashed lines: cut an open line of straights and curves into its dashes."""
    pen = RecordingPen(); parse_path(d, pen); points = []
    for op, p in pen.value:
        if op == 'moveTo': points = [p[0]]; continue
        if op == 'endPath': continue
        if op not in ('lineTo', 'qCurveTo', 'curveTo'): raise ValueError(op)
        c = [points[-1], *p]
        for i in range(1, 41):                  # de Casteljau, whatever the degree
            q = c
            while len(q) > 1: q = [((1 - i / 40) * x + i / 40 * u, (1 - i / 40) * y + i / 40 * v) for (x, y), (u, v) in zip(q, q[1:])]
            points.append(q[0])
    out, at = [], 0.0
    for (x, y), (u, v) in zip(points, points[1:]):
        length = math.hypot(u - x, v - y); s = 0.0
        while s < length - 1e-9:
            phase = (at + s) % (on + off); step = min(length - s, (on if phase < on else on + off) - phase + 1e-9)
            if phase < on: out.append('M{} {}L{} {}'.format(*(x + (u - x) * k / length if j % 2 == 0 else y + (v - y) * k / length for k in (s, s + step) for j in (0, 1))))
            s += step
        at += length
    return ''.join(out)

def colour(c):
    c = c.lstrip('#')
    return '#FF' + (''.join(x * 2 for x in c) if len(c) == 3 else c).upper()

def draw(node, t, style, out):
    a = dict(node.attrib); t = t.transform(matrix(a.pop('transform', '')))
    style = {**style, **{k: v for k, v in a.items() if k in ('fill', 'stroke', 'stroke-width', 'stroke-linecap', 'stroke-linejoin')}}
    if node.tag in ('svg', 'g'):
        for child in node: draw(child, t, style, out)
        return
    d = outline(node.tag, a)
    if 'stroke-dasharray' in a: d = dashed(d, *map(float, a['stroke-dasharray'].split()))
    pen = SVGPathPen(None, ntos=lambda v: re.sub(r'\.?0+$', '', f'{v:.2f}') if '.' in f'{v:.2f}' else str(v))
    parse_path(d, TransformPen(pen, t))
    at = [f'android:pathData="{pen.getCommands()}"']
    if style.get('fill', '#000') != 'none': at.append(f'android:fillColor="{colour(style.get("fill", "#000"))}"')
    if style.get('stroke', 'none') != 'none':
        width = float(style.get('stroke-width', 1)) * math.sqrt(abs(t[0] * t[3] - t[1] * t[2]))
        at += [f'android:strokeColor="{colour(style["stroke"])}"', f'android:strokeWidth="{width:.2f}"']
        at += [f'android:stroke{k}="{style[s]}"' for k, s in (('LineCap', 'stroke-linecap'), ('LineJoin', 'stroke-linejoin')) if s in style]
    if len(at) > 1: out.append(f'    <path {" ".join(at)} />')

def main():
    js = "import('./site/src/art.mjs').then(m=>console.log(JSON.stringify({...m.ART,...Object.fromEntries(Object.entries(m.pictures).map(([k,v])=>[k,v[2]]))})))"
    art = json.loads(subprocess.run(['node', '-e', js], cwd=ROOT, check=True, capture_output=True, text=True).stdout)
    OUT.mkdir(parents=True, exist_ok=True)
    for name in PEOPLE + THINGS:
        out = []; draw(ET.fromstring(f'<svg>{art[name]}</svg>'), Identity, {}, out)
        (OUT / f'pic_{name}.xml').write_text('<?xml version="1.0" encoding="utf-8"?>\n<!-- Made by site/tools/android_pictures.py from site/src/art.mjs. Do not edit. -->\n'
            '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n    android:width="64dp" android:height="64dp" android:viewportWidth="64" android:viewportHeight="64">\n'
            + '\n'.join(out) + '\n</vector>\n', encoding='utf-8')

main()
