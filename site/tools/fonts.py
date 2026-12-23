"""Cut the fonts down to the letters the site uses. Run again after changing any word in src/text.

    pip install fonttools brotli uharfbuzz
    python3 site/tools/fonts.py <folder holding the unpacked @fontsource-variable packages>

Writes src/assets/fonts/*.woff2 and covered.json, which the build uses to refuse a letter that has no font.
Add the word `web` at the end to cut the fonts of the sign-in pages instead (web/src/text and web/src/fonts).
"""
import glob, hashlib, io, json, os, re, sys
import uharfbuzz as hb
from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

here = os.path.dirname(os.path.abspath(__file__)); src = os.path.join(here, '../src'); out = os.path.join(src, 'assets/fonts')
text = {f[:-5]: json.load(open(os.path.join(src, 'text', f), encoding='utf-8')) for f in os.listdir(os.path.join(src, 'text')) if f.endswith('.json')}
web = sys.argv[2:] == ['web']
if web:  # its own words, and the lines it borrows from the site
    top = os.path.join(here, '../../web/src'); out = os.path.join(top, 'fonts'); lent = json.load(open(os.path.join(top, 'site-lines.json')))
    own = lambda l: os.path.join(top, 'text', l + '.json')
    text = {l: {**{k: v[k] for k in lent}, **json.load(open(own(l), encoding='utf-8'))} for l, v in text.items()}
names = json.load(open(os.path.join(src, 'languages.json'), encoding='utf-8'))
SCRIPT = {  # file name: (package file, languages, weight range, first and last letter of the script)
    'latin': ('anek-latin-latin-wght-normal', list(text), (400, 700), (0x20, 0x2ff)),
    'deva': ('anek-devanagari-devanagari-wght-normal', ['hi', 'bho'], (400, 700), (0x900, 0x97f)),
    'telu': ('anek-telugu-telugu-wght-normal', ['te'], (400, 700), (0xc00, 0xc7f)),
    'knda': ('anek-kannada-kannada-wght-normal', ['kn'], (400, 700), (0xc80, 0xcff)),
    'taml': ('anek-tamil-tamil-wght-normal', ['ta'], (400, 700), (0xb80, 0xbff)),
    'orya': ('anek-odia-oriya-wght-normal', ['or'], (400, 700), (0xb00, 0xb7f)),
    'arab': ('noto-nastaliq-urdu-arabic-wght-normal', ['ur'], 500, (0x600, 0x6ff)),
}
covered = {}

def cut(package_file, lines, weight, path, latin=False):
    """Shape every line, then keep only the letter shapes that came up on the way (the message hook sees each step). Indic fonts hold hundreds of joined letters nobody types here."""
    found = glob.glob(os.path.join(sys.argv[1], '**', package_file + '.woff2'), recursive=True)[0]
    font = instancer.instantiateVariableFont(TTFont(found), {'wght': weight}); font.flavor = None
    buf = io.BytesIO(); font.save(buf); face = hb.Face(buf.getvalue()); shaper = hb.Font(face); order = font.getGlyphOrder(); used = set()
    for at in ([weight] if isinstance(weight, int) else [400, 450, 500, 600, 700]):  # some letters change shape as they get bolder
        shaper.set_variations({'wght': at})
        for line in lines:
            b = hb.Buffer(); b.add_str(line); b.guess_segment_properties(); begun = []
            def look(message):
                if 'lookup' in message: begun.append(1)
                if begun: used.update(i.codepoint for i in b.glyph_infos)
                return True
            b.set_message_func(look); hb.shape(shaper, b); used.update(i.codepoint for i in b.glyph_infos)
    # joining Urdu letters pass through forms the hook cannot see, so keep every form of each letter that was used
    if 'nastaliq' in package_file:
        stems = {order[i].split('.')[0] for i in used}; used |= {i for i, n in enumerate(order) if n.split('.')[0] in stems}
    buf.seek(0); font = TTFont(buf); cmap = font.getBestCmap(); chars = set(''.join(lines))
    o = subset.Options(); o.layout_features = ['*']; o.flavor = 'woff2'; o.hinting = False; o.notdef_outline = True; o.layout_closure = latin
    s = subset.Subsetter(o); s.populate(glyphs={order[i] for i in used}, unicodes=[ord(ch) for ch in chars]); s.subset(font); subset.save_font(font, path, o)
    return ''.join(sorted(ch for ch in chars if ord(ch) in cmap)), os.path.getsize(path)

os.makedirs(out, exist_ok=True)
for name, (pf, langs, weight, (a, z)) in SCRIPT.items():
    path = os.path.join(out, name + '.woff2')
    if name == 'latin':
        covered[name], size = cut(pf, [''.join(chr(i) for i in range(0x20, 0x7f)) + '“”‘’–₹·×'], weight, path, True)
    else:
        # one run of this script at a time, the way the browser hands it to the font
        run = re.compile('[%s-%s\u0964\u0965\u200c\u200d]+' % (chr(a), chr(z)))
        words = {w for l in langs for v in [*text[l].values(), names[l]['name'], names[l]['brand']] for w in run.findall(v)}
        covered[name], size = cut(pf, sorted(words), weight, path)
        if web: print(name, size, 'bytes'); continue
        _, small = cut(pf, sorted({names[l]['name'] for l in langs}), 500 if name == 'arab' else 600, os.path.join(out, f'name-{name}.woff2')); print('  its own name', small, 'bytes')
    print(name, len(covered[name]), 'letters', size, 'bytes')
cut('anek-latin-latin-ext-wght-normal', ['₹'], (400, 700), os.path.join(out, 'rupee.woff2'), True)
site_words = lambda l: open(os.path.join(src, 'text', l + '.json'), 'rb').read()
borrowed = lambda l: json.dumps([json.loads(site_words(l))[k] for k in lent], ensure_ascii=False, separators=(',', ':')).encode() + open(own(l), 'rb').read()  # not the whole site: its other lines may change
covered['texts'] = {l: hashlib.sha256((borrowed if web else site_words)(l)).hexdigest() for l in text}
json.dump(covered, open(os.path.join(out, 'covered.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=0)
