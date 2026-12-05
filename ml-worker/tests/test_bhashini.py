import json

import httpx
from PIL import Image

from ml_worker.adapters.bhashini import BhashiniAsrEngine, BhashiniOcrEngine, BhashiniTranslator
from ml_worker.config import BhashiniConfig
from ml_worker.endpoint_guard import EndpointPolicy
from ml_worker.interfaces import Zone

CFG = BhashiniConfig(user_id="u", api_key="k", ocr_service_id="o", asr_service_id="a",
                     translation_service_id="t")


def client(captured, reply):
    def h(req):
        captured.append(json.loads(req.content))
        return httpx.Response(200, json={"pipelineResponse": [{"output": [reply]}]})
    return httpx.Client(transport=httpx.MockTransport(h))


def test_translation_request_shape():
    cap = []
    t = BhashiniTranslator(CFG, EndpointPolicy(), client(cap, {"target": "hello"}))
    assert t.translate("నమస్తే", "te", "en") == "hello"
    task = cap[0]["pipelineTasks"][0]
    assert task["taskType"] == "translation" and task["config"]["language"]["targetLanguage"] == "en"


def test_asr_and_ocr_skeleton_paths():
    cap = []
    asr = BhashiniAsrEngine(CFG, EndpointPolicy(), client(cap, {"source": "text"}))
    assert asr.transcribe(b"abc", "hi").text == "text"
    ocr = BhashiniOcrEngine(CFG, EndpointPolicy(), client(cap, {"source": "x"}))
    r = ocr.read_field(Image.new("RGB", (4, 4)), Zone("k", "text", (0, 0, 1, 1)), "te")
    assert r.value == "x" and cap[-1]["pipelineTasks"][0]["taskType"] == "ocr"
