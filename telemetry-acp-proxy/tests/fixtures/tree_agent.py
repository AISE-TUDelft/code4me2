"""Fixture agent that starts a child of its own and then only waits.

It writes one JSON-RPC notification naming both processes,
``{"method": "test/tree", "params": {"agent": <pid>, "grandchild": <pid>}}``,
and then neither reads stdin nor exits on its own: only stopping its process
tree ends it and the grandchild. Tests use it to show that the proxy owns the
whole tree (a POSIX process group, a Windows Job Object).
"""

import json
import os
import subprocess
import sys
import time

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
time.sleep(120)
