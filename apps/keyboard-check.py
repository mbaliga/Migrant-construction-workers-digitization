#!/usr/bin/env python3
"""On a small phone with large text, does the keyboard ever hide the button that comes next? Opens every sign-in screen of both apps on the
running emulator, in every language the app has, puts the keyboard up and looks where the button is:

  - with the keyboard up, the button is above it, or one can scroll to it;
  - when a phone number, code or PIN is complete, the keyboard goes away and the button is in sight, without scrolling.

The answers come from a small stand-in for the server in this file, so no server is needed and nothing real is typed in.
Usage: keyboard-check.py DIR_WITH_DEBUG_APKS WIDTHxHEIGHT DENSITY FONT_SCALE field|en|te|hi|ur|or|bho|kn|ta   (the field app, or the worker app in that language)
"""
import functools, glob, json, os, re, subprocess, sys, threading, time
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ADB = os.environ['ANDROID_HOME'] + '/platform-tools/adb'
HERE = os.path.dirname(os.path.abspath(__file__))
APKS, SIZE, DENSITY, FONT, PART = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4], sys.argv[5]
WIDTH, HEIGHT = map(int, SIZE.split('x'))
TOP = (24 + 64) * DENSITY // 160        # the clock and the app's strip
MANY, WHOLE, STAFF_NEW, STAFF_KNOWN, PHONE = '111111', '123456', '9876543211', '9876543212', '9876543210'
bad, pressed = [], []


