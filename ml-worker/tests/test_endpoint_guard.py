import pytest

from ml_worker.adapters.bhashini import BhashiniAsrEngine, BhashiniOcrEngine, BhashiniTranslator
from ml_worker.cli import main
from ml_worker.config import BhashiniConfig, Settings
from ml_worker.endpoint_guard import EndpointPolicy, NonIndiaEndpointError
from ml_worker.factory import build_ocr

IN = "https://dhruva-api.bhashini.gov.in/services/inference/pipeline"


@pytest.mark.parametrize("url", [
    IN, "https://x.nic.in/a", "https://svc.ap-south-1.amazonaws.com/", "https://API.GOV.IN./x"])
def test_india_hosts_allowed(url):
    EndpointPolicy().check("t", url)


@pytest.mark.parametrize("url", [
    "https://api.openai.com/v1", "https://bhashini.gov.in.evil.com/x", "https://evil.com/.in",
    "https://bhashini.gov.in@evil.com/", "https://notin/x", "https://1.2.3.4/x", "ftp://x.gov.in/", "nonsense"])
def test_foreign_hosts_blocked(url):
    with pytest.raises(NonIndiaEndpointError):
        EndpointPolicy().check("t", url)


def test_override_flag_and_extra_hosts():
    EndpointPolicy(allow_non_india=True).check("t", "https://api.openai.com/")
    p = EndpointPolicy(extra_allowed_hosts=("asr.example.com", ".corp.example.org", "10.0.0.5"))
    p.check("t", "https://asr.example.com/x")
    p.check("t", "https://a.corp.example.org/x")
    p.check("t", "http://10.0.0.5:8000/x")
    with pytest.raises(NonIndiaEndpointError):
        p.check("t", "https://other.example.com/")


@pytest.mark.parametrize("cls", [BhashiniOcrEngine, BhashiniAsrEngine, BhashiniTranslator])
def test_adapters_refuse_foreign_endpoint(cls):
    cfg = BhashiniConfig(user_id="u", api_key="k", endpoint="https://api.example.com/pipeline")
    with pytest.raises(NonIndiaEndpointError, match="allow-list"):
        cls(cfg, EndpointPolicy())
    cls(cfg, EndpointPolicy(allow_non_india=True))  # explicit override works


def test_adapter_requires_credentials():
    with pytest.raises(ValueError, match="BHASHINI_USER_ID"):
        BhashiniOcrEngine(BhashiniConfig(endpoint=IN), EndpointPolicy())


def test_env_selects_adapter_and_guard_applies():
    env = {"OCR_ENGINE": "bhashini", "BHASHINI_USER_ID": "u", "BHASHINI_API_KEY": "k",
           "BHASHINI_ENDPOINT": "https://elsewhere.example.com/p"}
    with pytest.raises(NonIndiaEndpointError):
        build_ocr(Settings.from_env(env))
    env["BHASHINI_ENDPOINT"] = IN
    assert build_ocr(Settings.from_env(env)).name == "bhashini-ocr"
    assert Settings.from_env({}).allow_non_india_endpoints is False


def test_api_key_not_in_repr():
    assert "secret-key" not in repr(Settings.from_env({"BHASHINI_API_KEY": "secret-key"}))


def test_cli_refuses_to_start(monkeypatch, capsys):
    monkeypatch.setenv("ASR_ENGINE", "bhashini")
    monkeypatch.setenv("BHASHINI_USER_ID", "u")
    monkeypatch.setenv("BHASHINI_API_KEY", "k")
    monkeypatch.setenv("BHASHINI_ENDPOINT", "https://api.example.com/p")
    assert main(["once"]) == 2
    assert "refused to start" in capsys.readouterr().err
