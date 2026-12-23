"""Puts the screen pictures of a test run side by side, six to a sheet, and prints the sheets into the log so they can be looked at from anywhere.

    python3 sheet.py <folder from xcresulttool export attachments> <folder for the sheets>
"""
import base64, io, json, os, sys
from PIL import Image, ImageDraw

src, out = sys.argv[1:3]
os.makedirs(out, exist_ok=True)
found = []
for test in json.load(open(os.path.join(src, 'manifest.json'))):
    for a in test['attachments']:
        name = a['suggestedHumanReadableName'].rsplit('_', 2)[0]  # "05 benefits_0_<id>.jpeg"
        if a['exportedFileName'].lower().endswith(('.jpeg', '.jpg', '.png', '.heic')):
            found.append((name, os.path.join(src, a['exportedFileName'])))
W, H, PAD = 402, 874, 14
found.sort()
for s in range(0, len(found), 6):
    part = found[s:s + 6]
    sheet = Image.new('RGB', (len(part) * (W + PAD) + PAD, H + 44), '#777777')
    draw = ImageDraw.Draw(sheet)
    for i, (name, path) in enumerate(part):
        x = PAD + i * (W + PAD)
        sheet.paste(Image.open(path).convert('RGB').resize((W, H)), (x, 30))
        draw.text((x, 9), name, fill='white')
    buf = io.BytesIO()
    sheet.save(buf, 'JPEG', quality=72)
    file = f'sheet-{s // 6 + 1}.jpg'
    open(os.path.join(out, file), 'wb').write(buf.getvalue())
    text = base64.b64encode(buf.getvalue()).decode()
    print(f'::group::{file}: ' + ', '.join(n for n, _ in part))
    for i in range(0, len(text), 4000): print('PIC', file, text[i:i + 4000])
    print('::endgroup::')
print(len(found), 'screens')
