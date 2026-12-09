"""OCR, ASR, TTS and spoken-query job pipelines. Pure functions of (payload, bytes, engines): no network of their own
(fetch/upload are injected), no logging of values."""
from __future__ import annotations

import hashlib
import io
from collections.abc import Callable
from dataclasses import asdict

from PIL import Image, ImageOps, UnidentifiedImageError

from .interfaces import AsrEngine, FactExtractor, OcrEngine, Translator, TtsEngine, Zone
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
    image = _open_image(fetch(payload["content_path"]))  # decrypted by the api; the ml-worker never holds keys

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
    audio = fetch(payload["content_path"])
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


TTS_MAX_TEXT = 1000


def run_asr_query(payload: dict, fetch: Callable[[str], bytes], asr: AsrEngine, translator: Translator,
                  extractor: FactExtractor) -> dict:
    """A worker's spoken question: same transcription path as a voice note (the api matches the intent)."""
    return run_asr(payload, fetch, asr, translator, extractor)


def run_tts(payload: dict, tts: TtsEngine, upload: Callable[[str, dict, bytes], None]) -> dict:
    """Synthesise and PUT the audio to the api's presigned URL. The ml-worker never holds storage credentials."""
    text = payload.get("text") or ""
    if not text.strip():
        raise JobError("text is empty")
    if len(text) > TTS_MAX_TEXT:
        raise JobError("text is too long")
    want = payload.get("content_type") or "audio/wav"
    audio = tts.synthesize(text, payload.get("lang") or "en", payload.get("voice") or "default")
    if audio.mime != want:
        raise JobError(f"engine produced {audio.mime}, upload was presigned for {want}")
    if not audio.data:
        raise JobError("engine produced no audio")
    headers = dict(payload.get("put_headers") or {})
    headers.setdefault("content-type", want)
    upload(payload["put_url"], headers, audio.data)
    return {
        "engine": tts.name,
        "mime": audio.mime,
        "bytes": len(audio.data),
        "sha256": hashlib.sha256(audio.data).hexdigest(),
        "duration_ms": int(audio.duration_ms),
    }
