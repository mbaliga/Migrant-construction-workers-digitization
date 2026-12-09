"""Client for the api's internal job endpoints (ml-worker contract in docs/BUILD_BRIEF.md)."""
from __future__ import annotations

import logging
import time
from collections.abc import Callable

import httpx

log = logging.getLogger(__name__)


class ApiError(RuntimeError):
    pass


CONTENT_PREFIX = "/internal/v1/jobs/"


class ApiClient:
    def __init__(self, base_url: str, token: str, client: httpx.Client, max_retries: int = 3,
                 backoff_base_s: float = 0.5, sleep: Callable[[float], None] = time.sleep, worker_id: str = ""):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.worker_id = worker_id
        self.client = client
        self.max_retries = max_retries
        self.backoff_base_s = backoff_base_s
        self.sleep = sleep

    def _post(self, path: str, body: dict) -> httpx.Response:
        last: Exception | None = None
        for attempt in range(self.max_retries + 1):
            try:
                resp = self.client.post(f"{self.base_url}{path}", json=body,
                                        headers={"X-Service-Token": self.token})
                if resp.status_code < 400:
                    return resp
                if resp.status_code != 429 and resp.status_code < 500:
                    raise ApiError(f"api returned {resp.status_code} for {path.split('/')[-1]}")
                last = ApiError(f"api returned {resp.status_code}")
            except httpx.TransportError as exc:
                last = exc
            if attempt < self.max_retries:
                self.sleep(self.backoff_base_s * (2**attempt))
        raise ApiError(f"api unreachable after {self.max_retries + 1} attempts: {type(last).__name__}")

    def claim(self, worker_id: str, kinds: list[str] | tuple[str, ...], max_jobs: int) -> list[dict]:
        resp = self._post("/internal/v1/jobs/claim",
                          {"worker_id": worker_id, "kinds": list(kinds), "max": max_jobs})
        return resp.json()

    def post_result(self, job_id: str, body: dict) -> None:
        self._post(f"/internal/v1/jobs/{job_id}/result", body)

    def fetch_content(self, path: str) -> bytes:
        """Fetch a claimed job's DECRYPTED input from the api (`content_path` of the payload).

        Scans and audio are stored encrypted; only the api holds keys and decrypts for the worker
        holding the job's lease (`X-Ml-Worker-Id` = the worker_id we claimed with). The service token
        goes to the api base URL only: the path must be a relative `/internal/v1/jobs/<id>/content`,
        never a full URL.
        """
        if (not isinstance(path, str) or not path.startswith(CONTENT_PREFIX) or not path.endswith("/content")
                or any(bad in path for bad in ("//", "..", "?", "#", "\\", "@"))):
            raise ApiError("invalid content path")
        last: Exception | None = None
        for attempt in range(self.max_retries + 1):
            try:
                resp = self.client.get(f"{self.base_url}{path}",
                                       headers={"X-Service-Token": self.token, "X-Ml-Worker-Id": self.worker_id})
                if resp.status_code < 400:
                    return resp.content
                if resp.status_code < 500 and resp.status_code != 429:
                    raise ApiError(f"content download failed with {resp.status_code}")
                last = ApiError(f"content download {resp.status_code}")
            except httpx.TransportError as exc:
                last = exc
            if attempt < self.max_retries:
                self.sleep(self.backoff_base_s * (2**attempt))
        raise ApiError(f"content download failed after retries: {type(last).__name__}")

    def download(self, url: str) -> bytes:
        """Fetch a presigned URL. The service token is deliberately NOT sent to storage."""
        last: Exception | None = None
        for attempt in range(self.max_retries + 1):
            try:
                resp = self.client.get(url)
                if resp.status_code < 400:
                    return resp.content
                if resp.status_code < 500 and resp.status_code != 429:
                    raise ApiError(f"download failed with {resp.status_code}")
                last = ApiError(f"download {resp.status_code}")
            except httpx.TransportError as exc:
                last = exc
            if attempt < self.max_retries:
                self.sleep(self.backoff_base_s * (2**attempt))
        raise ApiError(f"download failed after retries: {type(last).__name__}")

    def upload(self, url: str, headers: dict, data: bytes) -> None:
        """PUT to a presigned URL with exactly the signed headers. The service token is NOT sent to storage."""
        last: Exception | None = None
        for attempt in range(self.max_retries + 1):
            try:
                resp = self.client.put(url, content=data, headers=headers)
                if resp.status_code < 400:
                    return
                if resp.status_code < 500 and resp.status_code != 429:
                    raise ApiError(f"upload failed with {resp.status_code}")
                last = ApiError(f"upload {resp.status_code}")
            except httpx.TransportError as exc:
                last = exc
            if attempt < self.max_retries:
                self.sleep(self.backoff_base_s * (2**attempt))
        raise ApiError(f"upload failed after retries: {type(last).__name__}")
