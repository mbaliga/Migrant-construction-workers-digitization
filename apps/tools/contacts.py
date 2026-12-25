#!/usr/bin/env python3
"""The help numbers in the worker app: none made up, and none missing in a release that workers get.

    python3 apps/tools/contacts.py              in every build: a number is empty or a real Indian one
    python3 apps/tools/contacts.py --release    before the closed, open and production tracks: all are there
"""
import os, re, sys
import xml.etree.ElementTree as ET

path = os.path.join(os.path.dirname(os.path.abspath(__file__)), '../worker/src/main/res/values/config.xml')
got = {s.get('name'): (s.text or '').strip() for s in ET.parse(path).getroot()}
wrong = []
for name in ('cfg_ngo_phone', 'cfg_ngo_whatsapp', 'cfg_grievance_name', 'cfg_grievance_phone'):
    value = got.get(name)
    digits = re.sub(r'[ +]', '', value or '')
    if value is None:
        wrong.append(f'{name} is gone')
    elif not value:
        if '--release' in sys.argv:
            wrong.append(f'{name} is empty: the NGO has to give it first')
    elif name.endswith('_name'):
        if re.search('placeholder|test|sample', value, re.I):
            wrong.append(f'{name} is a placeholder')
    elif not re.fullmatch(r'(91)?([2-9][0-9]{9}|1[0-9]{9,10})', digits) or re.search(r'(\d)\1{5}', digits):
        wrong.append(f'{name} is not a phone number that anybody has')
if wrong:
    sys.exit('contacts: ' + '; '.join(wrong))
print('contacts: ok' + ('' if all(got.values()) else ', some are still empty (the app says "soon")'))
