"""A loopback spool is reached directly, never through an HTTP proxy.

On Windows a manual system proxy whose bypass list is only ``<local>`` does not
cover ``127.0.0.1``, and ``HTTP_PROXY`` in the IDE's environment has the same
effect on every OS: the default ``urlopen`` would send the capability and the
batch to that proxy. These tests configure a recording "proxy" through the
environment (``urllib`` reads the environment before the system settings on
every OS) and check that the spool client goes straight to the loopback spool.
"""

from __future__ import annotations

import json
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from telemetry_acp_proxy import spool_client
from telemetry_acp_proxy.framing import encode_message
from telemetry_acp_proxy.normalize import ProxyNormalizer
from telemetry_acp_proxy.observe import AcpDirection, Observer
from telemetry_acp_proxy.spool_client import LocalSpoolClient, is_loopback_host

PROXY_VARIABLES = ("http_proxy", "HTTP_PROXY", "https_proxy", "HTTPS_PROXY", "all_proxy", "ALL_PROXY")


def _one_event():
    observed = Observer().observe(
        AcpDirection.HOST_TO_AGENT,
        encode_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}),
    )[0]
    return ProxyNormalizer().normalize_observed(observed)[0]


def _serve(handler):
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


@pytest.fixture
def servers(monkeypatch):
    """A loopback spool and a recording HTTP proxy configured in the environment."""
    seen = {"spool": [], "proxy": []}

    class Spool(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            seen["spool"].append(self.headers["X-Research-Capability"])
            reply = json.dumps(
                {"accepted": [e["event_id"] for e in body["events"]], "duplicate": [], "rejected": []}
            ).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(reply)))
            self.end_headers()
            self.wfile.write(reply)

        def log_message(self, *_args):
            pass

    class RecordingProxy(BaseHTTPRequestHandler):
        def do_POST(self):
            seen["proxy"].append(self.path)
            self.rfile.read(int(self.headers.get("Content-Length") or 0))
            self.send_response(502)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def log_message(self, *_args):
            pass

    spool, proxy = _serve(Spool), _serve(RecordingProxy)
    proxy_url = f"http://127.0.0.1:{proxy.server_address[1]}"
    for name in PROXY_VARIABLES:
        monkeypatch.setenv(name, proxy_url)
    for name in ("no_proxy", "NO_PROXY"):
        monkeypatch.delenv(name, raising=False)
    try:
        yield f"http://127.0.0.1:{spool.server_address[1]}/spool", seen
    finally:
        for server in (spool, proxy):
            server.shutdown()
            server.server_close()


def test_the_default_opener_would_send_the_spool_post_to_the_proxy(servers):
    # The control: the environment proxy really is in effect for 127.0.0.1.
    endpoint, seen = servers
    request = urllib.request.Request(endpoint, data=b"{}", method="POST")
    with pytest.raises(urllib.error.HTTPError):
        urllib.request.urlopen(request, timeout=5)
    assert seen["proxy"] == [endpoint] and seen["spool"] == []


def test_a_loopback_spool_post_bypasses_the_proxy(servers):
    endpoint, seen = servers
    client = LocalSpoolClient(endpoint, "cap-loopback", max_attempts=1)

    result = client.send([_one_event()])

    assert result.ok and result.sent == 1, result.error
    assert seen["spool"] == ["cap-loopback"]
    assert seen["proxy"] == []


@pytest.mark.parametrize(
    "host",
    ["127.0.0.1", "127.8.9.10", "localhost", "LocalHost.", "::1", "[::1]", "::ffff:127.0.0.1"],
)
def test_loopback_hosts(host):
    assert is_loopback_host(host)


@pytest.mark.parametrize(
    "host", [None, "", "0.0.0.0", "10.0.0.5", "192.168.1.1", "::", "example.org", "localhost.example.org"]
)
def test_other_hosts_are_not_loopback(host):
    assert not is_loopback_host(host)


class _Response:
    status = 200

    def __enter__(self):
        return self

    def __exit__(self, *_exc):
        return False

    def read(self):
        return b'{"accepted": [], "duplicate": [], "rejected": []}'


def test_only_loopback_targets_use_the_proxy_less_opener(monkeypatch):
    used: list[tuple[str, str]] = []

    class DirectOpener:
        def open(self, request, timeout=None):
            used.append(("direct", request.full_url))
            return _Response()

    def default_urlopen(request, timeout=None):
        used.append(("default", request.full_url))
        return _Response()

    monkeypatch.setattr(spool_client, "_DIRECT_OPENER", DirectOpener())
    monkeypatch.setattr(spool_client.urllib_request, "urlopen", default_urlopen)

    spool_client._http_transport("http://127.0.0.1:9/spool", "cap", {"events": []})
    spool_client._http_transport("http://[::1]:9/spool", "cap", {"events": []})
    spool_client._http_transport("https://spool.example.org/spool", "cap", {"events": []})

    assert used == [
        ("direct", "http://127.0.0.1:9/spool"),
        ("direct", "http://[::1]:9/spool"),
        ("default", "https://spool.example.org/spool"),
    ]


def test_the_direct_opener_has_no_proxy_handler():
    # An empty ProxyHandler replaces build_opener's default one (which reads the
    # environment and system settings) and registers no proxy route itself.
    assert not [
        handler
        for handler in spool_client._direct_opener().handlers
        if isinstance(handler, urllib.request.ProxyHandler)
    ]
