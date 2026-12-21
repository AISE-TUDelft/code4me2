"""Fixture ACP agent that is slow to exit once its stdin closes.

Stands in for a real agent that saves its state when the chat ends (the built-in
agent stores chat memory over HTTP): after stdin EOF it keeps running for a few
seconds before exiting, and it ignores SIGTERM meanwhile. Like the real agent it
does not handle Ctrl+Break: one that reached it would kill it at once, which is
how the Windows tests show that the proxy keeps console control events away from
its agent. With an argument, it writes ``saved`` to that file just before it
exits, so a test can tell an agent that finished from one that was killed.
"""

import signal
import sys
import time
from pathlib import Path

signal.signal(signal.SIGTERM, signal.SIG_IGN)
for line in sys.stdin.buffer:
    sys.stdout.buffer.write(line)
    sys.stdout.buffer.flush()
time.sleep(3)
if len(sys.argv) > 1:
    Path(sys.argv[1]).write_text("saved", encoding="utf-8")
