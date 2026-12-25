#!/usr/bin/env python3
"""Writes the worker app's shared texts from the words the iPhone app, the sign-in pages and the website already use, so that a worker reads the
same thing everywhere and a native speaker checks a line once.

    python3 apps/tools/worker_texts.py            write apps/{worker,core-android}/src/main/res/values*/shared_texts.xml
    python3 apps/tools/worker_texts.py --check    fail when they do not match (the Android workflow runs this)

Kannada, Odia, Tamil, Urdu and Bhojpuri come from here completely. English, Telugu and Hindi keep their own strings.xml and get only the lines
in NEW. Lines that no other page has are in worker_texts.json.
"""
import json, os, re, sys
from xml.sax.saxutils import escape

root = os.path.join(os.path.dirname(os.path.abspath(__file__)), '../..')
load = lambda *p: json.load(open(os.path.join(root, *p), encoding='utf-8'))
LANGS = {'en': 'values', 'te': 'values-te', 'hi': 'values-hi', 'ur': 'values-ur', 'or': 'values-or', 'ta': 'values-ta', 'kn': 'values-kn', 'bho': 'values-b+bho'}
FULL = ['ur', 'or', 'ta', 'kn', 'bho']
own = load('apps/tools/worker_texts.json')

# Android name: where the line comes from. i the iPhone app, w the sign-in pages, s the website; several are put one after the other.
NEW = {
    'w_st_family': 'w:family_h', 'w_card_filled': 'w:filled', 'w_renewal_over': 'i:renew_over', 'w_renewal_unknown': 'i:renew_unknown', 'w_pin_or': 'w:pin', 'w_checking': 'i:checking', 'w_notgov': 'i:notgov',
    'w_help_soon': 'i:help_us_wait', 'w_help_board': 'i:help_board', 'w_help_board_p': 'i:help_board_p', 'w_help_office': 'i:help_office', 'w_help_free': 'i:help_free',
    'w_help_112': 'i:help_112', 'w_help_181': 'i:help_181', 'w_help_1930': 'i:help_1930', 'w_help_cheat': 'i:sign_cheat',
    'w_q_benefits': 'i:need_benefits', 'w_q_claim': 'i:q_claim', 'w_q_renew': 'i:q_renew', 'w_q_nominee': 'i:q_nominee', 'w_q_school': 'i:q_school', 'w_q_help': 'i:need_help',
    'w_help_complaint': 'i:help_complaint', 'w_help_complaint_soon': 'i:help_complaint_wait',
    'w_b_death_natural': 'i:b_death_nat', 'w_b_death_accidental': 'i:b_death_acc', 'w_b_funeral': 'i:b_funeral', 'w_b_school': 'i:b_school', 'w_b_birth': 'i:b_birth',
    'w_e_code': 'w:e_code', 'w_e_pin': 'w:e_pin', 'w_code_again': 'i:code_again', 'w_claim_why': 'i:c_why', 'w_account_now': 'i:account_now', 'w_account_again': 'i:account_again', 'w_err_account': 'i:e_account', 'w_consent_ask': 'i:p_ask',
    'w_b_marriage': 'i:b_marriage', 'w_b_pension': 'i:b_pension',
    **{'w_r_' + r: 'i:r_' + r for r in ('active', 'active_unlocked', 'unlock_wait', 'unlock_member', 'unlock_age', 'pending_approval', 'no_registration', 'lapsed', 'age_exceeded',
                                        'age_unknown', 'details_missing', 'card_date_missing', 'paused', 'no_nominee', 'no_dependant', 'condition_not_met', 'no_rule', 'claimed')},
}
WORKER = {
    'w_phone_title': 'i:phone_h', 'w_phone_hint': 'i:phone_p', 'w_phone_label': 'i:phone_h', 'w_send_code': 'i:send_code', 'w_use_pin': 'i:use_pin', 'w_otp_title': 'i:otp_h',
    'w_otp_hint': 'i:otp_p', 'w_otp_label': 'w:code', 'w_verify': 'i:next', 'w_setpin_title': 'i:pinset_h', 'w_setpin_hint': 'i:pinset_p', 'w_pin_label': 'i:pin', 'w_pin_again': 'i:pin_again',
    'w_pin_mismatch': 'i:pin_differ', 'w_pin_simple': 'i:pin_simple', 'w_save': 'i:save', 'w_skip': 'i:later', 'w_pinlogin_title': 'i:pinin_h', 'w_sign_in': 'i:m_signin',
    'w_forgot_pin': 'i:forgot', 'w_forgot_title': 'i:reset_h', 'w_forgot_hint': 'i:reset_p', 'w_new_pin': 'i:pin_new', 'w_pin_reset_done': 'i:pin_done', 'w_phone_invalid': 'i:bad_phone',
    'w_wrong_app': 'i:wrong_app', 'w_tab_home': 'i:m_benefits', 'w_tab_claims': 'i:tab_claims', 'w_tab_record': 'i:tab_card', 'w_tab_help': 'i:m_help', 'w_home_title': 'i:ben_h',
    'w_home_empty': 'i:home_none', 'w_chip_active': 'i:st_active', 'w_chip_unlocks': 'i:st_unlocks', 'w_chip_claim': 'i:st_claim', 'w_chip_renewal': 'i:st_renewal',
    'w_chip_claimed': 'i:st_claimed', 'w_chip_not_eligible': 'i:st_no', 'w_chip_unknown': 'i:st_unknown', 'w_amount': 'i:upto', 'w_amount_placeholder': 'i:amount',
    'w_nominee_for': 'i:paid_to', 'w_start_claim': 'i:claim_start', 'w_see_renewal': 'i:renew_how_btn', 'w_ask': 'i:ask', 'w_record_title': 'i:tab_card', 'w_aadhaar_last4': 'i:aadhaar',
    'w_registration_no': 'i:reg_no', 'w_valid_until': 'i:valid', 'w_nominee': 'i:nominee', 'w_family': 'i:family', 'w_my_details': 'i:details', 'w_consents': 'i:perms',
    'w_renewal': 'i:renew_h', 'w_language': 'i:language', 'w_sign_out': 'i:sign_out', 'w_sign_out_confirm': 'i:sign_out_q', 'w_renewal_title': 'i:renew_h', 'w_renewal_due_on': 'i:renew_by',
    'w_renewal_how': 'i:renew_how', 'w_renewal_none': 'i:renew_none', 'w_nominee_title': 'i:nominee', 'w_nominee_none': 'i:nom_none', 'w_edit': 'i:change', 'w_add_person': 'i:add_person',
    'w_remove': 'i:remove', 'w_name': 'i:name', 'w_relation': 'i:relation', 'w_share': 'i:share', 'w_age': 'i:age', 'w_guardian': 'i:guardian', 'w_shares_total': 'i:total',
    'w_err_shares_sum': 'i:e_sum', 'w_err_share_format': 'i:e_share', 'w_err_name': 'i:e_name', 'w_err_relation': 'i:e_relation', 'w_err_guardian': 'i:e_guardian',
    'w_warn_spouse': 'i:w_spouse', 'w_saved': 'i:saved',
    **{'w_rel_' + r: 'i:rel_' + r for r in ('spouse', 'son', 'daughter', 'mother', 'father', 'brother', 'sister', 'grandchild', 'other')},
    'w_family_title': 'i:family', 'w_family_none': 'i:fam_none', 'w_family_note': 'i:fam_note', 'w_student': 'i:student', 'w_claims_title': 'i:tab_claims', 'w_claims_none': 'i:claims_none',
    'w_claim_title': 'i:tab_claims', 'w_claim_status_draft': 'i:c_draft', 'w_claim_status_filed': 'i:c_filed', 'w_claim_status_under_review': 'i:c_under_review', 'w_claim_status_paid': 'i:c_paid',
    'w_claim_status_rejected': 'i:c_rejected', 'w_claim_filed_on': 'i:c_on', 'w_claim_ref': 'i:c_ref', 'w_claim_start_title': 'i:claim_start', 'w_claim_start_pick': 'i:c_which',
    'w_claim_start_none': 'i:c_nothing', 'w_claim_start_confirm': '=%1$s. +i:c_q+= +i:c_q_p', 'w_claim_started': 'i:c_draft', 'w_details_title': 'i:details', 'w_present_address': 'i:address',
    'w_bank_account': 'i:account', 'w_bank_name': 'i:bank', 'w_ifsc': 'i:ifsc', 'w_err_ifsc': 'i:e_ifsc', 'w_details_note': 'i:details_note', 'w_consents_title': 'i:perms',
    'w_consent_enrollment': 'i:p_enrollment', 'w_consent_benefit_tracking': 'i:p_benefit_tracking', 'w_consent_research': 'i:p_research', 'w_consent_given': 'i:p_given', 'w_consent_off': 'i:p_off',
    'w_consent_give': 'i:p_allow', 'w_consent_withdraw': 'i:p_stop', 'w_consent_required': 'i:p_needed', 'w_consent_withdraw_tracking': 'i:p_stop_track_q',
    'w_consent_withdraw_research': 'i:p_stop_research_q', 'w_help_title': 'i:m_help', 'w_help_call': 'i:call_us', 'w_help_whatsapp': 'i:whatsapp', 'w_ask_title': 'i:ask', 'w_ask_hint': 'i:ask_p',
    'w_ask_speak': 'i:speak', 'w_ask_heard': 'i:heard', 'w_ask_not_understood': 'i:ask_sorry', 'w_ask_no_mic': 'i:mic_off', 'w_staff_wrong_code': 'w:e_code', 'w_many_title': 'i:many_h',
    'w_many_hint': 'i:many_p', 'w_last_digits': 'i:last', 'w_last_wrong': 'i:e_last', 'w_last_whole': 'i:e_whole', 'w_staff_use': 'i:staff_use', 'w_staff_title': 'i:staff_h',
    'w_staff_hint': 'i:staff_p', 'w_staff_wrong': 'i:e_staff', 'w_card_use': 'i:reg_use', 'w_card_label': 'w:card_no', 'w_card_wrong': 'i:e_reg', 'w_card_approved': 'i:given',
    'w_card_got': 'i:got_yes', 'w_card_not_got': 'i:got_no', 'w_card_waiting': 'i:checked', 'w_card_renewing': 'i:renewing', 'w_card_refused': 'i:refused', 'w_card_none': 'i:card_none',
    'w_camps': 'i:camps_h', 'w_camp_no_date': 'i:camp_date_no', 'w_erase_h': 'i:x_h', 'w_erase_p': 'i:x_p', 'w_erase_card': 'i:x_card', 'w_erase_who': 'i:x_who', 'w_erase_b': 'i:x_b',
    'w_erase_yes': 'i:x_yes', 'w_erase_no': 'i:x_no', 'w_erase_asked': 'i:x_asked', 'w_erase_wait': 'i:x_wait', 'w_erase_kept': 'i:x_kept', 'w_staff_number': 'i:e_no_record',
    **{k: 'o' for k in ('app_name', 'w_lang_title', 'w_voice_unavailable', 'w_phone_use')},
}
CORE = {
    'core_beta_notice': 'i:beta', 'core_listen': 'i:listen', 'core_stop': 'i:stop', 'core_back': 'i:back', 'core_retry': 'i:retry', 'core_take_me_back': 'i:no_back',
    'core_offline_saved': 'i:offline', 'core_err_offline': 'i:e_offline', 'core_err_session': 'i:e_session', 'core_err_forbidden': 'i:e_forbidden', 'core_err_not_found': 'i:e_missing',
    'core_err_conflict': 'i:e_conflict', 'core_err_validation': 'i:e_check', 'core_err_rate_limited': 'i:e_wait', 'core_err_generic': 'i:e_general',
    **{k: 'o' for k in own['or'] if k.startswith('core_')},
}


