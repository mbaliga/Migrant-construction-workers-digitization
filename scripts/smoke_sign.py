#!/usr/bin/env python3
"""Signing helper for scripts/smoke.sh: plays the part of a field tech's phone (device key, canonical JSON, ECDSA P-256).

Usage (all output is JSON on stdout, nothing personal):
  smoke_sign.py login-signature <creds.json> <tech-index> <challenge_id> <nonce> <employee_code>
  smoke_sign.py shift <creds.json> <tech-index> check_in|check_out [--lat X --lng Y] [--at ISO]   (prints the request body)
  smoke_sign.py bundle <creds.json> <tech-index> <worker_id|-> <scan-file>
  smoke_sign.py form <creds.json> <tech-index> <field=value>...      (a typed form with no scans)
Needs `pip install cryptography`. Canonical JSON and signing rules: docs/signing.md.
"""
import argparse
import base64
import hashlib
import json
import sys
import uuid
from datetime import datetime, timezone
from decimal import Decimal

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


def canon(v):
    """RFC 8785-style canonical JSON as docs/signing.md defines it (sorted keys, no whitespace, plain decimals)."""
    if isinstance(v, dict):
        return "{" + ",".join(json.dumps(k, ensure_ascii=False) + ":" + canon(v[k]) for k in sorted(v)) + "}"
    if isinstance(v, list):
        return "[" + ",".join(canon(x) for x in v) + "]"
    if isinstance(v, bool):
        return "true" if v else "false"
    if v is None:
        return "null"
    if isinstance(v, (int, Decimal)):
        d = Decimal(v).normalize()
        s = format(d, "f")
        return "0" if d == 0 else s
    if isinstance(v, float):
        return canon(Decimal(repr(v)))
    return json.dumps(v, ensure_ascii=False)


def uuid7():
    ms = int(datetime.now(timezone.utc).timestamp() * 1000)
    b = bytearray(ms.to_bytes(6, "big") + uuid.uuid4().bytes[:10])
    b[6] = 0x70 | (b[6] & 0x0F)
    b[8] = 0x80 | (b[8] & 0x3F)
    return str(uuid.UUID(bytes=bytes(b)))


def load_tech(path, index):
    creds = json.load(open(path))
    t = creds["techs"][index]
    key = serialization.load_der_private_key(base64.b64decode(t["device_private_key_pkcs8_b64"]), password=None)
    return t, key


def sign(key, data: bytes) -> str:
    return base64.b64encode(key.sign(data, ec.ECDSA(hashes.SHA256()))).decode()


def now_iso():
    return datetime.now(timezone.utc).replace(microsecond=0).strftime("%Y-%m-%dT%H:%M:%SZ")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd")
    ap.add_argument("creds")
    ap.add_argument("index", type=int)
    ap.add_argument("rest", nargs="*")
    ap.add_argument("--lat", type=Decimal)
    ap.add_argument("--lng", type=Decimal)
    ap.add_argument("--at")
    a = ap.parse_args()
    t, key = load_tech(a.creds, a.index)

    if a.cmd == "login-signature":
        challenge_id, nonce, code = a.rest
        msg = f"bocw-tech-login/v1\n{challenge_id}\n{nonce}\n{t['device_id']}\n{code}".encode()
        print(json.dumps({"device_id": t["device_id"], "signature": sign(key, msg)}))
    elif a.cmd == "shift":
        event = a.rest[0]
        payload = {
            "tech_id": t["tech_id"], "device_id": t["device_id"], "site_id": t["site_id"],
            "lat": a.lat if a.lat is not None else Decimal(repr(t["site_lat"])), "lng": a.lng if a.lng is not None else Decimal(repr(t["site_lng"])),
            "accuracy": Decimal("8.5"), "device_timestamp": a.at or now_iso(), "nonce": uuid.uuid4().hex, "event": event, "mock_location": False,
        }
        c = canon(payload)
        print('{"payload":' + c + ',"signature":"' + sign(key, c.encode()) + '"}')   # the request body, ready to POST
    elif a.cmd == "bundle":
        worker_id, scan_file = a.rest
        scan = open(scan_file, "rb").read()
        scan_id = uuid7()
        env = {
            "id": uuid7(), "captured_at": now_iso(), "lat": Decimal(repr(t["site_lat"])), "lng": Decimal(repr(t["site_lng"])), "gps_accuracy_m": Decimal("9.0"),
            "manifest": {
                "scans": [{"id": scan_id, "doc_type": "bocw_form_page1", "sha256": hashlib.sha256(scan).hexdigest(), "content_type": "image/png", "size": len(scan)}],
                "fields": [{"field_key": "worker.trade", "value": "mason", "source": "typed"}],
            },
        }
        if worker_id != "-":
            env["worker_id"] = worker_id
        digest = hashlib.sha256(canon(env).encode()).digest()
        body = canon(env)[:-1] + ',"payload_hash":"' + digest.hex() + '","signature":"' + sign(key, digest) + '"}'
        print(json.dumps({"bundle_id": env["id"], "scan_id": scan_id, "body": body}))
    elif a.cmd == "form":
        env = {
            "id": uuid7(), "captured_at": now_iso(), "lat": Decimal(repr(t["site_lat"])), "lng": Decimal(repr(t["site_lng"])), "gps_accuracy_m": Decimal("9.0"),
            "manifest": {"scans": [], "voice_notes": [], "fields": [{"field_key": k, "value": v, "source": "typed"} for k, v in (x.split("=", 1) for x in a.rest)]},
        }
        digest = hashlib.sha256(canon(env).encode()).digest()
        print(canon(env)[:-1] + ',"payload_hash":"' + digest.hex() + '","signature":"' + sign(key, digest) + '"}')
    else:
        sys.exit("unknown command")


if __name__ == "__main__":
    main()
