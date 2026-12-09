"""Fixture agent that saves its state after stdin EOF and leaves a child running.

It starts a child of its own and writes one JSON-RPC notification naming both
processes, ``{"method": "test/tree", "params": {"agent": <pid>, "grandchild":
<pid>}}``. It then reads stdin until EOF, takes two seconds to "save" (the
built-in agent stores chat memory over HTTP once its stdin closes), writes
``saved`` to the file named by its first argument and exits without stopping its
child. Tests use it to show that a proxy killed right after the host ended the
chat still lets the agent finish, and, on Windows, that the agent's child ends
when the agent does.
"""

import json
import os
import subprocess
import sys
import time
from pathlib import Path

grandchild = subprocess.Popen(
    [sys.executable, "-c", "import time; time.sleep(120)"],
    stdin=subprocess.DEVNULL,
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
)
notice = {
    "jsonrpc": "2.0",
    "method": "test/tree",
    "params": {"agent": os.getpid(), "grandchild": grandchild.pid},
}
sys.stdout.buffer.write(json.dumps(notice).encode("utf-8") + b"\n")
sys.stdout.buffer.flush()
for _line in sys.stdin.buffer:
    pass
time.sleep(2)
Path(sys.argv[1]).write_text("saved", encoding="utf-8")
