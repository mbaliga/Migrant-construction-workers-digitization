"""OCR and ASR job pipelines. Pure functions of (payload, bytes, engines): no network, no logging of values."""
from __future__ import annotations

import io
from collections.abc import Callable
from dataclasses import asdict

from PIL import Image, ImageOps, UnidentifiedImageError

from .interfaces import AsrEngine, FactExtractor, OcrEngine, Translator, Zone
from .template import ExpandedField, FormTemplate, TemplateRegistry


class JobError(RuntimeError):
    """A failure whose message is safe to report back to the api (contains no personal data)."""


def crop_zone(image: Image.Image, bbox: tuple[float, float, float, float]) -> Image.Image:
    w, h = image.size
    x0, y0, x1, y1 = bbox
    box = (int(x0 * w), int(y0 * h), max(int(x0 * w) + 1, int(x1 * w)), max(int(y0 * h) + 1, int(y1 * h)))
    return image.crop(box)


def _open_image(data: bytes) -> Image.Image:
    try:
        img = Image.open(io.BytesIO(data))
        img.load()
    except (UnidentifiedImageError, OSError) as exc:
        raise JobError("scan is not a readable image") from exc
    return ImageOps.exif_transpose(img).convert("RGB")


def run_ocr(payload: dict, fetch: Callable[[str], bytes], ocr: OcrEngine, templates: TemplateRegistry) -> dict:
    try:
        template: FormTemplate = templates.get(payload["template"])
        page = int(payload["page"])
        fields = template.expand(page)
    except KeyError as exc:
        raise JobError("unknown template or page") from exc
    hints: dict[str, str] = payload.get("script_hints") or {}
    image = _open_image(fetch(payload["object_url"]))

    results: list[dict] = []
    for f in fields:
        if f.type in ("image", "table"):  # photo/signature are stored as crops later, not OCR'd
            continue
        results.extend(_read_one(image, f, hints, ocr))
    return {"engine": ocr.name, "fields": results}


def _read_one(image: Image.Image, f: ExpandedField, hints: dict[str, str], ocr: OcrEngine) -> list[dict]:
    hint = hints.get(f.key, f.script_hint)
    if hint not in ("te", "en"):
        hint = f.script_hint
    crop = crop_zone(image, f.bbox)
    zone = Zone(key=f.key, type=f.type, bbox=f.bbox, options=f.options)
    r = ocr.read_field(crop, zone, hint)  # type: ignore[arg-type]
    if not r.value:  # blank cell: nothing to write back
        return []
    return [{
        "field_key": f.key,
        "value": r.value,
        "value_en": r.value_en,
        "script": r.script,
        "confidence": round(float(r.confidence), 4),
        "bbox": [round(v, 4) for v in f.bbox],
    }]


def run_asr(payload: dict, fetch: Callable[[str], bytes], asr: AsrEngine, translator: Translator,
            extractor: FactExtractor) -> dict:
    audio = fetch(payload["audio_url"])
    if not audio:
        raise JobError("audio is empty")
    heard = asr.transcribe(audio, payload.get("language_hint"))  # detects language when no hint
    text_en = heard.text if heard.language == "en" else translator.translate(heard.text, heard.language, "en")
    facts = extractor.extract(text_en)
    return {
        "engine": f"{asr.name}+{translator.name}",
        "detected_language": heard.language,
        "transcript_orig": heard.text,
        "transcript_en": text_en,
        "confidence": round(float(heard.confidence), 4),
        "facts": [asdict(f) for f in facts],
    }
