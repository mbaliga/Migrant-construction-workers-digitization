"""Bhashini (ULCA / Dhruva pipeline) adapter SKELETONS.

SKELETON: request/response shapes follow the public Bhashini pipeline API from memory and have NOT been
verified against the live service (no credentials, no real calls in tests). Service ids, language-code
mapping, auth header form and error handling need work before production (docs/TODO-PRODUCTION.md).

Each constructor enforces the India-only endpoint guard and fails fast with NonIndiaEndpointError.
"""
from __future__ import annotations

import base64
import io
import wave

import httpx
from PIL import Image

from ..config import BhashiniConfig
from ..endpoint_guard import EndpointPolicy
from ..interfaces import AsrResult, OcrFieldResult, ScriptHint, TtsAudio, Zone

_LANG = {"te": "te", "en": "en", "hi": "hi", "bho": "bho"}  # PLACEHOLDER mapping, ISO 639 -> Bhashini codes


class _BhashiniBase:
    task: str = ""
    adapter: str = "bhashini"

    def __init__(self, cfg: BhashiniConfig, policy: EndpointPolicy, client: httpx.Client | None = None):
        policy.check(self.adapter, cfg.endpoint)  # raises NonIndiaEndpointError
        if not (cfg.user_id and cfg.api_key):
            raise ValueError("BHASHINI_USER_ID and BHASHINI_API_KEY are required for the bhashini adapters")
        self.cfg = cfg
        self._client = client or httpx.Client(timeout=cfg.timeout_s)

    def _pipeline(self, task_config: dict, input_data: dict) -> dict:
        body = {"pipelineTasks": [{"taskType": self.task, "config": task_config}], "inputData": input_data}
        headers = {"Authorization": self.cfg.api_key, "userID": self.cfg.user_id}
        resp = self._client.post(self.cfg.endpoint, json=body, headers=headers)
        resp.raise_for_status()
        out = resp.json().get("pipelineResponse") or []
        if not out:
            raise RuntimeError(f"bhashini {self.task}: empty pipeline response")
        return out[0]

    def _call(self, task_config: dict, input_data: dict) -> dict:
        out = self._pipeline(task_config, input_data)
        if not out.get("output"):
            raise RuntimeError(f"bhashini {self.task}: empty pipeline response")
        return out["output"][0]


class BhashiniOcrEngine(_BhashiniBase):
    """SKELETON OCR via Bhashini. Field crops are sent as base64 PNG."""

    name = "bhashini-ocr"
    task = "ocr"
    adapter = "bhashini-ocr"

    def read_field(self, image: Image.Image, zone: Zone, script_hint: ScriptHint) -> OcrFieldResult:
        buf = io.BytesIO()
        image.save(buf, format="PNG")
        out = self._call(
            {"language": {"sourceLanguage": _LANG[script_hint], "sourceScriptCode": script_hint},
             "serviceId": self.cfg.ocr_service_id},
            {"image": [{"imageContent": base64.b64encode(buf.getvalue()).decode()}]},
        )
        text = out.get("source", "")
        # SKELETON: Bhashini OCR returns no per-field confidence; transliteration needs a second call.
        return OcrFieldResult(text, None, script_hint, 0.5 if text else 0.0)

    def read_page(self, image: Image.Image, script_hint: ScriptHint) -> str:
        return self.read_field(image, Zone("page", "text", (0, 0, 1, 1)), script_hint).value


class BhashiniAsrEngine(_BhashiniBase):
    """SKELETON ASR via Bhashini. Language detection (language_hint=None) is NOT implemented."""

    name = "bhashini-asr"
    task = "asr"
    adapter = "bhashini-asr"

    def transcribe(self, audio: bytes, language_hint: str | None) -> AsrResult:
        if not language_hint:
            raise NotImplementedError("SKELETON: Bhashini language identification is not wired up")
        out = self._call(
            {"language": {"sourceLanguage": _LANG.get(language_hint, language_hint)},
             "serviceId": self.cfg.asr_service_id, "audioFormat": "wav", "samplingRate": 16000},
            {"audio": [{"audioContent": base64.b64encode(audio).decode()}]},
        )
        return AsrResult(out.get("source", ""), language_hint, 0.5)


class BhashiniTranslator(_BhashiniBase):
    """SKELETON translation via Bhashini (NMT)."""

    name = "bhashini-translate"
    task = "translation"
    adapter = "bhashini-translate"

    def translate(self, text: str, src: str, tgt: str) -> str:
        if src == tgt:
            return text
        out = self._call(
            {"language": {"sourceLanguage": _LANG.get(src, src), "targetLanguage": _LANG.get(tgt, tgt)},
             "serviceId": self.cfg.translation_service_id},
            {"input": [{"source": text}]},
        )
        return out.get("target", "")


class BhashiniTtsEngine(_BhashiniBase):
    """SKELETON TTS via Bhashini (BHASHINI_TTS_SERVICE_ID). Inherits the India-only endpoint guard.

    Voice mapping is a PLACEHOLDER ("default" -> female). The response audio is expected as base64 WAV in
    pipelineResponse[0].audio[0].audioContent; anything that is not WAV is refused (the api presigned audio/wav).
    """

    name = "bhashini-tts"
    task = "tts"
    adapter = "bhashini-tts"
    _VOICES = {"default": "female", "female": "female", "male": "male"}  # PLACEHOLDER

    def synthesize(self, text: str, lang: str, voice: str) -> TtsAudio:
        if not self.cfg.tts_service_id:
            raise ValueError("BHASHINI_TTS_SERVICE_ID is required for TTS_ENGINE=bhashini")
        out = self._pipeline(
            {"language": {"sourceLanguage": _LANG.get(lang, lang)}, "serviceId": self.cfg.tts_service_id,
             "gender": self._VOICES.get(voice, "female"), "samplingRate": 22050},
            {"input": [{"source": text}]},
        )
        audio = (out.get("audio") or [{}])[0].get("audioContent")
        if not audio:
            raise RuntimeError("bhashini tts: empty audio")
        data = base64.b64decode(audio)
        try:
            with wave.open(io.BytesIO(data), "rb") as w:
                duration_ms = int(w.getnframes() * 1000 / max(1, w.getframerate()))
        except (wave.Error, EOFError) as exc:
            raise RuntimeError("bhashini tts: audio is not WAV") from exc
        return TtsAudio(data, "audio/wav", duration_ms)
