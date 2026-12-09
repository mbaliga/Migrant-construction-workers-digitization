"""Environment-driven settings. Everything is read from a mapping so tests never touch os.environ."""
from __future__ import annotations

import os
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

from .endpoint_guard import EndpointPolicy

DEFAULT_BHASHINI_ENDPOINT = "https://dhruva-api.bhashini.gov.in/services/inference/pipeline"


class ConfigError(ValueError):
    pass


def _bool(v: str | None, default: bool) -> bool:
    if v is None or v.strip() == "":
        return default
    return v.strip().lower() in ("1", "true", "yes", "on")


def _list(v: str | None) -> tuple[str, ...]:
    return tuple(p.strip() for p in (v or "").split(",") if p.strip())


@dataclass(frozen=True)
class BhashiniConfig:
    user_id: str = ""
    api_key: str = field(default="", repr=False)
    endpoint: str = DEFAULT_BHASHINI_ENDPOINT
    ocr_service_id: str = ""
    asr_service_id: str = ""
    translation_service_id: str = ""
    tts_service_id: str = ""
    timeout_s: float = 30.0


@dataclass(frozen=True)
class Settings:
    api_base_url: str = "http://localhost:8080"
    service_token: str = field(default="", repr=False)
    worker_id: str = "ml-worker-1"
    kinds: tuple[str, ...] = ("ocr", "asr", "tts", "asr_query")
    ocr_engine: str = "mock"
    asr_engine: str = "mock"
    translator: str = "mock"
    fact_extractor: str = "mock"
    tts_engine: str = "mock"
    poll_interval_s: float = 2.0
    claim_max: int = 5
    http_timeout_s: float = 30.0
    job_timeout_s: float = 120.0
    max_retries: int = 3
    backoff_base_s: float = 0.5
    template_dir: Path = Path("templates")
    poller_enabled: bool = True
    allow_non_india_endpoints: bool = False
    extra_allowed_hosts: tuple[str, ...] = ()
    bhashini: BhashiniConfig = field(default_factory=BhashiniConfig)

    @property
    def endpoint_policy(self) -> EndpointPolicy:
        return EndpointPolicy(self.allow_non_india_endpoints, self.extra_allowed_hosts)

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> Settings:
        e = os.environ if env is None else env
        g = e.get
        try:
            return cls(
                api_base_url=g("API_BASE_URL", cls.api_base_url).rstrip("/"),
                service_token=g("ML_SERVICE_TOKEN", ""),
                worker_id=g("WORKER_ID", cls.worker_id),
                kinds=_list(g("JOB_KINDS")) or cls.kinds,
                ocr_engine=g("OCR_ENGINE", "mock").lower(),
                asr_engine=g("ASR_ENGINE", "mock").lower(),
                translator=g("TRANSLATOR", "mock").lower(),
                fact_extractor=g("FACT_EXTRACTOR", "mock").lower(),
                tts_engine=g("TTS_ENGINE", "mock").lower(),
                poll_interval_s=float(g("POLL_INTERVAL_S", "2")),
                claim_max=int(g("CLAIM_MAX", "5")),
                http_timeout_s=float(g("HTTP_TIMEOUT_S", "30")),
                job_timeout_s=float(g("JOB_TIMEOUT_S", "120")),
                max_retries=int(g("MAX_RETRIES", "3")),
                backoff_base_s=float(g("BACKOFF_BASE_S", "0.5")),
                template_dir=Path(g("TEMPLATE_DIR", "templates")),
                poller_enabled=_bool(g("POLLER_ENABLED"), True),
                allow_non_india_endpoints=_bool(g("ALLOW_NON_INDIA_ENDPOINTS"), False),
                extra_allowed_hosts=_list(g("EXTRA_ALLOWED_ENDPOINT_HOSTS")),
                bhashini=BhashiniConfig(
                    user_id=g("BHASHINI_USER_ID", ""),
                    api_key=g("BHASHINI_API_KEY", ""),
                    endpoint=g("BHASHINI_ENDPOINT", DEFAULT_BHASHINI_ENDPOINT),
                    ocr_service_id=g("BHASHINI_OCR_SERVICE_ID", ""),
                    asr_service_id=g("BHASHINI_ASR_SERVICE_ID", ""),
                    translation_service_id=g("BHASHINI_TRANSLATION_SERVICE_ID", ""),
                    tts_service_id=g("BHASHINI_TTS_SERVICE_ID", ""),
                    timeout_s=float(g("BHASHINI_TIMEOUT_S", "30")),
                ),
            )
        except ValueError as exc:  # bad number in env
            raise ConfigError(f"invalid environment configuration: {exc}") from exc
