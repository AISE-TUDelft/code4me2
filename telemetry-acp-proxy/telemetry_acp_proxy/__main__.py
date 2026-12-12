"""``python -m telemetry_acp_proxy``: the Windows bundle starts the proxy this way.

Importing the package already loaded its third-party native module with retries
(:mod:`._app_control`). The main module is imported the same way, so on Windows a
module Application Control refuses on first sight there is retried too, within the
same 14 seconds per process; elsewhere it is a plain import.
"""

from telemetry_acp_proxy._app_control import import_with_retry

if __name__ == "__main__":
    raise SystemExit(import_with_retry("telemetry_acp_proxy.main").main())
