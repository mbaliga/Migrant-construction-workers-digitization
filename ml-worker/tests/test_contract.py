"""The ml-worker <-> api contract, pinned by golden files shared with the api tests (docs/contracts/).

* ocr_result.sample.json / asr_result.sample.json: exactly what the mock pipeline emits for a page-1 scan / a Bhojpuri note.
* job_claim.sample.json: a claim response as the api produces it.
* tts_result.sample.json / asr_query_result.sample.json: the mock output for the jobs in voice_job_claim.sample.json
  (a public phrase rendered by MockTtsEngine and uploaded to the presigned PUT; a spoken question in Hindi).
The api's ContractTest + BundleProcessingTest parse the same files strictly. Change the contract = change the fixtures,
both suites and docs/BUILD_BRIEF.md together. Regenerate the golden outputs with `REGEN_CONTRACTS=1 pytest tests/test_contract.py`.
"""
import json
import os
import re
from pathlib import Path
from typing import Literal

import httpx
import pytest
from pydantic import BaseModel, ConfigDict, Field

from ml_worker.main import build_runner
from ml_worker.template import TemplateRegistry

from .conftest import TEMPLATE_DIR, TOKEN, FakeApi, asr_job, ocr_job

CONTRACTS = Path(__file__).resolve().parents[2] / "docs" / "contracts"


class _M(BaseModel):
    model_config = ConfigDict(extra="forbid")


class OcrField(_M):
    field_key: str
    value: str
    value_en: str | None
    script: Literal["te", "en", "mixed"] | None
    confidence: float = Field(ge=0, le=1)
    bbox: list[float] | None = Field(min_length=4, max_length=4)


class OcrOut(_M):
    engine: str
    fields: list[OcrField]


class AsrFact(_M):
    type: str
    value: dict
    confidence: float = Field(ge=0, le=1)


class AsrOut(_M):
    engine: str
    detected_language: str
    transcript_orig: str
    transcript_en: str
    confidence: float = Field(ge=0, le=1)
    facts: list[AsrFact]


class TtsOut(_M):
    engine: str
    mime: Literal["audio/wav"]
    bytes: int = Field(gt=0)
    sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    duration_ms: int = Field(ge=0)


class ResultBody(_M):
    status: Literal["done", "failed"]
    error: str | None
    ocr: OcrOut | None
    asr: AsrOut | None
    tts: TtsOut | None = None  # present (non-null) only on tts results


class ClaimedJob(_M):
    job_id: str
    kind: Literal["ocr", "asr", "tts", "asr_query"]
    bundle_id: str | None
    attempt: int
    payload: dict


def load(name: str):
    return json.loads((CONTRACTS / name).read_text(encoding="utf-8"))


def _run(jobs):
    fake = FakeApi(jobs)
    runner = build_runner(
        _settings(), client=httpx.Client(transport=httpx.MockTransport(fake.handler)), sleep=lambda _: None)
    runner.process_once()
    return fake


def _settings():
    from ml_worker.config import Settings

    return Settings(service_token=TOKEN, template_dir=TEMPLATE_DIR, poller_enabled=False,
                    backoff_base_s=0.0, job_timeout_s=10.0)


def _dump(path: Path, data) -> None:
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def test_fixtures_conform_to_the_contract_models():
    ocr = ResultBody(**load("ocr_result.sample.json"))
    asr = ResultBody(**load("asr_result.sample.json"))
    assert ocr.status == "done" and ocr.ocr and not ocr.asr and len(ocr.ocr.fields) > 20
    assert asr.status == "done" and asr.asr and not asr.ocr and asr.asr.facts
    claimed = [ClaimedJob(**j) for j in load("job_claim.sample.json")]
    assert [j.kind for j in claimed] == ["ocr", "asr"]
    assert set(claimed[0].payload) == {"scan_id", "doc_type", "template", "page", "content_path", "script_hints"}
    assert set(claimed[1].payload) == {"voice_note_id", "content_path", "language_hint"}
    assert all(j.payload["content_path"] == f"/internal/v1/jobs/{j.job_id}/content" for j in claimed)


