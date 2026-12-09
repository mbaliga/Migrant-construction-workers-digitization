"""Voice jobs: TtsEngine mock + Bhashini skeleton, the tts / asr_query pipelines and their failure paths."""
import base64
import io
import json
import wave

import httpx
import pytest

from ml_worker.adapters.bhashini import BhashiniTtsEngine
from ml_worker.adapters.mock import MockTtsEngine
from ml_worker.config import BhashiniConfig, ConfigError, Settings
from ml_worker.endpoint_guard import EndpointPolicy, NonIndiaEndpointError
from ml_worker.factory import build_tts
from ml_worker.interfaces import TtsEngine

from .conftest import asr_query_job, tts_job

CFG = BhashiniConfig(user_id="u", api_key="k", tts_service_id="tts-1")


def _wav(ms=500, rate=16000) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(b"\x00\x00" * (rate * ms // 1000))
    return buf.getvalue()


def test_mock_tts_is_deterministic_short_valid_wav():
    e = MockTtsEngine()
    assert isinstance(e, TtsEngine)
    a, b = e.synthesize("Active now", "en", "default"), e.synthesize("Active now", "en", "default")
    assert a == b and a.mime == "audio/wav" and 0 < a.duration_ms <= 2000
    with wave.open(io.BytesIO(a.data)) as w:
        assert w.getnchannels() == 1 and w.getframerate() == 8000
        assert w.getnframes() == 8000 * a.duration_ms // 1000
    assert e.synthesize("Active now", "te", "default").data != a.data  # language is part of the voice
    assert len(e.synthesize("x" * 5000, "en", "default").data) < 40_000  # capped length
    with pytest.raises(ValueError):
        e.synthesize("  ", "en", "default")


def test_bhashini_tts_inherits_the_india_guard():
    bad = BhashiniConfig(user_id="u", api_key="k", tts_service_id="t", endpoint="https://tts.example.com/pipeline")
    with pytest.raises(NonIndiaEndpointError):
        BhashiniTtsEngine(bad, EndpointPolicy())
    BhashiniTtsEngine(bad, EndpointPolicy(allow_non_india=True), httpx.Client())  # explicit override only


def test_bhashini_tts_request_shape_and_wav_parsing():
    cap = []

    def h(req):
        cap.append(json.loads(req.content))
        return httpx.Response(200, json={"pipelineResponse": [{"audio": [{"audioContent": base64.b64encode(_wav()).decode()}]}]})

    e = BhashiniTtsEngine(CFG, EndpointPolicy(), httpx.Client(transport=httpx.MockTransport(h)))
    out = e.synthesize("నమస్తే", "te", "default")
    assert out.mime == "audio/wav" and out.duration_ms == 500
    task = cap[0]["pipelineTasks"][0]
    assert task["taskType"] == "tts" and task["config"]["serviceId"] == "tts-1"
    assert task["config"]["language"]["sourceLanguage"] == "te" and cap[0]["inputData"]["input"][0]["source"] == "నమస్తే"


def test_bhashini_tts_refuses_non_wav_and_missing_service_id():
    def h(_):
        return httpx.Response(200, json={"pipelineResponse": [{"audio": [{"audioContent": base64.b64encode(b"ID3mp3").decode()}]}]})

    e = BhashiniTtsEngine(CFG, EndpointPolicy(), httpx.Client(transport=httpx.MockTransport(h)))
    with pytest.raises(RuntimeError):
        e.synthesize("hi", "en", "default")
    with pytest.raises(ValueError):
        BhashiniTtsEngine(BhashiniConfig(user_id="u", api_key="k"), EndpointPolicy(), httpx.Client()).synthesize("a", "en", "default")


def test_settings_and_factory():
    s = Settings.from_env({"TTS_ENGINE": "MOCK", "BHASHINI_TTS_SERVICE_ID": "svc"})
    assert s.tts_engine == "mock" and s.bhashini.tts_service_id == "svc"
    assert set(s.kinds) == {"ocr", "asr", "tts", "asr_query"}
    assert build_tts(s).name == "mock-tts"
    with pytest.raises(ConfigError):
        build_tts(Settings(tts_engine="espeak"))
    with pytest.raises(NonIndiaEndpointError):  # startup aborts on a forbidden endpoint
        build_tts(Settings(tts_engine="bhashini", bhashini=BhashiniConfig(user_id="u", api_key="k", endpoint="https://x.example.org/")))


def test_tts_job_uploads_and_reports(make_runner):
    runner, fake, _ = make_runner([tts_job()])
    assert runner.process_once()["done"] == 1
    body = fake.results["33333333-3333-3333-3333-333333333333"]
    assert body["status"] == "done" and body["tts"]["engine"] == "mock-tts"
    (headers, data), = fake.uploads.values()
    assert headers["content-type"] == "audio/wav" and len(data) == body["tts"]["bytes"]


@pytest.mark.parametrize("over,needle", [
    ({"text": ""}, "text is empty"),
    ({"text": "a" * 1001}, "text is too long"),
    ({"content_type": "audio/mpeg"}, "presigned for audio/mpeg"),
])
def test_tts_job_failures_are_reported_without_the_text(make_runner, over, needle):
    runner, fake, _ = make_runner([tts_job(**over)])
    runner.process_once()
    body = fake.results["33333333-3333-3333-3333-333333333333"]
    assert body == {"status": "failed", "error": body["error"], "ocr": None, "asr": None}
    assert needle in body["error"] and "aaaa" not in body["error"] and not fake.uploads


def test_tts_upload_failure_is_a_failed_result(make_runner):
    runner, fake, _ = make_runner([tts_job(text="Secret words")])
    fake.fail_uploads = 10
    runner.process_once()
    body = fake.results["33333333-3333-3333-3333-333333333333"]
    assert body["status"] == "failed" and "upload failed" in body["error"] and "Secret" not in body["error"]


def test_asr_query_job_transcribes_the_question(make_runner):
    runner, fake, _ = make_runner([asr_query_job(hint="te")])
    runner.process_once()
    asr = fake.results["44444444-4444-4444-4444-444444444444"]["asr"]
    assert asr["detected_language"] == "te" and asr["transcript_en"] == "What is the status of my claim?"
