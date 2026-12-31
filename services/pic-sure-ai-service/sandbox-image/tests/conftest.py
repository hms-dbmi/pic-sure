import json
import os
import queue
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path

import pytest

BRIDGE = Path(__file__).parent.parent / "bridge" / "bridge.py"
IMAGE = os.environ.get("SBX_IMAGE")  # image ID or tag; container tests need it
RUNTIME = os.environ.get("SBX_RUNTIME") or next(
    (r for r in ("docker", "podman") if shutil.which(r)), None
)


def production_flags(volume):
    """A representative isolation spec for the tests; the real one belongs to
    whatever starts the container."""
    return [
        "--rm", "--pull", "never", "--log-driver", "none", "--network", "none", "--read-only",
        "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
        "--pids-limit", "256", "--memory", "2g", "--memory-swap", "2g",
        "--tmpfs", "/tmp:rw,size=64m", "-v", f"{volume}:/scratch",
    ]


class BridgeProcess:
    """Drives the bridge as a host process would: lines in, lines out."""

    def __init__(self, argv, env=None, cwd="/scratch", preexec_fn=None):
        self.cwd = cwd
        self.fail_on_sandbox_error = False
        self.raw_stdout = []
        self.proc = subprocess.Popen(
            argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, text=True, env=env, preexec_fn=preexec_fn,
        )
        self.stderr = []
        self.lines = queue.Queue()
        threading.Thread(target=self._pump, daemon=True).start()
        threading.Thread(target=self._pump_stderr, daemon=True).start()

    def _pump_stderr(self):
        for line in self.proc.stderr:
            self.stderr.append(line)

    def _pump(self):
        for line in self.proc.stdout:
            self.raw_stdout.append(line)
            self.lines.put(line)
        self.lines.put(None)

    def send(self, **message):
        self.proc.stdin.write(json.dumps(message) + "\n")
        self.proc.stdin.flush()

    def next(self, timeout=90):
        line = self.lines.get(timeout=timeout)
        assert line is not None, "bridge closed stdout"
        return json.loads(line)

    def until_done(self, cell, timeout=90):
        """All messages for ``cell`` up to and including its ``done``."""
        seen = []
        while True:
            message = self.next(timeout)
            seen.append(message)
            if message["type"] == "error" and message.get("ename") == "SandboxError" \
                    and self.fail_on_sandbox_error:
                time.sleep(0.5)  # let the bridge's stderr arrive
                pytest.fail("kernel could not run the cell: " + message["evalue"]
                            + "\n--- bridge stderr ---\n" + "".join(self.stderr[-60:]))
            if message["type"] == "done" and message["cell"] == cell:
                return seen

    def run(self, kernel, cell, code):
        self.send(type="exec", kernel=kernel, cell=cell, code=code)
        return self.until_done(cell)

    def close(self):
        try:
            self.send(type="shutdown")
        except OSError:
            pass
        try:
            self.proc.wait(timeout=30)
        except subprocess.TimeoutExpired:
            self.proc.kill()


@pytest.fixture(scope="module", params=["local", "container"])
def bridge(request, tmp_path_factory):
    """The same protocol tests run against bridge.py directly and, where a
    container runtime and SBX_IMAGE exist, against the built image."""
    if request.param == "local":
        workdir = tmp_path_factory.mktemp("scratch")
        # Socket paths are length-limited (about 104 bytes on macOS), and pytest's
        # temp dir is long there, so the kernels' socket directory is kept short.
        socket_dir = tempfile.mkdtemp(prefix="sbx", dir="/tmp")
        env = dict(os.environ, SBX_CWD=str(workdir), SBX_RUNTIME_DIR=socket_dir)
        env.pop("MPLBACKEND", None)
        env["SBX_DEBUG"] = "1"
        process = BridgeProcess([sys.executable, str(BRIDGE)], env=env, cwd=str(workdir))
        volume = None
    else:
        if not (RUNTIME and IMAGE):
            pytest.skip("needs a container runtime and SBX_IMAGE")
        volume = f"sbx-test-{uuid.uuid4().hex[:12]}"
        argv = [RUNTIME, "run", "-i", *production_flags(volume), IMAGE]
        process = BridgeProcess(argv)
    assert process.next() == {"type": "ready", "kernels": []}
    process.fail_on_sandbox_error = True
    yield process
    process.close()
    if volume:
        subprocess.run([RUNTIME, "volume", "rm", "-f", volume], capture_output=True)
