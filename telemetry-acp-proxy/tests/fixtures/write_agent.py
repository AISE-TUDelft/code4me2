"""Fixture agent that writes one file through ACP ``fs/write_text_file`` (decision 09).

On ``initialize`` it sends one ``fs/write_text_file`` request (id ``"write-1"``,
session ``WRITE_AGENT_SESSION``) for the path in ``WRITE_AGENT_PATH``, waits for
the host's answer to it, then answers ``initialize``. It exits at EOF. It never
touches the file itself: the host applies the write.
"""

from __future__ import annotations

import json
import os
import sys


def _send(message: dict) -> None:
    # Write raw UTF-8 LF bytes so Windows text-mode stdout does not translate LF to CRLF.
    sys.stdout.buffer.write((json.dumps(message, separators=(",", ":")) + "\n").encode("utf-8"))
    sys.stdout.buffer.flush()


def main() -> int:
    path = os.environ.get("WRITE_AGENT_PATH", "/tmp/write-agent-target.txt")
    session = os.environ.get("WRITE_AGENT_SESSION", "write-agent-session")
    stdin = sys.stdin
    while True:
        line = stdin.readline()
        if not line:
            return 0
        line = line.strip()
        if not line:
            continue
        message = json.loads(line)
        if message.get("method") != "initialize":
            continue
        _send(
            {
                "jsonrpc": "2.0",
                "id": "write-1",
                "method": "fs/write_text_file",
                "params": {"sessionId": session, "path": path, "content": "written by the agent\n"},
            }
        )
        while True:
            answer = stdin.readline()
            if not answer:
                return 0
            if answer.strip() and json.loads(answer).get("id") == "write-1":
                break
        _send({"jsonrpc": "2.0", "id": message.get("id"), "result": {"protocolVersion": 1}})


if __name__ == "__main__":
    raise SystemExit(main())
