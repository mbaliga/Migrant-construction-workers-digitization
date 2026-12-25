#!/usr/bin/env python3
"""Uses both apps on the running emulator against a running beta server, the way a tester would: a worker signs in with a code, staff with
the same kind of number and code plus a PIN, a field tech joins with a one-time code and signs a check-in with the phone's lock. Then one
made-up record is deleted for good: the field tech asks, the worker agrees in the worker app, the admin finishes it.

Expects the debug APKs in DIR, the API on this machine's port 8080 (debug builds use 10.0.2.2:8080) and the server's secrets in BETA_ENV.
Usage: server-check.py DIR
"""
import json, os, re, subprocess, sys, time, urllib.error, urllib.request
import xml.etree.ElementTree as ET

ADB = os.environ['ANDROID_HOME'] + '/platform-tools/adb'
API = 'http://127.0.0.1:8080'
SECRETS = dict(line.rstrip('\n').split('=', 1) for line in open(os.environ['BETA_ENV']) if '=' in line and not line.startswith('#'))
LOCK = '2580'
os.makedirs('shots', exist_ok=True)
SAID = {x.get('name'): ''.join(x.itertext()).replace("\\'", "'") for f in ('worker', 'core-android')
        for x in ET.parse(f'{os.path.dirname(os.path.abspath(__file__))}/{f}/src/main/res/values/shared_texts.xml').getroot()}


def W(name):
    """What the worker app says in English there, as a pattern: this check follows the words when they change."""
    return '^(⚠ )?' + '.+'.join(re.escape(x) for x in re.split(r'%\d\$s', SAID[name].replace('%%', '%'))) + '$'


CHIPS = '|'.join(W('w_chip_' + c) for c in ('active', 'unlocks', 'renewal', 'not_eligible', 'claimed', 'claim', 'unknown')) + '|If you die'


def adb(*a, check=True):
    return subprocess.run([ADB, *a], check=check, capture_output=True, timeout=60).stdout


def shell(*a, check=True):
    return adb('shell', *a, check=check).decode(errors='replace')


def nodes():
    for _ in range(8):
        said = shell('uiautomator', 'dump', '/sdcard/ui.xml', check=False)
        raw = adb('exec-out', 'cat', '/sdcard/ui.xml', check=False)
        shell('rm', '-f', '/sdcard/ui.xml', check=False)
        try:
            return list(ET.fromstring(raw).iter('node'))
        except ET.ParseError:
            time.sleep(1)
    print('FAIL: the screen could not be read:', said.strip())
    phone_state()
    raise SystemExit(1)


def phone_state():
    """Is it the phone (asleep, locked, busy) or the app?"""
    for what, words in (('power', 'mWakefulness=|mLastUserActivityTime=|mStayOn='), ('window', 'mCurrentFocus|mFocusedApp|isKeyguardShowing|mDreamingLockscreen')):
        print(shell(f"dumpsys {what} | grep -E '{words}'", check=False))
    print(adb('logcat', '-d', 'AndroidRuntime:E', 'ActivityManager:I', 'ActivityTaskManager:I', '*:S', check=False).decode(errors='replace')[-5000:])


def words(ns=None):
    return [w for n in ns or nodes() for w in (n.get('text'), n.get('content-desc')) if w]


def fail(why):
    shot('failed')
    print(f'FAIL: {why}\n  on screen: {words()}')
    phone_state()
    raise SystemExit(1)


def shot(name):
    open(f'shots/{name}.png', 'wb').write(adb('exec-out', 'screencap', '-p'))


def middle(n):
    x1, y1, x2, y2 = map(int, re.findall(r'\d+', n.get('bounds')))
    return (x1 + x2) // 2, (y1 + y2) // 2


def see(text, seconds=25, scroll=False, up=False):
    """Waits until words matching TEXT (a pattern) are on the screen. SCROLL looks further down the page, UP further up."""
    end = time.time() + seconds
    while time.time() < end:
        for n in nodes():
            if any(re.search(text, n.get(k) or '') for k in ('text', 'content-desc')):
                return n
        if scroll:
            shell('input', 'swipe', '540', '1500', '540', '900', '250')
        if up:
            shell('input', 'swipe', '540', '900', '540', '1500', '250')
        time.sleep(1)
    fail(f'never saw "{text}"')


def top():
    """Back to the top of the page."""
    for _ in range(2):
        shell('input', 'swipe', '540', '700', '540', '1900', '200')


