"""Mock adapters with realistic fake output (synthetic persona, no real personal data).

The mock OCR ignores pixels entirely: the pipeline still crops and passes real images through.
"""
from __future__ import annotations

import hashlib
import io
import re
import wave

from PIL import Image

from ..interfaces import AsrResult, Fact, OcrFieldResult, ScriptHint, TtsAudio, Zone

# key -> (value as written, English transliteration or None, script, confidence)
_F = tuple[str, str | None, str, float]
MOCK_FORM_VALUES: dict[str, _F] = {
    # page 1
    "enrollment.application_no": ("", None, "en", 0.0),  # office use: blank at capture
    "enrollment.registration_no": ("", None, "en", 0.0),
    "worker.ration_card_no": ("WAP1234567", None, "en", 0.91),
    "worker.aadhaar_no": ("234123412346", None, "en", 0.89),
    "worker.full_name": ("కొండా రామయ్య", "Konda Ramayya", "te", 0.93),
    "worker.phone": ("9000000001", None, "en", 0.95),
    "worker.social_category": ("BC", None, "en", 0.88),
    "worker.dob": ("15/08/1988", None, "en", 0.90),
    "worker.age_declared": ("", None, "en", 0.0),
    "worker.father_or_husband": ("కొండా వెంకయ్య", "Konda Venkayya", "te", 0.90),
    "dependant[0].name": ("కొండా సీతమ్మ", "Konda Seethamma", "te", 0.92),
    "dependant[0].relation": ("భార్య", "Wife", "te", 0.94),
    "dependant[0].age": ("32", None, "en", 0.96),
    "dependant[1].name": ("కొండా అఖిల్", "Konda Akhil", "te", 0.86),
    "dependant[1].relation": ("కుమారుడు", "Son", "te", 0.90),
    "dependant[1].age": ("9", None, "en", 0.93),
    "dependant[2].name": ("కొండా లక్ష్మి", "Konda Lakshmi", "te", 0.58),
    "dependant[2].relation": ("కుమార్తె", "Daughter", "te", 0.88),
    "dependant[2].age": ("5", None, "en", 0.91),
    "nominee[0].name": ("కొండా సీతమ్మ", "Konda Seethamma", "te", 0.92),
    "nominee[0].father_or_husband": ("కొండా రామయ్య", "Konda Ramayya", "te", 0.89),
    "nominee[0].age": ("32", None, "en", 0.95),
    "nominee[0].relation": ("భార్య", "Wife", "te", 0.94),
    "worker.permanent_address": (
        "ఇంటి నెం 4-12, గాంధీ నగర్, ఖమ్మం", "H.No 4-12, Gandhi Nagar, Khammam", "te", 0.81),
    "worker.present_address": (
        "సైట్ క్యాంపు, మాదాపూర్, హైదరాబాద్", "Site Camp, Madhapur, Hyderabad", "te", 0.62),
    "enrollment.acknowledgement_no": ("ACK2026000123", None, "en", 0.92),
    # page 2
    "worker.employer_name": ("శ్రీ సాయి కన్స్ట్రక్షన్స్", "Sri Sai Constructions", "te", 0.87),
    "worker.employer_address": ("మాదాపూర్, హైదరాబాద్", "Madhapur, Hyderabad", "te", 0.80),
    "worker.trade": ("తాపీ మేస్త్రి", "Mason", "te", 0.90),
    "worker.bank_account": ("123456789012", None, "en", 0.94),
    "worker.bank_name": ("State Bank of India", None, "en", 0.96),
    "worker.bank_branch": ("ఖమ్మం మెయిన్", "Khammam Main", "te", 0.85),
    "worker.bank_village_town": ("ఖమ్మం", "Khammam", "te", 0.91),
    "worker.has_janashree_bima": ("false", None, "en", 0.90),
    "worker.has_aam_aadmi_bima": ("true", None, "en", 0.84),
    "worker.has_aarogyasri": ("true", None, "en", 0.93),
    "worker.is_migrant": ("true", None, "en", 0.92),
    "worker.origin_village_town": ("గయ", "Gaya", "te", 0.78),
    "worker.migration_details": ("బీహార్ నుండి 2026 మార్చిలో వచ్చాను", "Came from Bihar in March 2026", "te", 0.74),
    "worker.work_duration_value": ("3", None, "en", 0.95),
    "worker.work_duration_unit": ("months", None, "en", 0.90),
    "enrollment.membership_term": ("1y", None, "en", 0.90),
    "enrollment.fee_paid_on": ("04/12/2026", None, "en", 0.88),
    "enrollment.documents_attached": ("photos,ration,aadhaar", None, "en", 0.86),
    "enrollment.declared_place": ("ఖమ్మం", "Khammam", "te", 0.91),
    "enrollment.declared_on": ("04/12/2026", None, "en", 0.93),
    "enrollment.signature_type": ("signature", None, "en", 0.90),
}