def names(path):
    return re.findall(r'<string name="(\w+)">', open(os.path.join(root, path), encoding='utf-8').read())


def line(lang, name, src, texts):
    if src == 'o':
        return own[lang][name]
    out = ''
    for part in src.split('+'):
        out += part[1:] if part[0] == '=' else texts[part[0]][part[2:]]
    if re.search(r'\{\d\}|%\d\$', out):          # a line with values: {0} becomes %1$s and a bare per cent sign is doubled
        out = re.sub(r'%(?!\d\$)', '%%', out)
        out = re.sub(r'\{(\d)\}', lambda m: f'%{int(m[1]) + 1}$s', out)
    return out


def xml(lines):
    said = lambda v: escape(v).replace('\\', '\\\\').replace("'", "\\'").replace('"', '\\"')
    return ('<?xml version="1.0" encoding="utf-8"?>\n<!-- Written by apps/tools/worker_texts.py from the words of the iPhone app and the website. Change them there, then run it. -->\n<resources>\n'
            + ''.join(f'    <string name="{k}">{said(v)}</string>\n' for k, v in lines) + '</resources>\n')


def main():
    made = {}
    for lang, folder in LANGS.items():
        texts = {'i': load(f'ios/Ankita/Text/{lang}.json'), 'w': load(f'web/src/text/{lang}.json'), 's': load(f'site/src/text/{lang}.json')}
        for app, mine in (('worker', {**NEW, **(WORKER if lang in FULL else {})}), ('core-android', CORE if lang in FULL else {})):
            if not mine:
                continue
            if lang in FULL:
                want = set(names(f'apps/{app}/src/main/res/values/strings.xml')) | (set(NEW) if app == 'worker' else set())
                if want != set(mine):
                    sys.exit(f'{app}: without a line in worker_texts.py: {sorted(want - set(mine))}; not in values/strings.xml: {sorted(set(mine) - want)}')
            made[f'apps/{app}/src/main/res/{folder}/shared_texts.xml'] = xml((k, line(lang, k, src, texts)) for k, src in mine.items())
    wrong = []
    for path, text in made.items():
        p = os.path.join(root, path)
        if '--check' in sys.argv:
            if not os.path.exists(p) or open(p, encoding='utf-8').read() != text:
                wrong.append(path)
        else:
            os.makedirs(os.path.dirname(p), exist_ok=True)
            open(p, 'w', encoding='utf-8').write(text)
    if wrong:
        sys.exit('run apps/tools/worker_texts.py; out of date: ' + ', '.join(wrong))
    print(f'{len(made)} files, {len(NEW) + len(WORKER) + len(CORE)} lines in each of {len(FULL)} languages')


main()
