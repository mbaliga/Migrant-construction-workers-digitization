"""CLI: `python -m ml_worker.cli serve|run|once`."""
from __future__ import annotations

import argparse
import signal
import sys
import threading

from .config import ConfigError, Settings
from .endpoint_guard import NonIndiaEndpointError
from .logging_setup import configure_logging


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="ml-worker")
    sub = ap.add_subparsers(dest="cmd", required=True)
    serve = sub.add_parser("serve", help="HTTP server + background poller")
    serve.add_argument("--host", default="127.0.0.1")
    serve.add_argument("--port", type=int, default=8090)
    sub.add_parser("run", help="poll loop only (no HTTP)")
    sub.add_parser("once", help="claim and process one batch, then exit")
    args = ap.parse_args(argv)
    configure_logging()
    try:
        settings = Settings.from_env()
        from .main import build_runner, create_app

        if args.cmd == "serve":
            import uvicorn

            uvicorn.run(create_app(settings), host=args.host, port=args.port, log_config=None)
            return 0
        runner = build_runner(settings)
    except (NonIndiaEndpointError, ConfigError, ValueError) as exc:
        print(f"ml-worker refused to start: {exc}", file=sys.stderr)
        return 2
    if args.cmd == "once":
        print(runner.process_once())
        return 0
    stop = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    runner.run_forever(stop)
    return 0


if __name__ == "__main__":
    sys.exit(main())
