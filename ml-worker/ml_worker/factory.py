"""Adapter selection by environment (OCR_ENGINE=mock|bhashini, ASR_ENGINE, TRANSLATOR, FACT_EXTRACTOR)."""
from __future__ import annotations

from .adapters.bhashini import BhashiniAsrEngine, BhashiniOcrEngine, BhashiniTranslator
from .adapters.mock import MockAsrEngine, MockFactExtractor, MockOcrEngine, MockTranslator
from .config import ConfigError, Settings
from .interfaces import AsrEngine, FactExtractor, OcrEngine, Translator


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
