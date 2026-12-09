import json
import logging
import re

import httpx
import pytest
from fastapi.testclient import TestClient

from ml_worker.logging_setup import JsonFormatter, scrub, scrub_text
from ml_worker.main import create_app

from .conftest import TOKEN, asr_job, ocr_job

TELUGU = re.compile(r"[ఀ-౿]")


def test_ocr_happy_path(make_runner, caplog):
    caplog.set_level(logging.INFO)
    runner, fake, _ = make_runner([ocr_job()])
    counts = runner.process_once()
    assert counts == {"claimed": 1, "done": 1, "failed": 0, "result_post_failed": 0}
    body = fake.results["11111111-1111-1111-1111-111111111111"]
    assert body["status"] == "done" and body["error"] is None and body["asr"] is None
    by = {f["field_key"]: f for f in body["ocr"]["fields"]}
    assert body["ocr"]["engine"] == "mock-ocr"
    name = by["worker.full_name"]
    assert TELUGU.search(name["value"]) and name["value_en"] == "Konda Ramayya" and name["script"] == "te"
    assert len(name["bbox"]) == 4 and 0 <= name["confidence"] <= 1
    assert by["worker.social_category"]["value"] == "BC"
    assert by["dependant[1].relation"]["value_en"] == "Son"
    assert "dependant[4].name" not in by and "worker.photo" not in by  # blank / image zones skipped
    assert set(fake.token_seen) == {TOKEN} and not fake.storage_got_token
    # the decrypted scan came from the api's content endpoint, asked for as the lease holder
    assert fake.content_requests == [{"job_id": "11111111-1111-1111-1111-111111111111", "worker": runner.s.worker_id}]
    assert runner.s.worker_id
    # no values or presigned query strings in logs
    logs = " ".join(r.getMessage() + json.dumps(getattr(r, "ctx", {}), default=str) for r in caplog.records)
    assert "Ramayya" not in logs and "Signature" not in logs


def test_ocr_page2_and_script_hint_override(make_runner):
    runner, fake, _ = make_runner([ocr_job(page=2, script_hints={"worker.employer_name": "en"})])
    runner.process_once()
    by = {f["field_key"]: f for f in fake.results["11111111-1111-1111-1111-111111111111"]["ocr"]["fields"]}
    assert by["worker.employer_name"]["script"] == "en" and not TELUGU.search(by["worker.employer_name"]["value"])
    assert by["worker.is_migrant"]["value"] == "true"
    assert by["enrollment.documents_attached"]["value"] == "photos,ration,aadhaar"


def test_asr_happy_path(make_runner):
    runner, fake, _ = make_runner([asr_job(hint="bho")])
    assert runner.process_once()["done"] == 1
    a = fake.results["22222222-2222-2222-2222-222222222222"]["asr"]
    assert a["detected_language"] == "bho" and a["transcript_en"].startswith("My wife is Sunita")
    assert a["transcript_orig"] != a["transcript_en"] and a["engine"] == "mock-asr+mock-translate"
    assert {f["type"] for f in a["facts"]} == {"spouse", "children", "origin", "arrival"}


def test_asr_detects_language_without_hint(make_runner):
    runner, fake, _ = make_runner([asr_job(hint=None)])
    runner.process_once()
    assert fake.results["22222222-2222-2222-2222-222222222222"]["asr"]["detected_language"] in {"hi", "bho", "te"}


@pytest.mark.parametrize("job,expect", [
    (ocr_job(template="nope"), "unknown template"),
    (ocr_job(content_path="/internal/v1/jobs/missing/content"), "content download failed with 410"),
    (ocr_job(content_path="https://evil.example.test/internal/v1/jobs/x/content"), "invalid content path"),
    ({**ocr_job(), "kind": "video"}, "unsupported job kind"),
])
def test_failures_reported_as_failed(make_runner, job, expect):
    runner, fake, _ = make_runner([job])
    counts = runner.process_once()
    assert counts["failed"] == 1
    body = fake.results[job["job_id"]]
    assert body["status"] == "failed" and expect in body["error"] and body["ocr"] is None


def test_unexpected_exception_does_not_leak_message(make_runner):
    runner, fake, _ = make_runner([ocr_job()])

    def boom(*a, **k):
        raise RuntimeError("secret Konda Ramayya 9000000001")

    runner.ocr.read_field = boom
    runner.process_once()
    err = fake.results["11111111-1111-1111-1111-111111111111"]["error"]
    assert err == "RuntimeError while processing"


