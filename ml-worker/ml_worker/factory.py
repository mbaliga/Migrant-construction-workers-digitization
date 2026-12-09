"""Adapter selection by environment (OCR_ENGINE=mock|bhashini, ASR_ENGINE, TRANSLATOR, FACT_EXTRACTOR, TTS_ENGINE)."""
from __future__ import annotations

from .adapters.bhashini import BhashiniAsrEngine, BhashiniOcrEngine, BhashiniTranslator, BhashiniTtsEngine
from .adapters.mock import MockAsrEngine, MockFactExtractor, MockOcrEngine, MockTranslator, MockTtsEngine
from .config import ConfigError, Settings
from .interfaces import AsrEngine, FactExtractor, OcrEngine, Translator, TtsEngine


def _pick(kind: str, name: str, table: dict):
    try:
        return table[name]
    except KeyError:
        raise ConfigError(f"unknown {kind} '{name}'; expected one of {sorted(table)}") from None


def build_ocr(s: Settings) -> OcrEngine:
    cls = _pick("OCR_ENGINE", s.ocr_engine, {"mock": MockOcrEngine, "bhashini": BhashiniOcrEngine})
    return cls() if cls is MockOcrEngine else cls(s.bhashini, s.endpoint_policy)


def build_asr(s: Settings) -> AsrEngine:
    cls = _pick("ASR_ENGINE", s.asr_engine, {"mock": MockAsrEngine, "bhashini": BhashiniAsrEngine})
    return cls() if cls is MockAsrEngine else cls(s.bhashini, s.endpoint_policy)


def build_translator(s: Settings) -> Translator:
    cls = _pick("TRANSLATOR", s.translator, {"mock": MockTranslator, "bhashini": BhashiniTranslator})
    return cls() if cls is MockTranslator else cls(s.bhashini, s.endpoint_policy)


def build_fact_extractor(s: Settings) -> FactExtractor:
    _pick("FACT_EXTRACTOR", s.fact_extractor, {"mock": MockFactExtractor})  # LLM extractor is future work
    return MockFactExtractor()


def build_tts(s: Settings) -> TtsEngine:
    cls = _pick("TTS_ENGINE", s.tts_engine, {"mock": MockTtsEngine, "bhashini": BhashiniTtsEngine})
    return cls() if cls is MockTtsEngine else cls(s.bhashini, s.endpoint_policy)