def tap(text, **k):
    x, y = middle(see(text, **k))
    shell('input', 'tap', str(x), str(y))
    time.sleep(1)


def fill(which, text, instead=False):
    """[instead]: of what the box holds already."""
    boxes = [n for n in nodes() if n.get('class') == 'android.widget.EditText']
    if len(boxes) <= which:
        fail(f'no text box number {which + 1}')
    x, y = middle(boxes[which])
    shell('input', 'tap', str(x), str(y))
    time.sleep(.5)
    if instead:
        shell('input', 'keyevent', '123', *['67'] * 14)
    shell('input', 'text', "'" + text + "'")


def in_front(pattern, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if re.search(r'mCurrentFocus=Window\{.*' + pattern, shell('dumpsys window | grep mCurrentFocus', check=False)):
            return True
        time.sleep(0.5)
    return False


def launch(app):
    """Opens the app and waits until its window is in front. A start that Android drops is asked for once more; a crash still fails the run at the end."""
    package = f'support.ankita.{app}.debug'
    for _ in range(2):
        shell('am', 'start', '-n', f'{package}/support.ankita.{app}.MainActivity')
        if in_front(re.escape(package), 30):
            return
        print(f'     {app}: not in front after 30 s')
        phone_state()
    raise SystemExit(f'FAIL: {app} does not open')


def stop(app, *how):
    """From the home screen. A second later Android clears away the old task, and takes an app that was opened again by then with it."""
    shell('input', 'keyevent', 'KEYCODE_HOME')
    in_front('[Ll]auncher', 30)
    shell(*how, f'support.ankita.{app}.debug')
    time.sleep(3)


def fresh(app):
    stop(app, 'pm', 'clear')
    launch(app)


def unlock():
    """Answers the phone's own "is it you" screen with the test PIN."""
    time.sleep(3)
    shot('unlock')
    shell('input', 'text', LOCK)
    shell('input', 'keyevent', '66')
    time.sleep(2)


def call(method, path, token=None, body=None):
    r = urllib.request.Request(API + path, method=method, data=None if body is None else json.dumps(body).encode())
    r.add_header('content-type', 'application/json')
    if token:
        r.add_header('authorization', 'Bearer ' + token)
    with urllib.request.urlopen(r, timeout=20) as a:
        return json.loads(a.read() or 'null')


def done(what):
    print('ok   ' + what, flush=True)


def worker():
    fresh('worker')
    tap('^English$')
    see(W('w_phone_title'))
    fill(0, '6000000002')
    tap(W('w_send_code'))
    see(W('w_otp_title'))
    fill(0, '000000' if SECRETS['BETA_TESTER_OTP'] != '000000' else '111111')
    tap(W('w_verify'))
    see(W('w_e_code'))
    see(W('w_code_again'), scroll=True)
    done('worker: a wrong code is refused in words that say so, with a way to get another one')
    boxes = [n for n in nodes() if n.get('class') == 'android.widget.EditText']
    shell('input', 'tap', *map(str, middle(boxes[0])))
    shell('input', 'keyevent', 'KEYCODE_MOVE_END')
    for _ in range(6):
        shell('input', 'keyevent', '67')
    shell('input', 'text', SECRETS['BETA_TESTER_OTP'])
    tap(W('w_verify'))
    see(W('w_setpin_title'))
    tap(W('w_skip'), scroll=True)
    see(W('w_home_title'))
    see(CHIPS)
    shot('worker-home')
    done('worker: signed in and sees the schemes: ' + ', '.join(words())[:300])
    tap(W('w_tab_record'))
    see('|'.join((W('w_valid_until'), W('w_registration_no'), W('w_card_none'), 'The board')))
    shot('worker-card')
    done('worker: sees the labour card')
    tap(W('w_tab_claims'))
    time.sleep(3)
    shot('worker-claims')
    tap('^Help$')
    see('^112$')
    for number in ('040 2344 7738', '1800 3070 8787', '^181$', '^1930$'):
        see(number, scroll=True)
    see('complaint officer will be here soon', scroll=True)
    shot('worker-help')
    done('worker: the help page has the board and the helplines, and says that our own number is still to come')
    shell('input', 'swipe', '540', '700', '540', '1900', '200')
    tap(W('w_tab_home'))
    tap('^Natural death$', scroll=True)
    see('If you die, your family can ask for this')
    if any(re.search(W('w_start_claim'), w) for w in words()):
        fail('a living worker is offered a claim for their own death')
    shot('worker-family')
    done('worker: money after death is shown as the family\'s, with no claim to start')
    fresh_start('worker')
    see(CHIPS)
    done('worker: still signed in after closing the app')
    fresh('worker')
    tap('^English$')
    see(W('w_phone_title'))
    fill(0, '6000009001')
    tap(W('w_send_code'))
    see(W('w_otp_title'))
    fill(0, SECRETS['BETA_TESTER_OTP'])
    tap(W('w_verify'))
    see(W('w_many_title'))
    fill(0, '1202')
    tap(W('w_verify'))
    see(W('w_setpin_title'))
    tap(W('w_skip'), scroll=True)
    tap(W('w_tab_record'))
    see('ALOSMP/2025/01202')
    see(W('w_card_approved'))
    see(W('w_camps'), scroll=True)
    shot('worker-record')
    done('worker: one of three on a shared mobile sees only their own record')


def fresh_start(app):
    stop(app, 'am', 'force-stop')
    launch(app)


def staff_code(number, clean=True):
    if clean:
        fresh('field')
    tap('Sign in with your mobile number')
    see('Mobile number')
    fill(0, number)
    tap('^Send code$')
    see('Enter the code')
    fill(0, SECRETS['BETA_TESTER_OTP'])
    tap('^Continue$')


def staff_in(number):
    staff_code(number)
    see('Enter your staff PIN')
    fill(0, SECRETS['BETA_STAFF_PIN'])
    tap('^Sign in$', scroll=True)


def office():
    staff_code('6000000002')
    see('An admin has not given this number access')
    shot('field-no-access')
    done('a worker has the field app, but cannot sign in to it')
    staff_in('6000009103')
    see('^Team$')
    time.sleep(3)
    shot('field-office-home')
    done('office: signed in on the field app: ' + ', '.join(words())[:300])


def no_lock():
    """A phone without a screen lock cannot keep the key that signs forms: the app says what to do."""
    fresh('field')
    tap('Join with an invite')
    see('Invite code')
    fill(0, 'T-1')
    fill(1, 'WRONG-CODE2')
    tap('^Join$', scroll=True)
    see('This phone has no screen lock', scroll=True)
    shot('field-no-lock')
    done('field tech: a phone without a screen lock is told what to set up')


def tech():
    token = call('POST', '/v1/auth/admin/login', body={'username': 'hyd@demo.bocw.example', 'password': SECRETS['BETA_ADMIN_HYD_PASSWORD']})['access_token']
    team = call('GET', '/v1/admin/techs?limit=50', token)
    person = next(t for t in team['items'] if t.get('status', 'active') == 'active')
    code = call('POST', f'/v1/admin/techs/{person["id"]}/enrollment-code', token, {})
    code = next(v for k, v in code.items() if k in ('enrollment_code', 'code'))
    fresh('field')
    tap('Join with an invite')
    see('Invite code')
    fill(0, person['employee_code'])
    fill(1, code)
    tap('^Join$', scroll=True)
    unlock()
    see('Check in|Check out|On shift')
    shot('field-today')
    done('field tech: joined with a one-time code and signed in with the phone lock: ' + ', '.join(words())[:300])
    tap('Sync now', scroll=True)
    see('Sent \\d+, office review', seconds=60)
    done('field tech: synced')
    top()
    see('^Not checked in$')
    # a form before the first check-in, also where the office has not written down a work site yet: the app asks for the location by itself
    form('Sample Early', '6000009306', asks=True)
    see('Done: the worker has a record', seconds=40)
    done('field tech: enrolled a worker before the first check-in, and was asked for the location then')
    tap('^Back$', scroll=True)
    top()
    see('^Not checked in$')
    check_in()
    shot('field-checked-in')
    done('field tech: signed check-in accepted')


def check_in():
    for _ in range(3):
        adb('emu', 'geo', 'fix', '78.4867', '17.3850')
        time.sleep(1)
    tap('^Check in$', scroll=True)
    see('Location ±', seconds=60)
    site = next((n for n in nodes() if n.get('class') == 'android.widget.RadioButton'), None)
    if site is None:
        fail('no site to check in at')
    shell('input', 'tap', *map(str, middle(site)))
    tap('Sign with fingerprint and send', scroll=True)
    unlock()
    see('^Sent$|Sent', seconds=30)


def sign(asks=False):
    """Signs, once the app has found where the phone is and the phone asks for its PIN. ASKS: it has to ask for the location first."""
    tap('Sign with fingerprint and send', scroll=True)
    if asks:
        shot('field-asks-location')
        tap('^While using the app$')
    end = time.time() + 45
    while 'support.ankita.field' in shell('dumpsys window | grep mCurrentFocus', check=False) and time.time() < end:
        adb('emu', 'geo', 'fix', '78.4867', '17.3850')
        time.sleep(1)
    unlock()


def form(name, phone, asks=False, before=False):
    """Enrols a made-up worker: the notice in Telugu, the worker's own yes, the details, the signature."""
    te = next(l for l in json.load(open(os.path.dirname(os.path.abspath(__file__)) + '/core-android/src/main/res/raw/consent_notice.json'))['languages'] if l['code'] == 'te')
    tap('^Enroll a worker$', scroll=True)
    tap('^' + te['name'] + '$', scroll=True)
    see('^' + re.escape(te['title']) + '$')
    if any(re.search('Full name', w) for w in words()):
        fail('the details are asked before the worker has said yes')
    shot('field-notice')
    tap('^I have read all of it out', scroll=True, seconds=90)
    tap('^' + re.escape(te['yes']) + '$', scroll=True)
    see('2\\. Details')
    fill(0, name.replace(' ', '%s'))
    fill(1, phone)
    fill(2, '34')
    shell('input', 'keyevent', '111')
    tap('^1 year$', scroll=True)
    tap('^Yes, or they are not sure$' if before else '^No, this is the first time$', scroll=True)
    shot('field-form')
    tap('^Next$', scroll=True)
    sign(asks)


def can_sign_in(phone):
    try:
        call('POST', '/v1/auth/worker/otp/request', body={'phone': phone})
        return bool(call('POST', '/v1/auth/worker/otp/verify', body={'phone': phone, 'code': SECRETS['BETA_TESTER_OTP']})['access_token'])
    except urllib.error.HTTPError:
        return False


def signal(on):
    shell('cmd', 'connectivity', 'airplane-mode', 'disable' if on else 'enable')
    time.sleep(10 if on else 4)


def enrol():
    """A form ends as a worker who can sign in, with signal and without, and nothing signed is lost by closing the app or signing out."""
    tap('^Back$', scroll=True)
    if can_sign_in('6000009303'):
        raise SystemExit('FAIL: the test worker is there already')
    form('Sample Helper', '6000009303')
    see('Done: the worker has a record', seconds=40)
    shot('field-form-done')
    if not can_sign_in('6000009303'):
        fail('the enrolled worker cannot sign in')
    done('field tech: enrolled a worker, who can sign in at once')
    tap('^Back$', scroll=True)
    form('Sample Twin', '6000009303')
    see('Somebody with this mobile has a record already', seconds=40)
    tap('^Back$', scroll=True)
    tap('^Forms to finish: 1$', scroll=True)
    tap('^Open and correct$', scroll=True)
    see('^Full name$')
    see('6000009303', seconds=40)
    n = next(i for i, b in enumerate(b for b in nodes() if b.get('class') == 'android.widget.EditText') if '6000009303' in (b.get('text') or ''))
    shell('input', 'tap', *map(str, middle([b for b in nodes() if b.get('class') == 'android.widget.EditText'][n])))
    shell('input', 'keyevent', 'KEYCODE_MOVE_END')
    for _ in range(4):
        shell('input', 'keyevent', '67')
    shell('input', 'text', '9305')
    shell('input', 'keyevent', '111')
    tap('^Save and make the record$', scroll=True)
    see('Done: the worker has a record', seconds=40)
    done('field tech: a mobile that somebody has already is said, corrected, and the form becomes a record')
    tap('^Back$', scroll=True)
    tap('^Back$', scroll=True)

    form('Sample Wife', '6000009305')
    see('Somebody with this mobile has a record already', seconds=40)
    tap('^Back$', scroll=True)
    tap('^Forms to finish: 1$', scroll=True)
    tap('^Open and correct$', scroll=True)
    see('^Full name$')
    if any('Sample Twin' in w for w in words()):
        fail('the form shows the words of the one before')
    see('6000009305', seconds=40)
    tap('^Save and make the record$', scroll=True)
    see('^In that record: S\\. T\\., age 34$', seconds=40, scroll=True)
    tap('^It is the same person', scroll=True)
    see('The name or the age on this form', scroll=True)
    shot('field-form-differs')
    tap('^It is somebody else who uses the same mobile$', scroll=True)
    see('They have no mobile of their own', seconds=40)
    tap('^Give a sign-in code$', scroll=True)
    code = see('^[A-Z0-9]{5}-[A-Z0-9]{5}$', scroll=True).get('text')
    if not call('POST', '/v1/auth/worker/code/login', body={'code': code})['access_token']:
        fail('the code from staff does not work')
    # the one who was there first cannot get in by SMS alone any more either, and the tech is told so and can help at once
    see('Two people use this mobile now', scroll=True)
    see('^Sample Twin$', scroll=True)
    tap('^Give a sign-in code$', scroll=True)
    time.sleep(3)
    theirs = [c for c in words() if re.fullmatch('[A-Z0-9]{5}-[A-Z0-9]{5}', c) and c != code]
    if not theirs or not call('POST', '/v1/auth/worker/code/login', body={'code': theirs[0]})['access_token']:
        fail('no code for the one who had the mobile first')
    shot('field-shared-mobile')
    done('field tech: two people on one mobile each get a record, and nobody is put into the record of the other by one tap')
    tap('^Back$', scroll=True)
    tap('^Back$', scroll=True)

    # they were here before, under a name in another spelling and with another mobile: looked for once more, and no second record
    form('Sample Erly', '6000009307', before=True)
    see('The worker may have a record from before', seconds=40)
    tap('^Back$', scroll=True)
    tap('^Forms to finish: 1$', scroll=True)
    tap('^Open and correct$', scroll=True)
    see('6000009307', seconds=40)
    tap('^Save and make the record$', scroll=True)
    see('^A second record would keep', seconds=40, scroll=True)
    see('^Look for their record$', scroll=True)
    fill(sum(b.get('class') == 'android.widget.EditText' for b in nodes()) - 1, '6000009306')
    shell('input', 'keyevent', '111')
    tap('^Look for their record$', scroll=True)
    see('^Has a record: age 34', seconds=40, scroll=True)
    tap('^It is the same person', scroll=True)
    tap('^I have looked twice', scroll=True, seconds=40)
    see('Done: the worker has a record', seconds=40)
    if not can_sign_in('6000009307'):
        fail('the new mobile of somebody who has a record does not open it')
    done('field tech: somebody who was here before keeps their one record, with their new mobile')
    tap('^Back$', scroll=True)
    tap('^Back$', scroll=True)

    signal(False)
    fresh_start('field')
    see('^On shift since')
    done('field tech: without signal the app still knows the open shift')
    form('Sample Painter', '6000009304')
    see('No signal: signed and saved', seconds=60)
    tap('^Back$', scroll=True)
    tap('^Check out$', scroll=True)
    for _ in range(3):
        adb('emu', 'geo', 'fix', '78.4867', '17.3850')
        time.sleep(1)
    see('Location ±', seconds=60)
    sign()
    see('No signal: signed and saved', seconds=60)
    tap('^Back$', scroll=True)
    tap('^Me$')
    tap('^Sign out$', scroll=True)
    see('Not sent yet: 2')
    shot('field-unsent')
    tap('^Sign out and keep them here$', scroll=True)
    see('Sign in with fingerprint')
    signal(True)
    tap('Sign in with fingerprint')
    unlock()
    see('Check in|Check out|On shift', seconds=40)
    tap('Sync now', scroll=True)
    for left in (3, 2, 1, 0):      # a number gets five codes an hour
        time.sleep(12)
        if can_sign_in('6000009304'):
            break
        if not left:
            fail('the form that was signed without signal is not on the server')
    # later, on the worker's own page: a code, and the number of the card
    tap('Sync now', scroll=True)
    time.sleep(8)
    tap('^Workers$')
    fill(0, 'Painter')
    shell('input', 'keyevent', '111')
    tap('^Sample Painter$', scroll=True)
    tap('^Give a sign-in code$', scroll=True)
    see('^[A-Z0-9]{5}-[A-Z0-9]{5}$', scroll=True)
    tap('^The card$', scroll=True)
    see('Nobody has written down yet that it went to the board', scroll=True)
    tap('^It has gone to the board$', scroll=True)
    see('^Date on the card', scroll=True)
    boxes = sum(b.get('class') == 'android.widget.EditText' for b in nodes())
    fill(boxes - 2, 'ALOSMP/2026/00777')
    shell('input', 'keyevent', '111')
    see('^Date on the card', scroll=True)
    boxes = sum(b.get('class') == 'android.widget.EditText' for b in nodes())
    fill(boxes - 1, time.strftime('%d-%m-%Y', time.gmtime(time.time() - 3 * 86400)))
    shell('input', 'keyevent', '111')
    tap('^The board has approved it$', scroll=True)
    see('^Written down. They can sign in with this number', scroll=True)
    shot('field-card-approved')
    see('^Approved. The card is good until', up=True)
    see('^Date on the card', scroll=True)
    boxes = sum(b.get('class') == 'android.widget.EditText' for b in nodes())
    fill(boxes - 1, time.strftime('%d-%m-%Y', time.gmtime(time.time() - 86400)), instead=True)
    shell('input', 'keyevent', '111')
    tap('^It was renewed on this date$', scroll=True)
    see('^Written down: the card is renewed', scroll=True)
    done('field tech: a sign-in code from the page of a worker, their form sent and approved, and the card renewed')
    tap('^Back$', scroll=True)
    tap('^Workers$')
    tap('^Today$')
    see('^Not checked in$', seconds=30)
    done('field tech: a form and a check-out signed without signal are kept through signing out, and sent afterwards')


def new_key():
    """Signing in with the number gives the phone a new key. What the key before it signed still gets through, and a wrong PIN takes nothing away."""
    staff_in('6000009111')
    see('Check in|Check out|On shift')
    shell('pm', 'grant', 'support.ankita.field.debug', 'android.permission.ACCESS_FINE_LOCATION')
    shell('pm', 'grant', 'support.ankita.field.debug', 'android.permission.ACCESS_COARSE_LOCATION')
    check_in()
    signal(False)
    fresh_start('field')
    see('^On shift since')
    tap('^Check out$', scroll=True)
    for _ in range(3):
        adb('emu', 'geo', 'fix', '78.4867', '17.3850')
        time.sleep(1)
    see('Location ±', seconds=60)
    sign()
    see('No signal: signed and saved', seconds=60)
    tap('^Back$', scroll=True)
    tap('^Me$')
    tap('^Sign out$', scroll=True)
    see('Not sent yet: 1')
    tap('^Sign out and keep them here$', scroll=True)
    see('Sign in with fingerprint')
    signal(True)
    staff_code('6000009111', clean=False)
    see('Enter your staff PIN')
    fill(0, '730518')
    tap('^Sign in$', scroll=True)
    see('This PIN is wrong')
    fresh_start('field')
    see('Sign in with fingerprint')
    done('field tech: a wrong PIN leaves the key of the phone as it was')
    staff_code('6000009111', clean=False)
    see('Enter your staff PIN')
    fill(0, SECRETS['BETA_STAFF_PIN'])
    tap('^Sign in$', scroll=True)
    see('Check in|Check out|On shift', seconds=40)
    tap('Sync now', scroll=True)
    see('Sent \\d+, office review', seconds=60)
    tap('^Workers$')
    tap('^Today$')
    see('^Not checked in$', seconds=30)
    if any(re.search('key this phone no longer has', w) for w in words()):
        fail('what the earlier key signed was refused')
    done('field tech: a check-out signed with the key before is taken after a new sign-in')


def three_checks():
    """Nobody alone, and no two of them, can delete a record for good."""
    admin = staff_token('6000009101')
    rec = call('GET', '/v1/records?registration_no=ALOSMP/2025/01202', admin)['items'][0]['worker_id']
    erase = lambda: call('POST', f'/v1/admin/workers/{rec}/erase', admin, {'reason': 'three checks test'})
    refused(erase, 'an admin alone')
    staff_in('6000009111')
    see('Check in|Check out|On shift')
    done('field tech: signed in with the mobile number and PIN')
    work_on_the_claim()
    tap('^Workers$')
    see('Search name')
    fill(0, 'zzzz')      # empties the list on the phone, so that the search on the server is in sight
    shell('input', 'keyevent', '111')
    see('Card number, phone number or full name')
    fill(1, 'ALOSMP/2025/01202')
    shell('input', 'keyevent', '111')
    tap('Find on the server')
    tap('The worker wants it deleted for good', scroll=True)
    see('Why\\? Write a few words', scroll=True)
    fill(len([n for n in nodes() if n.get('class') == 'android.widget.EditText']) - 1, 'asked at the site')
    shell('input', 'keyevent', '111')
    shot('field-ask-delete')
    tap('Yes, delete it', scroll=True)
    see('You have said yes', scroll=True)
    done('field tech: asked for a record to be deleted')
    refused(erase, 'a field tech and an admin')
    fresh('worker')
    tap('^English$')
    see(W('w_phone_title'))
    fill(0, '6000009001')
    tap(W('w_send_code'))
    see(W('w_otp_title'))
    fill(0, SECRETS['BETA_TESTER_OTP'])
    tap(W('w_verify'))
    see(W('w_many_title'))
    fill(0, '1202')
    tap(W('w_verify'))
    see(W('w_setpin_title'))
    tap(W('w_skip'), scroll=True)
    tap(W('w_tab_record'))
    see('Our staff have asked to delete it', scroll=True)
    tap(W('w_erase_h'), scroll=True)
    see('It will be gone for good')
    shot('worker-delete')
    tap(W('w_erase_b'), scroll=True)
    tap(W('w_erase_yes'))
    see('You said yes')
    shot('worker-deleted-yes')
    done('worker: agreed in the worker app')
    erase()
    done('the admin finished it: worker, field tech and admin have each said yes')


def family():
    """The worker cannot answer any more: hidden, the family with a field tech who sees their papers, then two admins."""
    admin = staff_token('6000009101')
    call('POST', '/v1/admin/access/people', admin, {'name': 'Second Admin', 'phone': '6000009190', 'role_id': '0a000000-0000-4000-8000-000000000001'})
    second = staff_token('6000009190')
    rec = call('GET', '/v1/records?registration_no=ALOSMP/2025/01205', admin)['items'][0]['worker_id']
    erase = lambda who: lambda: call('POST', f'/v1/admin/workers/{rec}/erase', who, {'reason': 'family test'})
    call('DELETE', f'/v1/workers/{rec}?reason=died', admin)
    refused(erase(admin), 'an admin, before the family has said yes,')
    staff_in('6000009111')
    see('Check in|Check out|On shift')
    tap('^Workers$')
    see('Search name')
    fill(0, 'zzzz')
    shell('input', 'keyevent', '111')
    tap('The family wants it deleted for good', scroll=True)
    tap('^The worker has died', scroll=True)
    see('Name of the family member', scroll=True)
    fill(len([n for n in nodes() if n.get('class') == 'android.widget.EditText']) - 1, 'Sample Laxmi')
    shell('input', 'keyevent', '111')
    tap('^Husband or wife', scroll=True)
    tap('^A paper that shows they are family', scroll=True)
    tap('^The family says yes, delete it', scroll=True)
    see('Fill in everything')
    tap('^The death certificate')
    shot('field-family')
    tap('^The family says yes, delete it', scroll=True)
    see('Now two admins have to say yes', scroll=True)
    shot('field-family-yes')
    done('field tech: saw the papers and wrote down the yes of the family')
    refused(erase(admin), 'one admin, after the family,')
    call('POST', f'/v1/admin/workers/{rec}/erasure/approve', admin)
    refused(erase(admin), 'the same admin twice', 'same_person')
    erase(second)()
    done('the second admin finished it: hidden, family, two admins')


def permission():
    """Before a yes in the app the worker sees what it is for, and the yes carries that notice."""
    en = next(l for l in json.load(open(os.path.dirname(os.path.abspath(__file__)) + '/core-android/src/main/res/raw/consent_notice.json'))['languages'] if l['code'] == 'en')
    tap(W('w_tab_record'))
    tap(W('w_consents'), scroll=True)
    see(W('w_consent_research'), scroll=True)
    tap(W('w_consent_give'), scroll=True)
    see('^' + re.escape(en['title']) + '$')
    shot('worker-notice')
    tap('^' + re.escape(en['yes']) + '$', scroll=True, seconds=90)
    see(W('w_consent_research'), scroll=True)
    if any(re.search(W('w_consent_give'), w) for w in words()):
        fail('the yes was not written down')
    done('worker: reads the notice before saying yes to one more thing')


def claim_from_the_phone():
    """A worker starts a claim by tapping, and it is on the server."""
    office = call('POST', '/v1/auth/admin/login', body={'username': 'hyd@demo.bocw.example', 'password': SECRETS['BETA_ADMIN_HYD_PASSWORD']})['access_token']
    call('POST', '/v1/auth/worker/otp/request', body={'phone': '6000009303'})
    me = call('POST', '/v1/auth/worker/otp/verify', body={'phone': '6000009303', 'code': SECRETS['BETA_TESTER_OTP']})['access_token']
    helper = call('GET', '/v1/auth/me', me)['sub']
    call('PUT', f'/v1/workers/{helper}/card', office, {'registration_no': 'ALOSMP/2024/00303', 'approved_on': time.strftime('%Y-%m-%d', time.gmtime(time.time() - 730 * 86400)), 'membership_term': '5y'})
    fresh('worker')
    tap('^English$')
    see(W('w_phone_title'))
    fill(0, '6000009303')
    tap(W('w_send_code'))
    see(W('w_otp_title'))
    fill(0, SECRETS['BETA_TESTER_OTP'])
    tap(W('w_verify'))
    see(W('w_setpin_title'))
    tap(W('w_skip'), scroll=True)
    see(W('w_home_title'))
    tap('^Hospital$', scroll=True)       # marriage and birth depend on who the worker is, which nobody has written down yet
    tap(W('w_start_claim'), scroll=True)
    see('^Hospital. Start a claim for this')
    tap(W('w_start_claim'), scroll=True)
    time.sleep(4)
    shot('worker-claim-started')
    waiting = [c for c in call('GET', '/v1/claims?open=true&limit=200', office)['items'] if c['worker_id'] == helper]
    if [c['status'] for c in waiting] != ['draft']:
        fail('the claim started on the phone is not on the server')
    done('worker: a claim started on the phone waits on the list of the office')
    for _ in range(3):
        if any(re.search(W('w_tab_record'), w) for w in words()):
            break
        tap('^Back$')       # the page of one claim has no row of tabs
    permission()


def work_on_the_claim():
    """The field tech finds it under Today, opens the worker, and writes down that it went to the board."""
    tap('^Claims to work on: ', scroll=True, seconds=60)
    theirs = '^S\\*+ H\\*+|^Sample Helper'
    see(theirs, scroll=True)
    shot('field-claims')
    for _ in range(6):      # the button under this name, not the one of the claim above it
        at = [n for n in nodes() if re.search(theirs, n.get('text') or '')]
        under = [n for n in nodes() if (n.get('text') or n.get('content-desc')) == 'Open this worker' and at and middle(n)[1] > middle(at[0])[1]]
        if under:
            break
        shell('input', 'swipe', '540', '1500', '540', '1200', '300')
        time.sleep(1)
    else:
        fail('no button under the name of the worker')
    x, y = min((middle(n) for n in under), key=lambda p: p[1])
    shell('input', 'tap', str(x), str(y))
    time.sleep(1)
    tap('^Benefits and claims$', scroll=True)
    see('^Started, and not sent to the board yet', scroll=True)
    shot('field-claims-of-worker')
    tap('^It has gone to the board$', scroll=True)
    see('^Written down: the claim has gone to the board', scroll=True)
    tap('^Person, family and nominee$', scroll=True)
    see('^The worker is|^A woman$')      # the page goes to where the part begins, though the one before was long
    tap('^A woman$', scroll=True)
    tap('^Save$', scroll=True)
    see('^Saved', scroll=True)
    shot('field-person')
    done('field tech: worked on the claim that a worker started on their phone, and filled in what was missing about them')
    fresh_start('field')
    see('Check in|Check out|On shift', seconds=40)


def refused(what, who, why='checks_missing'):
    try:
        what()
    except urllib.error.HTTPError as e:
        code = json.load(e).get('code')
        if e.code == 409 and code == why:
            done(f'{who} cannot delete a record for good')
            return
        raise SystemExit(f'FAIL: {who}: {e.code} {code}')
    raise SystemExit(f'FAIL: {who} deleted a record for good')


def staff_token(number):
    call('POST', '/v1/auth/worker/otp/request', body={'phone': number})
    t = call('POST', '/v1/auth/staff/verify', body={'phone': number, 'code': SECRETS['BETA_TESTER_OTP'], 'app': 'office'})
    return call('POST', '/v1/auth/staff/login', body={'ticket': t['ticket'], 'pin': SECRETS['BETA_STAFF_PIN']})['access_token']


def main():
    shell('settings', 'put', 'secure', 'show_ime_with_hard_keyboard', '0')
    for app in ('worker', 'field'):
        adb('install', '-r', f'{sys.argv[1]}/{app}-debug.apk')
    adb('logcat', '-c')
    no_lock()
    shell('locksettings', 'set-pin', LOCK)
    worker()
    office()
    tech()
    enrol()
    claim_from_the_phone()
    new_key()
    three_checks()
    family()
    crash = adb('logcat', '-d', '-b', 'crash').decode(errors='replace')
    if 'support.ankita' in crash:
        print(crash[:3000]); raise SystemExit('FAIL: an app crashed')
    print('APPS WITH SERVER OK')


main()