class MockOcrEngine:
    name = "mock-ocr"

    def read_field(self, image: Image.Image, zone: Zone, script_hint: ScriptHint) -> OcrFieldResult:
        if image.width < 1 or image.height < 1:
            raise ValueError("empty crop")
        value, value_en, script, conf = MOCK_FORM_VALUES.get(zone.key, ("", None, "en", 0.0))
        if script_hint == "en" and value_en and script == "te":
            # engine told the field is English-only: return the transliteration as the written value
            return OcrFieldResult(value_en, None, "en", round(conf * 0.9, 2))
        return OcrFieldResult(value, value_en, script, conf)  # type: ignore[arg-type]

    def read_page(self, image: Image.Image, script_hint: ScriptHint) -> str:
        return "తెలంగాణ భవన నిర్మాణ కార్మికుల సంక్షేమ బోర్డు - ఫారం XXVII (mock page text)"


MOCK_ASR_SAMPLES: dict[str, str] = {
    "hi": "मेरी पत्नी सुनीता है, दो बच्चे हैं, मैं मार्च में गया से आया हूँ",
    "bho": "हमार मेहरारू सुनीता बाड़ी, दु गो लइका बाड़न, हम मार्च में गया से आइल बानी",
    "te": "నా భార్య సునీత, ఇద్దరు పిల్లలు, నేను మార్చిలో గయ నుండి వచ్చాను",
}
MOCK_TRANSLATIONS: dict[str, str] = {
    MOCK_ASR_SAMPLES["hi"]: "My wife is Sunita, I have two children, I came from Gaya in March.",
    MOCK_ASR_SAMPLES["bho"]: "My wife is Sunita, I have two children, I came from Gaya in March.",
    MOCK_ASR_SAMPLES["te"]: "My wife is Sunita, I have two children, I came from Gaya in March.",
}


# Spoken questions for the worker app's voice query (asr_query). Test hook: audio bytes starting with
# b"mock-query:<intent>" make the mock "hear" that question; real engines obviously ignore this.
MOCK_QUERY_SAMPLES: dict[str, dict[str, tuple[str, str]]] = {
    "my_schemes": {"te": ("నాకు ఏ పథకాలు వస్తాయి?", "Which schemes can I get?"),
                   "hi": ("मुझे कौन सी योजनाएँ मिल सकती हैं?", "Which schemes can I get?")},
    "claim_status": {"te": ("నా క్లెయిమ్ స్థితి ఏమిటి?", "What is the status of my claim?"),
                     "hi": ("मेरे दावे की स्थिति क्या है?", "What is the status of my claim?")},
    "renewal": {"te": ("నా కార్డు ఎప్పుడు రెన్యువల్ చేయాలి?", "When do I need to renew my card?"),
                "hi": ("मुझे अपना कार्ड कब नवीनीकरण करना है?", "When do I need to renew my card?")},
    "call_ngo": {"te": ("నేను సంస్థతో మాట్లాడాలి.", "I want to talk to the NGO."),
                 "hi": ("मुझे संस्था से बात करनी है।", "I want to talk to the NGO.")},
}
MOCK_QUERY_PREFIX = b"mock-query:"
for _intent, _by_lang in MOCK_QUERY_SAMPLES.items():
    for _orig, _en in _by_lang.values():
        MOCK_TRANSLATIONS[_orig] = _en