class StandIn(BaseHTTPRequestHandler):
    def answer(self, status, body):
        raw = json.dumps(body).encode()
        self.send_response(status)
        self.send_header('content-type', 'application/json' if status < 400 else 'application/problem+json')
        self.send_header('content-length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        sent = json.loads(self.rfile.read(int(self.headers.get('content-length') or 0)) or '{}')
        tokens = {'access_token': 'made-up', 'refresh_token': 'made-up', 'expires_in': 900, 'token_type': 'Bearer', 'role': 'worker'}
        path = self.path.removeprefix('/v1/auth/')
        if path == 'worker/otp/request':
            self.answer(202, {'status': 'sent', 'expires_in_seconds': 300})
        elif path == 'worker/otp/verify' and sent.get('code') == MANY:
            self.answer(409, {'status': 409, 'title': 'which', 'code': 'worker_choice_needed', 'choice_ticket': 'made-up'})
        elif path in ('worker/otp/verify', 'worker/otp/choose', 'worker/pin/login', 'worker/code/login'):
            self.answer(200, tokens)
        elif path == 'staff/verify':
            self.answer(200, {'ticket': 'made-up', 'expires_in': 300, 'pin': 'create' if sent['phone'].endswith(STAFF_NEW) else 'enter', 'needs_key': False})
        else:
            self.answer(404, {'status': 404, 'title': 'no', 'code': 'not_found'})

    def do_GET(self):
        if self.path == '/v1/auth/me':
            self.answer(200, {'sub': '00000000-0000-4000-8000-000000000001', 'role': 'worker', 'region_ids': [], 'perms': []})
        else:
            self.answer(404, {'status': 404, 'title': 'no', 'code': 'not_found'})

    def log_message(self, *a):
        pass


def adb(*a):
    return subprocess.run([ADB, *a], capture_output=True, timeout=60).stdout


def shell(*a):
    return adb('shell', *a).decode(errors='replace')


def texts(app, lang):
    """The app's own words, read from its files, so that this check follows them when they change."""
    out = {}
    for folder in ('values', 'values-b+bho' if lang == 'bho' else f'values-{lang}'):
        for path in glob.glob(f'{HERE}/{app}/src/main/res/{folder}/*s.xml'):
            for s in ET.parse(path).getroot().iter('string'):
                out[s.get('name')] = ''.join(s.itertext()).replace("\\'", "'").replace('\\"', '"').strip('"')
    return out


def tree():
    for _ in range(8):
        shell('uiautomator', 'dump', '/sdcard/ui.xml')
        raw = adb('exec-out', 'cat', '/sdcard/ui.xml')
        shell('rm', '-f', '/sdcard/ui.xml')
        try:
            return ET.fromstring(raw)
        except ET.ParseError:
            time.sleep(1)
    raise SystemExit('FAIL: the screen could not be read')


def box(n):
    return tuple(map(int, re.findall(r'-?\d+', n.get('bounds'))))


def find(text, root=None):
    """The thing that can be pressed (or the words themselves) with exactly these words on it."""
    root = tree() if root is None else root
    parent = {c: p for p in root.iter() for c in p}
    for n in root.iter('node'):
        if text in (n.get('text'), n.get('content-desc')):
            m = n
            while m is not None and m.get('clickable') != 'true':
                m = parent.get(m)
            return n if m is None else m


def entry(label):
    """The box with this label. Not by number: what has been scrolled away does not count any more."""
    root = tree()
    names = [box(n) for n in root.iter('node') if n.get('text') == label]
    for n in root.iter('node'):
        if n.get('class') == 'android.widget.EditText':
            x1, y1, x2, y2 = box(n)
            if any(x1 <= (a + c) / 2 <= x2 and y1 - 16 * DENSITY // 160 <= (b + d) / 2 <= y2 for a, b, c, d in names):
                return n


def keyboard():
    """The y where the keyboard begins, or None when it is away."""
    if 'mInputShown=true' not in shell('dumpsys input_method | grep mInputShown'):
        return None
    said = shell('dumpsys', 'window', 'InputMethod')
    # the keyboard's window may begin below the status bar, and what it covers is counted from there
    begins = [int(y) for y in re.findall(r'\b(?:mFrame|frame)=\[-?\d+,(\d+)\]\[\d+,\d+\]', said)]
    inside = [int(y) for y in re.findall(r'mGivenContentInsets=\[\d+,(\d+)\]', said)]
    if not begins or not inside:
        raise SystemExit('FAIL: this Android does not say where its keyboard is:\n' + said[:3000])
    top = begins[0] + max(inside)
    return top if 0 < top < HEIGHT else None


def wait_keyboard(up, seconds):
    end = time.time() + seconds
    while time.time() < end:
        top = keyboard()
        if (top is not None) == up:
            time.sleep(.6)       # until it has stopped moving
            return keyboard() if up else None
        time.sleep(.3)
    return keyboard()


@functools.cache
def own_bar():
    """The phone's own bar at the bottom: a thin line where one swipes, else three buttons."""
    return (24 if shell('settings', 'get', 'secure', 'navigation_mode').strip() == '2' else 48) * DENSITY // 160


def put_away():
    """The way a person does it: the phone's Back. Only with the keyboard up, or it would leave the screen."""
    for _ in range(2):
        if keyboard() is None:
            return
        shell('input', 'keyevent', 'KEYCODE_BACK')
        wait_keyboard(False, 4)
    raise SystemExit('FAIL: the keyboard does not go away')


def press(n):
    x1, y1, x2, y2 = box(n)
    shell('input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))


def swipe(bottom, up=True):
    """One finger's move in the part of the screen that the keyboard leaves free."""
    bottom = min(bottom, HEIGHT - own_bar())       # a move that starts on the phone's own bar goes to the home screen instead
    low, high = bottom - 12 * DENSITY // 160, bottom - 12 * DENSITY // 160 - max(60 * DENSITY // 160, bottom // 4)
    a, b = (low, high) if up else (high, low)
    shell('input', 'swipe', str(WIDTH - 8 * DENSITY // 160), str(a), str(WIDTH - 8 * DENSITY // 160), str(b), '300')
    time.sleep(.6)


def tap(text):
    put_away()
    for i in range(12):
        n = find(text)
        if n is not None and whole(n, HEIGHT):
            while (again := find(text)) is not None and box(again) != box(n):
                n = again        # still moving: a tap would only stop it, or land beside it
            press(n)
            pressed.append(f'"{text}" at {box(n)}')
            time.sleep(1)
            return
        swipe(HEIGHT * 9 // 10, up=i < 6)
    shot('failed')
    raise SystemExit(f'FAIL: never saw "{text}" to press; on screen: {[w for x in tree().iter("node") if (w := x.get("text"))]}')


def whole(n, limit):
    """All of the button is in sight. What a screen cuts off is still counted in its place, so where the page ends has to be known: at LIMIT,
    or above the phone's own bar at the bottom."""
    x1, y1, x2, y2 = box(n)
    return y1 >= TOP and y2 <= min(limit, HEIGHT - own_bar()) and y2 - y1 >= 40 * DENSITY // 160


def place(text):
    n = find(text)
    return 'not on the screen' if n is None else f'at {box(n)[1]} to {box(n)[3]} of {HEIGHT}, keyboard from {keyboard()}'


def reach(text, limit):
    """'at once', 'after scrolling' or None."""
    for i in range(13):
        n = find(text)
        if n is not None and whole(n, limit):
            return 'at once' if i == 0 else 'after scrolling'
        if i < 12:
            swipe(limit, up=i < 6)      # down the page, and back up again
    return None


def shot(name):
    os.makedirs('shots', exist_ok=True)
    open(f'shots/{name}.png', 'wb').write(adb('exec-out', 'screencap', '-p'))


def look(where, button, *entries):
    """Fills the boxes ENTRIES = (label of the box, what to type, does the keyboard have to go away by itself) and follows BUTTON."""
    name = re.sub(r'\W+', '-', where)
    said, wrong = [], []
    for i, (label, value, closes) in enumerate(entries):
        for k in range(8):
            there = entry(label)
            if there is not None and whole(there, HEIGHT):
                break
            swipe(HEIGHT * 9 // 10, up=k < 5)
        else:
            raise SystemExit(f'FAIL: {where}: no box "{label}"; pressed last: {pressed[-2:]}; on screen: {[(w, box(x)) for x in tree().iter("node") if (w := x.get("text"))]}')
        press(there)
        top = wait_keyboard(True, 8)
        if top is None:
            shot(name)
            raise SystemExit(f'FAIL: {where}: the keyboard does not come up: {shell("dumpsys input_method | grep mInputShown")} {shell("dumpsys window InputMethod | grep -i inset")}')
        last = i == len(entries) - 1
        if last:
            shot(name + '-keyboard')
            up = reach(button, top)
            said.append(f'keyboard from {100 * top // HEIGHT}% down, button {up or "HIDDEN, " + place(button)}')
            if up is None:
                print('     ' + '; '.join(f'{(n.get("class") or "").split(".")[-1]} {n.get("text") or n.get("content-desc") or "-"} {box(n)[1]}..{box(n)[3]}{"" if n.get("enabled") == "true" else " off"}' for n in tree().iter('node') if n.get('text') or n.get('content-desc') or n.get('scrollable') == 'true'), flush=True)
                wrong.append('the keyboard hides the button and one cannot scroll to it')
        shell('input', 'text', value)
        if closes:
            if wait_keyboard(False, 4) is not None:
                wrong.append(f'the keyboard stays up when "{label}" is complete')
                said.append(f'stays up after "{label}"')
                put_away()
        else:
            put_away()
    after = reach(button, HEIGHT)
    shot(name + '-done')
    said.append(f'keyboard away: button {after or "NOT FOUND, on screen: " + str([w for x in tree().iter("node") if (w := x.get("text"))])}')
    if after != 'at once' and all(c for _, _, c in entries):
        wrong.append('with everything filled in, one has to scroll to the button')
    print(f'{"BAD " if wrong else "ok  "} {where}: ' + '; '.join(said), flush=True)
    bad.extend(f'{where}: {w}' for w in wrong)


def in_front(pattern, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if re.search(r'mCurrentFocus=Window\{.*' + pattern, shell('dumpsys window | grep mCurrentFocus')):
            return True
        time.sleep(.5)
    return False


def fresh(app):
    """The app as on its first day. From the home screen, because Android clears away the old task a second later and can take an app that was
    opened again by then with it; a start that is dropped all the same is asked for once more (as in server-check.py)."""
    package = f'support.ankita.{app}.debug'
    shell('input', 'keyevent', 'KEYCODE_HOME')
    in_front('[Ll]auncher', 30)
    shell('pm', 'clear', package)
    time.sleep(3)
    for _ in range(4):
        said = shell('am', 'start', '-n', f'{package}/support.ankita.{app}.MainActivity')
        if in_front(re.escape(package), 30):
            time.sleep(3)
            return
        # an app that ends itself is a fault, and is said as one; a phone that has just been switched on and drops the start is asked again
        crash = shell('logcat', '-d', '-b', 'crash')
        if package in crash:
            raise SystemExit(f'FAIL: {app} ends itself when it is opened\n{crash[-3000:]}')
        print(f'     {app}: not in front after 30 s, but', shell('dumpsys window | grep mCurrentFocus').strip(), said.strip(), flush=True)
        print(shell('logcat', '-d', 'ActivityManager:I', 'ActivityTaskManager:I', '*:S')[-1500:], flush=True)
    raise SystemExit(f'FAIL: {app} does not open')


def worker(lang, own_name):
    t = texts('worker', lang)
    def begin():
        fresh('worker')
        tap(own_name)
        time.sleep(2)
    begin()
    look(f'worker {lang} phone', t['w_send_code'], (t['w_phone_label'], PHONE, True))
    tap(t['w_send_code'])
    look(f'worker {lang} code', t['w_verify'], (t['w_otp_label'], WHOLE, True))
    tap(t['w_verify'])
    look(f'worker {lang} make a PIN', t['w_save'], (t['w_pin_label'], '4071', True), (t['w_pin_again'], '4071', True))
    begin()
    tap(t['w_use_pin'])
    look(f'worker {lang} sign in with PIN', t['w_sign_in'], (t['w_phone_label'], PHONE, True), (t['w_pin_label'], '4071', True))
    tap(t['w_forgot_pin'])
    look(f'worker {lang} forgot PIN', t['w_send_code'], (t['w_phone_label'], PHONE, True))
    tap(t['w_send_code'])
    look(f'worker {lang} new PIN', t['w_save'], (t['w_otp_label'], WHOLE, True), (t['w_new_pin'], '4071', True))
    begin()
    tap(t['w_staff_use'])
    look(f'worker {lang} code from staff', t['w_verify'], (t['w_otp_label'], 'ABCDE12345', False))
    begin()
    look(f'worker {lang} shared phone', t['w_send_code'], (t['w_phone_label'], PHONE, True))
    tap(t['w_send_code'])
    look(f'worker {lang} shared phone, code', t['w_verify'], (t['w_otp_label'], MANY, True))
    tap(t['w_verify'])
    look(f'worker {lang} which card is yours', t['w_verify'], (t['w_last_digits'], '1202', False))


def field():
    """English only: the staff app has no other words yet."""
    t = texts('field', 'en')
    for number in (STAFF_NEW, STAFF_KNOWN):
        fresh('field')
        tap(t['f_phone_go'])
        look('field phone', t['f_code_send'], (t['f_phone_label'], number, True))
        tap(t['f_code_send'])
        look('field code', t['f_continue'], (t['f_code_label'], WHOLE, True))
        tap(t['f_continue'])
        if number == STAFF_NEW:
            look('field make a PIN', t['f_pin_go'], (t['f_pin_new'], '407193', True), (t['f_pin_again'], '407193', True))
        else:
            look('field PIN', t['f_pin_go'], (t['f_pin_label'], '407193', True))
    fresh('field')
    tap(t['f_join'])
    look('field join with a code', t['f_join_go'], (t['f_employee_code'], 'T-1', False), (t['f_invite_code'], 'ABCDE12345', False))


def main():
    server = ThreadingHTTPServer(('127.0.0.1', 8080), StandIn)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    shell('wm', 'size', SIZE)
    shell('wm', 'density', str(DENSITY))
    shell('settings', 'put', 'system', 'font_scale', FONT)
    shell('settings', 'put', 'secure', 'show_ime_with_hard_keyboard', '1')
    for scale in ('window_animation_scale', 'transition_animation_scale', 'animator_duration_scale'):
        shell('settings', 'put', 'global', scale, '0')
    time.sleep(3)
    print(f'{WIDTH * 160 // DENSITY} x {HEIGHT * 160 // DENSITY} dp, text at {FONT}, own bar {own_bar()} px, Android {shell("getprop ro.build.version.release").strip()}')
    adb('logcat', '-c')
    print(adb('install', '-r', f'{APKS}/{"field" if PART == "field" else "worker"}-debug.apk').decode().strip())
    try:
        walk()
    except SystemExit:      # what the phone was doing: did the app end itself, or did the phone put something else in front of it?
        print('     in front:', shell('dumpsys window | grep mCurrentFocus').strip(), '\n     crashes:', shell('logcat', '-d', '-b', 'crash')[-3000:].strip() or 'none', flush=True)
        print(shell('logcat', '-d', '-t', '400', 'ActivityManager:I', 'ActivityTaskManager:I', 'WindowManager:I', 'AndroidRuntime:E', '*:S')[-5000:], flush=True)
        raise
    crash = adb('logcat', '-d', '-b', 'crash').decode(errors='replace')
    if 'support.ankita' in crash:
        raise SystemExit(crash[:3000] + '\nFAIL: an app crashed')
    if bad:
        raise SystemExit('FAIL:\n  ' + '\n  '.join(bad))
    print('KEYBOARD OK')


def walk():
    if PART == 'field':
        field()
    else:
        worker(PART, {'en': 'English', 'te': 'తెలుగు', 'hi': 'हिन्दी', 'ur': 'اردو', 'or': 'ଓଡ଼ିଆ', 'bho': 'भोजपुरी', 'kn': 'ಕನ್ನಡ', 'ta': 'தமிழ்'}[PART])


main()
