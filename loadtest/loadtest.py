#!/usr/bin/env python3
"""Load driver for the three hottest endpoints (same scenarios as loadtest/k6/*.js).

Used where the k6 binary is not available. Closed model: --concurrency virtual users loop for --duration seconds
after a --warmup period whose requests are not counted. Needs: pip install httpx.

  python3 loadtest/loadtest.py --base http://localhost:8080 --scenario all --concurrency 32 --duration 60

Reads loadtest/data/workers.json and techs.json (produced by `./gradlew :api:loadFixtures`, see loadtest/README.md).
Writes a JSON result per run to loadtest/data/results-<label>.json and prints a Markdown table.
"""
import argparse
import asyncio
import json
import multiprocessing
import random
import statistics
import sys
import time
from pathlib import Path

import httpx

DATA = Path(__file__).parent / "data"


def pct(sorted_ms, p):
    if not sorted_ms:
        return float("nan")
    k = min(len(sorted_ms) - 1, max(0, int(round(p / 100.0 * len(sorted_ms) + 0.5)) - 1))
    return sorted_ms[k]


class Recorder:
    def __init__(self):
        self.samples = {}   # label -> list of ms
        self.status = {}    # label -> {status: n}
        self.errors = {}    # label -> n (transport errors or unexpected status)

    def add(self, label, ms, status, ok):
        self.samples.setdefault(label, []).append(ms)
        self.status.setdefault(label, {}).setdefault(status, 0)
        self.status[label][status] += 1
        if not ok:
            self.errors[label] = self.errors.get(label, 0) + 1

    def dump(self):
        return {"samples": self.samples, "status": self.status, "errors": self.errors}

    def merge(self, d):
        for label, xs in d["samples"].items():
            self.samples.setdefault(label, []).extend(xs)
        for label, st in d["status"].items():
            for code, n in st.items():
                self.status.setdefault(label, {}).setdefault(code, 0)
                self.status[label][code] += n
        for label, n in d["errors"].items():
            self.errors[label] = self.errors.get(label, 0) + n

    def summary(self, duration):
        out = {}
        for label, xs in self.samples.items():
            xs = sorted(xs)
            out[label] = {
                "requests": len(xs),
                "rps": round(len(xs) / duration, 1),
                "error_rate_pct": round(100.0 * self.errors.get(label, 0) / len(xs), 3),
                "p50_ms": round(pct(xs, 50), 1), "p95_ms": round(pct(xs, 95), 1), "p99_ms": round(pct(xs, 99), 1),
                "max_ms": round(xs[-1], 1), "mean_ms": round(statistics.fmean(xs), 1),
                "status": self.status[label],
            }
        return out


async def vu_loop(deadline, warmup_end, rec, step):
    """One virtual user: call step() until the deadline; only samples after the warmup are recorded."""
    state = {}
    while time.perf_counter() < deadline:
        t0 = time.perf_counter()
        label, status, ok = await step(state)
        t1 = time.perf_counter()
        if t0 >= warmup_end:
            rec.add(label, (t1 - t0) * 1000.0, status, ok)


def make_me_schemes(client, workers):
    async def step(state):
        if "w" not in state or random.random() < 0.05:        # a user session handles a few screens, then another user comes
            state["w"] = random.choice(workers)
            state["etag"] = None
        h = {"authorization": "Bearer " + state["w"]["token"], "accept-language": random.choice(["te", "hi", "en"])}
        if state["etag"] and random.random() < 0.3:         # the app revalidates its cached home screen
            h["if-none-match"] = state["etag"]
        try:
            r = await client.get("/v1/me/schemes", headers=h)
        except httpx.HTTPError:
            return "GET /v1/me/schemes", 0, False
        state["etag"] = r.headers.get("etag", state["etag"])
        return "GET /v1/me/schemes", r.status_code, r.status_code in (200, 304)
    return step


def make_sync(client, techs):
    async def step(state):
        if "t" not in state:
            state["t"] = random.choice(techs)
            state["cursor"] = None
            state["more"] = False
        t = state["t"]
        # snapshot pages until exhausted, then incremental polls; 3% of polls restart as a "new device" snapshot
        if state["cursor"] is not None and not state["more"] and random.random() < 0.03:
            state["cursor"] = None
        kind = "sync snapshot page" if (state["cursor"] is None or state["more"]) else "sync incremental poll"
        params = {"limit": 200}
        if state["cursor"]:
            params["since"] = state["cursor"]
        try:
            r = await client.get("/v1/sync", params=params, headers={"authorization": "Bearer " + t["token"]})
            if r.status_code == 200:
                j = r.json()
                state["cursor"], state["more"] = j["next_cursor"], j["has_more"]
        except httpx.HTTPError:
            return "GET /v1/sync (" + kind + ")", 0, False
        return "GET /v1/sync (" + kind + ")", r.status_code, r.status_code == 200
    return step


