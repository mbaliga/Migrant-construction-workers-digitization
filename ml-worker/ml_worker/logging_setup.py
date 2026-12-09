"""Structured JSON logging with a scrubber. Call sites pass ids/counts only; the scrubber is the backstop."""
from __future__ import annotations

import json
import logging
import re
import sys
from datetime import UTC, datetime
from typing import Any

SENSITIVE_KEYS = frozenset(
    {"value", "value_en", "text", "text_en", "transcript", "transcript_orig", "transcript_en", "facts",
     "fields", "audio", "image", "name", "phone", "address", "payload", "object_url", "audio_url", "content_path",
     "token", "api_key", "authorization", "password"}
)
_INDIC = re.compile(r"[ऀ-෿]+")  # Devanagari .. Sinhala blocks (covers Telugu, Hindi, Bhojpuri)
_LONG_NUM = re.compile(r"\d[\d \-]{4,}\d")
_URL_QUERY = re.compile(r"(https?://[^\s?\"']+)\?[^\s\"']*")
_EMAIL = re.compile(r"[\w.+-]+@[\w-]+\.[\w.]+")


def scrub_text(s: str) -> str:
    s = _URL_QUERY.sub(r"\1?[redacted]", s)  # presigned URLs carry credentials in the query string
    s = _EMAIL.sub("[email]", s)
    s = _LONG_NUM.sub("[num]", s)
    return _INDIC.sub("[indic]", s)


def scrub(obj: Any) -> Any:
    if isinstance(obj, dict):
        return {k: "[redacted]" if k.lower() in SENSITIVE_KEYS else scrub(v) for k, v in obj.items()}
    if isinstance(obj, list | tuple):
        return [scrub(v) for v in obj]
    if isinstance(obj, str):
        return scrub_text(obj)
    return obj


class JsonFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        doc: dict[str, Any] = {
            "ts": datetime.fromtimestamp(record.created, UTC).isoformat(timespec="milliseconds"),
            "level": record.levelname,
            "logger": record.name,
            "msg": scrub_text(record.getMessage()),
        }
        ctx = getattr(record, "ctx", None)
        if isinstance(ctx, dict):
            doc.update(scrub(ctx))
        if record.exc_info and record.exc_info[0] is not None:
            doc["exc_type"] = record.exc_info[0].__name__  # never the message: it may echo values
        return json.dumps(doc, ensure_ascii=True, default=str)


def configure_logging(level: int = logging.INFO) -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(JsonFormatter())
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level)
    logging.getLogger("httpx").setLevel(logging.WARNING)  # httpx logs full URLs (presigned)
