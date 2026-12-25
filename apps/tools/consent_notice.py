#!/usr/bin/env python3
"""The notice a worker hears before a form is filled in, in every language, made from the website's privacy page so that both say the same.

Writes it for the Android apps (core-android) and the iPhone app. With --check it only fails when a file is out of date.
"parts" is what a worker hears before their first form. "again" is for a worker who has a record already and says yes in the app.
Change VERSION whenever the meaning changes: the server stores it with each consent, and a new meaning needs a new yes.
"""
import json, pathlib, sys

VERSION = '2026-12-draft-1'      # "draft" until the NGO has approved the words and a native speaker has checked each language
ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = [ROOT / 'apps/core-android/src/main/res/raw/consent_notice.json', ROOT / 'ios/Ankita/Text/consent_notice.json']
PARTS = [
    [None, ['pv1', 'say_no']],
    ['wk_h', ['wk1', 'wk2', 'wk3', 'wk4', 'wk5', 'wk6', 'wk10']],
    ['why_h', ['why1', 'why2', 'why3']],
    ['see_h', ['see1', 'see2', 'see3', 'see4', 'see5', 'pv2']],
    ['stop_h', ['stop2', 'stop3']],
    ['help_complaint', ['help_complaint_wait', 'rights2']],
]
AGAIN = [[None, ['pv1']], *PARTS[1:4], ['stop_h', ['stop1', 'stop2', 'stop3']], PARTS[5]]
# only the notice needs these four
OWN = {
    'en': ['You can say no. Then we write nothing down.', 'Do you agree?', 'Yes, I agree', 'No'],
    'te': ['మీరు వద్దని చెప్పవచ్చు. అప్పుడు మేము ఏమీ రాసుకోము.', 'మీకు సరేనా?', 'అవును, నాకు సరే', 'వద్దు'],
    'hi': ['आप मना कर सकते हैं। तब हम कुछ नहीं लिखेंगे।', 'क्या आप राज़ी हैं?', 'हाँ, मैं राज़ी हूँ', 'नहीं'],
    'ur': ['آپ منع کر سکتے ہیں۔ تب ہم کچھ نہیں لکھیں گے۔', 'کیا آپ راضی ہیں؟', 'ہاں، میں راضی ہوں', 'نہیں'],
    'or': ['ଆପଣ ମନା କରିପାରିବେ। ତେବେ ଆମେ କିଛି ଲେଖିବୁ ନାହିଁ।', 'ଆପଣ ରାଜି କି?', 'ହଁ, ମୁଁ ରାଜି', 'ନାହିଁ'],
    'bho': ['रउआ मना कर सकीला। तब हमनी के कुछ ना लिखब।', 'का रउआ राजी बानी?', 'हँ, हम राजी बानी', 'ना'],
    'kn': ['ನೀವು ಬೇಡ ಎನ್ನಬಹುದು. ಆಗ ನಾವು ಏನನ್ನೂ ಬರೆದುಕೊಳ್ಳುವುದಿಲ್ಲ.', 'ನಿಮಗೆ ಸರಿಯೇ?', 'ಹೌದು, ನನಗೆ ಸರಿ', 'ಬೇಡ'],
    'ta': ['நீங்கள் வேண்டாம் என்று சொல்லலாம். அப்போது நாங்கள் எதையும் எழுத மாட்டோம்.', 'உங்களுக்குச் சரியா?', 'ஆம், எனக்குச் சரி', 'வேண்டாம்'],
}


def build():
    langs = json.loads((ROOT / 'site/src/languages.json').read_text())
    out = []
    for code, info in langs.items():
        text = json.loads((ROOT / f'site/src/text/{code}.json').read_text())
        text['say_no'], ask, yes, no = OWN[code]
        out.append({
            'code': code, 'name': info['name'], 'voices': info['voices'], 'rtl': info.get('rtl', False), 'reviewed': info['reviewed'],
            'title': text['pv_h'], 'ask': ask, 'yes': yes, 'no': no,
            **{name: [{'heading': text[h] if h else None, 'lines': [text[k] for k in keys]} for h, keys in parts] for name, parts in (('parts', PARTS), ('again', AGAIN))},
        })
    return json.dumps({'version': VERSION, 'languages': out}, ensure_ascii=False, indent=1) + '\n'


if __name__ == '__main__':
    new = build()
    if '--check' in sys.argv:
        sys.exit(0 if all(o.exists() and o.read_text() == new for o in OUT) else 'consent_notice.json is out of date: run apps/tools/consent_notice.py')
    for o in OUT:
        o.parent.mkdir(parents=True, exist_ok=True)
        o.write_text(new)
        print(o, len(new))
