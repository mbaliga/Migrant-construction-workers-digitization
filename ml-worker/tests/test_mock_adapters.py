import re

from PIL import Image

from ml_worker.adapters.mock import MockAsrEngine, MockFactExtractor, MockOcrEngine, MockTranslator
from ml_worker.interfaces import AsrEngine, FactExtractor, OcrEngine, Translator, Zone

TELUGU = re.compile(r"[ఀ-౿]")
IMG = Image.new("RGB", (50, 20))


def z(key, typ="text"):
    return Zone(key, typ, (0, 0, 1, 1))


def test_protocols_satisfied():
    assert isinstance(MockOcrEngine(), OcrEngine)
    assert isinstance(MockAsrEngine(), AsrEngine)
    assert isinstance(MockTranslator(), Translator)
    assert isinstance(MockFactExtractor(), FactExtractor)


def test_telugu_value_with_transliteration():
    r = MockOcrEngine().read_field(IMG, z("worker.full_name"), "te")
    assert TELUGU.search(r.value) and r.script == "te"
    assert r.value_en and not TELUGU.search(r.value_en) and 0 < r.confidence <= 1


def test_english_hint_returns_latin():
    r = MockOcrEngine().read_field(IMG, z("worker.full_name"), "en")
    assert r.script == "en" and not TELUGU.search(r.value)


def test_digits_and_checkbox_states():
    e = MockOcrEngine()
    assert e.read_field(IMG, z("worker.phone", "digits"), "en").value.isdigit()
    assert e.read_field(IMG, z("worker.social_category", "checkbox"), "en").value == "BC"
    assert e.read_field(IMG, z("worker.has_aarogyasri", "checkbox"), "en").value == "true"


def test_dependants_table_plausible():
    e = MockOcrEngine()
    rows = [(e.read_field(IMG, z(f"dependant[{i}].{c}"), "te")) for i in range(3) for c in ("name", "relation", "age")]
    assert rows[0].value_en == "Konda Seethamma" and rows[1].value_en == "Wife" and rows[2].value == "32"
    assert e.read_field(IMG, z("dependant[4].name"), "te").value == ""  # empty row


def test_asr_languages_and_translation():
    asr, tr = MockAsrEngine(), MockTranslator()
    for lang in ("hi", "bho", "te"):
        r = asr.transcribe(b"x", lang)
        assert r.language == lang and r.text
        assert tr.translate(r.text, lang, "en").startswith("My wife is Sunita")
    assert asr.transcribe(b"same", None).language == asr.transcribe(b"same", None).language


def test_fact_extraction():
    facts = {f.type: f.value for f in MockFactExtractor().extract(
        "My wife is Sunita, I have two children, I came from Gaya in March.")}
    assert facts["spouse"]["name"] == "Sunita" and facts["children"]["count"] == 2
    assert facts["origin"]["village_town"] == "Gaya" and facts["arrival"]["month"] == "March"
