"""FastAPI app: /healthz, /v1/process-once, /metrics-lite, plus the background poller."""
from __future__ import annotations

import hmac
import logging
import threading
from contextlib import asynccontextmanager

import httpx
from fastapi import FastAPI, Header, HTTPException

from .api_client import ApiClient, ApiError
from .config import Settings
from .factory import build_asr, build_fact_extractor, build_ocr, build_translator, build_tts
from .logging_setup import configure_logging
from .metrics import Metrics
from .runner import JobRunner
from .template import TemplateRegistry

log = logging.getLogger(__name__)


def build_runner(settings: Settings, client: httpx.Client | None = None, metrics: Metrics | None = None,
                 sleep=None) -> JobRunner:
    """Builds engines first, so a forbidden (non-India) endpoint aborts startup with a clear error."""
    ocr, asr = build_ocr(settings), build_asr(settings)
    translator, extractor = build_translator(settings), build_fact_extractor(settings)
    tts = build_tts(settings)
    client = client or httpx.Client(timeout=settings.http_timeout_s)
    kw = {"sleep": sleep} if sleep else {}
    api = ApiClient(settings.api_base_url, settings.service_token, client, settings.max_retries,
                    settings.backoff_base_s, worker_id=settings.worker_id, **kw)
    return JobRunner(settings, api, ocr, asr, translator, extractor, TemplateRegistry(settings.template_dir),
                     metrics, tts=tts)


def create_app(settings: Settings | None = None, runner: JobRunner | None = None) -> FastAPI:
    settings = settings or Settings.from_env()
    runner = runner or build_runner(settings)
    stop = threading.Event()
    thread: threading.Thread | None = None

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        nonlocal thread
        if settings.poller_enabled:
            thread = threading.Thread(target=runner.run_forever, args=(stop,), name="poller", daemon=True)
            thread.start()
        yield
        stop.set()
        if thread:
            thread.join(timeout=5)

    app = FastAPI(title="ml-worker", version="0.1.0", lifespan=lifespan)

    @app.get("/healthz")
    def healthz() -> dict:
        return {"status": "ok", "ocr_engine": runner.ocr.name, "asr_engine": runner.asr.name,
                "tts_engine": runner.tts.name if runner.tts else None,
                "poller": bool(thread and thread.is_alive())}

    @app.get("/metrics-lite")
    def metrics_lite() -> dict[str, int]:
        return runner.metrics.snapshot()

    @app.post("/v1/process-once")
    def process_once(x_service_token: str = Header(default="")) -> dict[str, int]:
        if not settings.service_token or not hmac.compare_digest(x_service_token, settings.service_token):
            raise HTTPException(status_code=403, detail="invalid service token")
        try:
            return runner.process_once()
        except ApiError as exc:
            raise HTTPException(status_code=502, detail=str(exc)) from exc

    return app


def app_factory() -> FastAPI:
    configure_logging()
    return create_app()