def test_job_timeout(make_runner):
    import time

    runner, fake, _ = make_runner([ocr_job()], job_timeout_s=0.05)
    runner.ocr.read_field = lambda *a, **k: time.sleep(0.3)
    runner.process_once()
    assert "timeout" in fake.results["11111111-1111-1111-1111-111111111111"]["error"]


def test_claim_retries_then_succeeds(make_runner):
    runner, fake, _ = make_runner([asr_job()])
    fake.fail_claims = 2
    assert runner.process_once()["done"] == 1 and fake.claims == 3


def test_result_post_retry_and_give_up(make_runner):
    runner, fake, _ = make_runner([asr_job()])
    fake.fail_results = 1
    assert runner.process_once()["result_post_failed"] == 0
    runner, fake, _ = make_runner([asr_job()])
    fake.fail_results = 99
    c = runner.process_once()
    assert c["result_post_failed"] == 1 and runner.metrics.snapshot()["result_post_failed"] == 1


def test_claim_gives_up_raises(make_runner):
    from ml_worker.api_client import ApiError

    runner, fake, _ = make_runner([])
    fake.fail_claims = 99
    with pytest.raises(ApiError):
        runner.process_once()


def test_http_endpoints(make_runner, settings):
    runner, fake, s = make_runner([asr_job()])
    c = TestClient(create_app(s, runner))
    assert c.get("/healthz").json()["status"] == "ok"
    assert c.post("/v1/process-once").status_code == 403
    assert c.post("/v1/process-once", headers={"X-Service-Token": "bad"}).status_code == 403
    r = c.post("/v1/process-once", headers={"X-Service-Token": TOKEN})
    assert r.status_code == 200 and r.json()["done"] == 1
    assert c.get("/metrics-lite").json()["jobs_done"] == 1


def test_process_once_502_when_api_down(make_runner):
    runner, fake, s = make_runner([])
    fake.fail_claims = 99
    r = TestClient(create_app(s, runner)).post("/v1/process-once", headers={"X-Service-Token": TOKEN})
    assert r.status_code == 502


def test_poller_thread_processes_jobs(make_runner):
    import time
    from dataclasses import replace

    runner, fake, s = make_runner([asr_job()], poll_interval_s=0.01)
    with TestClient(create_app(replace(s, poller_enabled=True), runner)) as c:
        for _ in range(100):
            if fake.results:
                break
            time.sleep(0.02)
        assert c.get("/healthz").json()["poller"] is True
    assert fake.results


def test_scrubber():
    assert scrub_text("call 98765 43210 or a@b.com") == "call [num] or [email]"
    assert "[indic]" in scrub_text("name కొండా రామయ్య ok") and "కొండా" not in scrub_text("కొండా")
    assert scrub_text("GET https://s3.test/a.png?X-Amz-Signature=zzz").endswith("?[redacted]")
    d = scrub({"job_id": "j", "value": "x", "nested": {"transcript_en": "y", "ok": "fine"}})
    assert d == {"job_id": "j", "value": "[redacted]", "nested": {"transcript_en": "[redacted]", "ok": "fine"}}


def test_json_formatter_output():
    rec = logging.LogRecord("t", logging.INFO, "f", 1, "hello %s", ("98765432100",), None)
    rec.ctx = {"job_id": "j1", "value": "Konda", "note": "కొండా"}
    out = json.loads(JsonFormatter().format(rec))
    assert out["msg"] == "hello [num]" and out["value"] == "[redacted]" and out["note"] == "[indic]"
    try:
        raise ValueError("Konda Ramayya")
    except ValueError:
        import sys

        rec2 = logging.LogRecord("t", logging.ERROR, "f", 1, "bad", (), sys.exc_info())
    s = JsonFormatter().format(rec2)
    assert "ValueError" in s and "Konda" not in s


def test_unreachable_api_transport_error(make_runner):
    from ml_worker.api_client import ApiClient, ApiError

    def h(req):
        raise httpx.ConnectError("down")

    c = ApiClient("http://x", "t", httpx.Client(transport=httpx.MockTransport(h)), 1, 0, sleep=lambda _: None)
    with pytest.raises(ApiError, match="unreachable"):
        c.claim("w", ["ocr"], 1)