def test_ocr_output_matches_the_golden_fixture():
    fake = _run([ocr_job(page=1)])
    body = fake.results["11111111-1111-1111-1111-111111111111"]
    ResultBody(**body)  # shape
    if os.environ.get("REGEN_CONTRACTS"):
        _dump(CONTRACTS / "ocr_result.sample.json", body)
    assert body == load("ocr_result.sample.json")


def test_asr_output_matches_the_golden_fixture():
    fake = _run([asr_job(hint="bho")])
    body = fake.results["22222222-2222-2222-2222-222222222222"]
    ResultBody(**body)
    if os.environ.get("REGEN_CONTRACTS"):
        _dump(CONTRACTS / "asr_result.sample.json", body)
    assert body == load("asr_result.sample.json")


def test_every_ocr_field_key_is_in_the_template_and_follows_the_key_style():
    reg = TemplateRegistry(TEMPLATE_DIR)
    known = {f.key for page in (1, 2) for f in reg.get("ts_form_xxvii").expand(page)}
    for f in ResultBody(**load("ocr_result.sample.json")).ocr.fields:
        assert f.field_key in known
        assert re.fullmatch(r"[a-z][a-z0-9_]*(\[\d+\])?\.[a-z][a-z0-9_]*", f.field_key)


def test_a_claim_in_the_api_shape_is_processed_and_the_results_conform():
    jobs = load("job_claim.sample.json")
    fake = _run(jobs)
    assert set(fake.results) == {j["job_id"] for j in jobs}
    for body in fake.results.values():
        parsed = ResultBody(**body)
        assert parsed.status == "done"
    ocr_body = fake.results[jobs[0]["job_id"]]
    assert {f["field_key"] for f in ocr_body["ocr"]["fields"]} >= {"worker.full_name", "worker.phone", "worker.social_category"}
    assert fake.results[jobs[1]["job_id"]]["asr"]["detected_language"] in {"hi", "bho", "te"}  # null hint: detected


@pytest.mark.parametrize("job", [ocr_job(template="nope")])
def test_failed_results_conform_too(job):
    fake = _run([job])
    body = ResultBody(**fake.results[job["job_id"]])
    assert body.status == "failed" and body.error and body.ocr is None and body.asr is None


# ---------------------------------------------------------------------------------------------- voice (tts, asr_query)

def test_voice_claim_sample_has_the_documented_payloads():
    claimed = [ClaimedJob(**j) for j in load("voice_job_claim.sample.json")]
    assert [j.kind for j in claimed] == ["tts", "asr_query"]
    assert all(j.bundle_id is None for j in claimed)
    assert set(claimed[0].payload) == {"tts_clip_id", "text", "lang", "voice", "content_type", "put_url", "put_headers"}
    assert set(claimed[1].payload) == {"voice_query_id", "content_path", "language_hint"}


def test_tts_and_asr_query_outputs_match_the_golden_fixtures():
    jobs = load("voice_job_claim.sample.json")
    fake = _run(jobs)
    tts_body, q_body = fake.results[jobs[0]["job_id"]], fake.results[jobs[1]["job_id"]]
    ResultBody(**tts_body)
    ResultBody(**q_body)
    if os.environ.get("REGEN_CONTRACTS"):
        _dump(CONTRACTS / "tts_result.sample.json", tts_body)
        _dump(CONTRACTS / "asr_query_result.sample.json", q_body)
    assert tts_body == load("tts_result.sample.json")
    assert q_body == load("asr_query_result.sample.json")
    # the bytes went to the presigned PUT with the signed headers and without the service token
    (headers, data), = fake.uploads.values()
    assert headers["content-type"] == "audio/wav" and "x-service-token" not in headers
    assert len(data) == tts_body["tts"]["bytes"] and not fake.storage_got_token


def test_voice_fixtures_conform():
    tts = ResultBody(**load("tts_result.sample.json"))
    q = ResultBody(**load("asr_query_result.sample.json"))
    assert tts.status == "done" and tts.tts and tts.ocr is None and tts.asr is None
    assert q.status == "done" and q.asr and q.tts is None and q.asr.transcript_en
    assert set(load("asr_query_result.sample.json")) == {"status", "error", "ocr", "asr"}
    assert set(load("tts_result.sample.json")) == {"status", "error", "ocr", "asr", "tts"}
