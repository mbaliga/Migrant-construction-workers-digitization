import io
import json
from pathlib import Path

import httpx
import pytest
from PIL import Image

from ml_worker.api_client import ApiClient
from ml_worker.config import Settings
from ml_worker.main import build_runner

TEMPLATE_DIR = Path(__file__).resolve().parent.parent / "templates"
TOKEN = "test-token"

def content_path(job_id: str) -> str:
    return f"/internal/v1/jobs/{job_id}/content"

PUT = "https://files.example.test/tts/public/0a1b2c.wav?X-Amz-Signature=abc123"


def png_bytes(size=(800, 1100)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, "white").save(buf, format="PNG")
    return buf.getvalue()


class FakeApi:
    """Fake api + object store served through httpx.MockTransport."""

    def __init__(self, jobs):
        self.jobs = jobs
        self.results: dict[str, dict] = {}
        self.claims = 0
        self.token_seen: list[str | None] = []
        self.storage_got_token = False
        self.fail_claims = 0
        self.fail_results = 0
        self.uploads: dict[str, tuple[dict, bytes]] = {}
        self.fail_uploads = 0
        self.content_requests: list[dict] = []
        # the api decrypts stored scans/audio and serves them to the lease holder
        self.contents: dict[str, bytes] = {}
        for j in jobs:
            data = {"ocr": None, "asr": b"RIFFfakeaudio", "asr_query": b"mock-query:claim_status"}.get(j.get("kind"), b"")
            self.contents[j["job_id"]] = png_bytes() if j.get("kind") == "ocr" else data

    def handler(self, request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if request.url.host == "files.example.test":
            self.storage_got_token |= "x-service-token" in request.headers
            if request.method == "PUT":
                if self.fail_uploads:
                    self.fail_uploads -= 1
                    return httpx.Response(503)
                self.uploads[path] = (dict(request.headers), request.content)
                return httpx.Response(200)
            if path.endswith("query1.m4a"):
                return httpx.Response(200, content=b"mock-query:claim_status")
            if path.endswith("scan1.png"):
                return httpx.Response(200, content=png_bytes())
            if path.endswith("note1.wav"):
                return httpx.Response(200, content=b"RIFFfakeaudio")
            return httpx.Response(404)
        self.token_seen.append(request.headers.get("x-service-token"))
        if request.method == "GET" and path.startswith("/internal/v1/jobs/") and path.endswith("/content"):
            job_id = path.split("/")[4]
            self.content_requests.append({"job_id": job_id, "worker": request.headers.get("x-ml-worker-id")})
            if job_id not in self.contents:
                return httpx.Response(410, json={"code": "content_unavailable"})
            return httpx.Response(200, content=self.contents[job_id])
        if path == "/internal/v1/jobs/claim":
            self.claims += 1
            if self.fail_claims:
                self.fail_claims -= 1
                return httpx.Response(503)
            jobs, self.jobs = self.jobs, []
            return httpx.Response(200, json=jobs)
        if path.startswith("/internal/v1/jobs/") and path.endswith("/result"):
            if self.fail_results:
                self.fail_results -= 1
                return httpx.Response(500)
            self.results[path.split("/")[4]] = json.loads(request.content)
            return httpx.Response(204)
        return httpx.Response(404)


def ocr_job(job_id="11111111-1111-1111-1111-111111111111", page=1, **over):
    payload = {"scan_id": "s1", "doc_type": f"bocw_form_page{page}", "template": "ts_form_xxvii",
               "page": page, "content_path": content_path(job_id), "script_hints": {}}
    payload.update(over)
    return {"job_id": job_id, "kind": "ocr", "bundle_id": "b1", "attempt": 1, "payload": payload}


def asr_job(job_id="22222222-2222-2222-2222-222222222222", hint="bho"):
    return {"job_id": job_id, "kind": "asr", "bundle_id": "b1", "attempt": 1,
            "payload": {"voice_note_id": "v1", "content_path": content_path(job_id), "language_hint": hint}}


def tts_job(job_id="33333333-3333-3333-3333-333333333333", text="Children's education scholarship", lang="en",
            **over):
    payload = {"tts_clip_id": "c1", "text": text, "lang": lang, "voice": "default", "content_type": "audio/wav",
               "put_url": PUT, "put_headers": {"content-type": "audio/wav"}}
    payload.update(over)
    return {"job_id": job_id, "kind": "tts", "bundle_id": None, "attempt": 1, "payload": payload}


def asr_query_job(job_id="44444444-4444-4444-4444-444444444444", hint="hi"):
    return {"job_id": job_id, "kind": "asr_query", "bundle_id": None, "attempt": 1,
            "payload": {"voice_query_id": "q1", "content_path": content_path(job_id), "language_hint": hint}}


@pytest.fixture
def settings():
    return Settings(service_token=TOKEN, template_dir=TEMPLATE_DIR, poller_enabled=False,
                    backoff_base_s=0.0, job_timeout_s=10.0)


@pytest.fixture
def make_runner(settings):
    def _make(jobs, **setting_over):
        from dataclasses import replace

        s = replace(settings, **setting_over)
        fake = FakeApi(jobs)
        client = httpx.Client(transport=httpx.MockTransport(fake.handler))
        return build_runner(s, client=client, sleep=lambda _: None), fake, s

    return _make


@pytest.fixture
def api_client():
    def _make(handler):
        return ApiClient("http://api.test", TOKEN, httpx.Client(transport=httpx.MockTransport(handler)),
                         max_retries=2, backoff_base_s=0, sleep=lambda _: None)

    return _make