class MockAsrEngine:
    name = "mock-asr"

    def transcribe(self, audio: bytes, language_hint: str | None) -> AsrResult:
        if audio.startswith(MOCK_QUERY_PREFIX):
            intent = audio[len(MOCK_QUERY_PREFIX):].decode("ascii", "replace").strip()
            by_lang = MOCK_QUERY_SAMPLES.get(intent, MOCK_QUERY_SAMPLES["my_schemes"])
            lang = language_hint if language_hint in by_lang else "te"
            return AsrResult(by_lang[lang][0], lang, 0.88)
        langs = sorted(MOCK_ASR_SAMPLES)
        lang = language_hint if language_hint in MOCK_ASR_SAMPLES else None
        if lang is None:  # "detect": deterministic from the audio bytes
            lang = langs[hashlib.sha256(audio).digest()[0] % len(langs)]
        return AsrResult(MOCK_ASR_SAMPLES[lang], lang, 0.82 if lang == "bho" else 0.9)


class MockTranslator:
    name = "mock-translate"

    def translate(self, text: str, src: str, tgt: str) -> str:
        if src == tgt:
            return text
        if tgt != "en":
            raise ValueError("mock translator only translates into English")
        return MOCK_TRANSLATIONS.get(text, "[mock translation unavailable]")


_NUM = {"one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6}
_MONTHS = "January|February|March|April|May|June|July|August|September|October|November|December"


class MockFactExtractor:
    """Regex-based stand-in for an LLM extractor; understands the sample sentence shapes."""

    name = "mock-facts"

    def extract(self, text_en: str) -> list[Fact]:
        facts: list[Fact] = []
        if m := re.search(r"\b(?:wife|spouse|husband) is ([A-Z][a-z]+)", text_en):
            facts.append(Fact("spouse", {"name": m.group(1), "relation": "spouse"}, 0.8))
        if m := re.search(r"\b(\d+|" + "|".join(_NUM) + r") (?:children|kids|sons|daughters)\b", text_en, re.I):
            tok = m.group(1).lower()
            facts.append(Fact("children", {"count": int(tok) if tok.isdigit() else _NUM[tok]}, 0.75))
        if m := re.search(r"\bfrom ([A-Z][a-z]+)\b", text_en):
            facts.append(Fact("origin", {"village_town": m.group(1)}, 0.7))
        if m := re.search(r"\b(?:in|during) (" + _MONTHS + r")\b", text_en):
            facts.append(Fact("arrival", {"month": m.group(1)}, 0.7))
        return facts


MOCK_TTS_SAMPLE_RATE = 8000


class MockTtsEngine:
    """Deterministic short WAV (8 kHz mono 16-bit square tone): same text/lang/voice -> byte-identical audio.

    Integer-only synthesis so the golden contract file (size + sha256) is stable on every platform. Never says anything.
    """

    name = "mock-tts"

    def synthesize(self, text: str, lang: str, voice: str) -> TtsAudio:
        if not text.strip():
            raise ValueError("empty text")
        digest = hashlib.sha256(f"{lang}|{voice}|{text}".encode()).digest()
        duration_ms = min(300 + 20 * len(text), 2000)
        half = 4 + digest[0] % 12  # half-period in samples: ~330..1000 Hz
        amp = 3000 + digest[1] * 16
        n = MOCK_TTS_SAMPLE_RATE * duration_ms // 1000
        frames = bytearray()
        for i in range(n):
            v = amp if (i // half) % 2 == 0 else -amp
            frames += v.to_bytes(2, "little", signed=True)
        buf = io.BytesIO()
        with wave.open(buf, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(MOCK_TTS_SAMPLE_RATE)
            w.writeframes(bytes(frames))
        return TtsAudio(buf.getvalue(), "audio/wav", duration_ms)