def make_bundles(client, techs):
    # each VU owns one tech session and walks through its pre-signed bodies; 15% of calls replay an earlier body (idempotent 200)
    async def step(state):
        if "t" not in state:
            state["t"] = random.choice(techs)
            state["i"] = 0
            state["sent"] = []
            state["lock"] = state["t"].setdefault("_lock", asyncio.Lock())
        t = state["t"]
        if state["sent"] and random.random() < 0.15:
            body, expect = random.choice(state["sent"]), 200
        else:
            async with state["lock"]:
                idx = t.setdefault("_next", 0)
                t["_next"] = idx + 1
            if idx >= len(t["bundles"]):
                body, expect = random.choice(state["sent"]) if state["sent"] else t["bundles"][0], 200
            else:
                body, expect = t["bundles"][idx], 201
                state["sent"].append((body, 200))
                body, expect = body, 201
        if isinstance(body, tuple):
            body, expect = body
        try:
            r = await client.post("/v1/bundles", content=body,
                                  headers={"authorization": "Bearer " + t["token"], "content-type": "application/json"})
        except httpx.HTTPError:
            return "POST /v1/bundles", 0, False
        label = "POST /v1/bundles (create 201)" if expect == 201 else "POST /v1/bundles (idempotent replay 200)"
        return label, r.status_code, r.status_code == expect
    return step


async def run(args, name, factory, data, concurrency):
    limits = httpx.Limits(max_connections=concurrency + 4, max_keepalive_connections=concurrency + 4)
    async with httpx.AsyncClient(base_url=args.base, limits=limits, timeout=30.0) as client:
        rec = Recorder()
        step = factory(client, data)
        start = time.perf_counter()
        warmup_end = start + args.warmup
        deadline = warmup_end + args.duration
        await asyncio.gather(*[vu_loop(deadline, warmup_end, rec, step) for _ in range(concurrency)])
        return rec.dump()


def worker_proc(args_dict, name, p):
    """One OS process = one event loop; the fixtures are partitioned so processes never share a pre-signed bundle."""
    args = argparse.Namespace(**args_dict)
    workers = json.loads((DATA / "workers.json").read_text())[p::args.procs]
    techs = json.loads((DATA / "techs.json").read_text())[p::args.procs]
    factory, kind = {"me_schemes": (make_me_schemes, workers), "sync_pull": (make_sync, techs), "bundle_create": (make_bundles, techs)}[name]
    conc = args.concurrency // args.procs + (1 if p < args.concurrency % args.procs else 0)
    random.seed(p + 1)
    return asyncio.run(run(args, name, factory, kind, conc))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:8080")
    ap.add_argument("--scenario", default="all", choices=["all", "me_schemes", "sync_pull", "bundle_create"])
    ap.add_argument("--concurrency", type=int, default=32)
    ap.add_argument("--duration", type=int, default=60)
    ap.add_argument("--warmup", type=int, default=10)
    ap.add_argument("--procs", type=int, default=2, help="driver processes (a single Python event loop saturates at a few hundred req/s)")
    ap.add_argument("--label", default="run")
    args = ap.parse_args()

    names = ["me_schemes", "sync_pull", "bundle_create"] if args.scenario == "all" else [args.scenario]
    results = {"label": args.label, "concurrency": args.concurrency, "procs": args.procs, "duration_s": args.duration, "warmup_s": args.warmup, "scenarios": {}}
    for n in names:
        print(f"== {n}: {args.concurrency} VUs in {args.procs} processes, {args.warmup}s warmup + {args.duration}s ...", flush=True)
        with multiprocessing.Pool(args.procs) as pool:
            parts = pool.starmap(worker_proc, [(vars(args), n, p) for p in range(args.procs)])
        rec = Recorder()
        for part in parts:
            rec.merge(part)
        results["scenarios"][n] = rec.summary(args.duration)
    (DATA / f"results-{args.label}.json").write_text(json.dumps(results, indent=2))
    print("\n| scenario / request | requests | rps | errors % | p50 ms | p95 ms | p99 ms | max ms |\n|---|---|---|---|---|---|---|---|")
    for n, labels in results["scenarios"].items():
        for label, s in labels.items():
            print(f"| {label} | {s['requests']} | {s['rps']} | {s['error_rate_pct']} | {s['p50_ms']} | {s['p95_ms']} | {s['p99_ms']} | {s['max_ms']} |")
    bad = sum(1 for labels in results["scenarios"].values() for s in labels.values() if s["error_rate_pct"] > 1.0)
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
