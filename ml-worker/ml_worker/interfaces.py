"""Adapter interfaces. Engines are plain Protocols so mocks and vendors are interchangeable."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Literal, Protocol, runtime_checkable

from PIL import Image

ScriptHint = Literal["te", "en"]
Script = Literal["te", "en", "mixed"]
BBox = tuple[float, float, float, float]


@dataclass(frozen=True)
class Zone:
    """A named region of a form page handed to the OCR engine (already cropped by the pipeline)."""

    key: str
    type: str  # text|digits|date|checkbox|choice|table|image
    bbox: BBox  # normalised [x0, y0, x1, y1] on the page
    options: tuple[str, ...] = ()  # checkbox / choice values the engine may return


@dataclass(frozen=True)
class OcrFieldResult:
    value: str
    value_en: str | None
    script: Script | None
    confidence: float


@dataclass(frozen=True)
class AsrResult:
    text: str
    language: str  # ISO 639: hi, bho, te, en ...
    confidence: float


@dataclass(frozen=True)
class TtsAudio:
    """Synthesised speech. mime is the container the api presigned the upload for (audio/wav for now)."""

    data: bytes = field(repr=False)
    mime: str
    duration_ms: int


@dataclass(frozen=True)
class Fact:
    type: str
    value: dict
    confidence: float = 0.0


@runtime_checkable
class OcrEngine(Protocol):
    name: str

    def read_field(self, image: Image.Image, zone: Zone, script_hint: ScriptHint) -> OcrFieldResult:
        """Read one cropped field. value is in the written script; value_en is a transliteration/translation."""

    def read_page(self, image: Image.Image, script_hint: ScriptHint) -> str:
        """Free-text read of a whole page (used for classification / debugging, never for field values)."""


@runtime_checkable
class AsrEngine(Protocol):
    name: str

    def transcribe(self, audio: bytes, language_hint: str | None) -> AsrResult:
        """Transcribe audio. Detects the language when language_hint is None."""


@runtime_checkable
class Translator(Protocol):
    name: str

    def translate(self, text: str, src: str, tgt: str) -> str: ...


@runtime_checkable
class FactExtractor(Protocol):
    name: str

    def extract(self, text_en: str) -> list[Fact]: ...


@runtime_checkable
class TtsEngine(Protocol):
    name: str

    def synthesize(self, text: str, lang: str, voice: str) -> TtsAudio:
        """Speak [text] in [lang] (ISO 639: te, hi, en ...) with [voice] ("default" or an engine-specific id)."""
