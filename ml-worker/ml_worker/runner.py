"""Job loop: claim -> fetch the decrypted input from the api -> process -> write back.

Failures become status=failed results.
"""
from __future__ import annotations

import logging
import threading
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures import TimeoutError as FutureTimeout

from .api_client import ApiClient, ApiError
from .config import Settings
from .interfaces import AsrEngine, FactExtractor, OcrEngine, Translator, TtsEngine
from .metrics import Metrics
from .pipeline import JobError, run_asr, run_asr_query, run_ocr, run_tts
from .template import TemplateRegistry

log = logging.getLogger(__name__)


class JobRunner:
    def __init__(self, settings: Settings, api: ApiClient, ocr: OcrEngine, asr: AsrEngine,
                 translator: Translator, extractor: FactExtractor, templates: TemplateRegistry,
                 metrics: Metrics | None = None, tts: TtsEngine | None = None):
        self.s = settings
        self.api = api
        self.ocr, self.asr, self.translator, self.extractor = ocr, asr, translator, extractor
        self.templates = templates
        self.tts = tts
        self.metrics = metrics or Metrics()
        self._pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="job")

    def _process(self, job: dict) -> dict:
        kind, payload = job["kind"], job["payload"]
        if kind == "ocr":
            return {"status": "done", "error": None, "asr": None,
                    "ocr": run_ocr(payload, self.api.fetch_content, self.ocr, self.templates)}
        if kind == "asr":
            return {"status": "done", "error": None, "ocr": None,
                    "asr": run_asr(payload, self.api.fetch_content, self.asr, self.translator, self.extractor)}
        if kind == "asr_query":
            return {"status": "done", "error": None, "ocr": None,
                    "asr": run_asr_query(payload, self.api.fetch_content, self.asr, self.translator, self.extractor)}
        if kind == "tts":
            if self.tts is None:
                raise JobError("no tts engine configured")
            return {"status": "done", "error": None, "ocr": None, "asr": None,
                    "tts": run_tts(payload, self.tts, self.api.upload)}
        raise JobError(f"unsupported job kind '{kind}'")

    def _safe_error(self, exc: BaseException) -> str:
        # Only our own exception types carry vetted messages; others report type only (messages may echo values).
        if isinstance(exc, JobError | ApiError):
            return str(exc)[:300]
        if isinstance(exc, FutureTimeout):
            return f"job exceeded {self.s.job_timeout_s:g}s timeout"
        return f"{type(exc).__name__} while processing"

    def handle(self, job: dict) -> dict:
        try:
            fut = self._pool.submit(self._process, job)
            return fut.result(timeout=self.s.job_timeout_s)
        except Exception as exc:  # noqa: BLE001 - every failure must be reported, not crash the loop
            log.warning("job_failed", extra={"ctx": {"job_id": job.get("job_id"), "kind": job.get("kind"),
                                                      "error_type": type(exc).__name__}})
            return {"status": "failed", "error": self._safe_error(exc), "ocr": None, "asr": None}

    def process_once(self) -> dict[str, int]:
        jobs = self.api.claim(self.s.worker_id, self.s.kinds, self.s.claim_max)
        counts = {"claimed": len(jobs), "done": 0, "failed": 0, "result_post_failed": 0}
        self.metrics.inc("jobs_claimed", len(jobs))
        for job in jobs:
            body = self.handle(job)
            counts["done" if body["status"] == "done" else "failed"] += 1
            self.metrics.inc(f"jobs_{body['status']}")
            self.metrics.inc(f"jobs_{job['kind']}_{body['status']}")
            try:
                self.api.post_result(str(job["job_id"]), body)
                log.info("job_reported", extra={"ctx": {"job_id": job["job_id"], "kind": job["kind"],
                                                         "status": body["status"]}})
            except ApiError:
                counts["result_post_failed"] += 1
                self.metrics.inc("result_post_failed")
                log.error("result_post_failed", extra={"ctx": {"job_id": job["job_id"]}})
        return counts

    def run_forever(self, stop: threading.Event) -> None:
        delay = self.s.poll_interval_s
        while not stop.is_set():
            try:
                n = self.process_once()["claimed"]
                delay = 0.0 if n else self.s.poll_interval_s
            except ApiError:
                self.metrics.inc("claim_errors")
                log.warning("claim_failed")
                delay = min(delay * 2 or self.s.poll_interval_s, 30.0)
            stop.wait(delay)
