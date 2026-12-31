"""In-sandbox bridge: line-delimited JSON on stdin and stdout, one Jupyter
kernel per conversation.

The caller should treat everything this process says as hostile and check it
again, so the rules here (allowed result types, one line per message) are a
second fence, not the only one. Nothing is ever written to stderr or to any file
outside the kernels' working directory.

To the bridge (one JSON object per line, key ``type``):
  exec{kernel, cell, code}  interrupt{kernel, cell?}  restart{kernel}
  (``cell`` is an int or string, unique per kernel; an exec with any other id is ignored)
  shutdown{kernel?}         (without ``kernel``: stop everything and exit)
From the bridge:
  ready{kernels}                       once at start-up, before anything else
  ready{kernel}                        again after a restart of that kernel
  stream{cell, stream, text}           ``stream`` is stdout or stderr
  result{cell, mime, body, description?}
  error{cell, ename, evalue, traceback}
  done{cell, status}                   ok or error
Allowed result types: image/png (base64), TABLE_MIME (a JSON object) and
text/plain. Anything else, HTML and SVG included, is dropped.
"""

import asyncio
import itertools
import json
import os
import queue
import re
import signal
import subprocess
import sys
import threading
import traceback
from pathlib import Path

from jupyter_client.manager import KernelManager

TABLE_MIME = "application/vnd.picsure.table+json"
FIGURE_META_MIME = "application/vnd.picsure.figure+json"
KERNEL_ID = re.compile(r"[A-Za-z0-9._:-]{1,128}")
MIME_NAME = re.compile(r"[a-z]{1,20}/[A-Za-z0-9.+-]{1,60}")
STARTUP = (Path(__file__).with_name("kernel_startup.py")).read_text()
KERNEL_CWD = os.environ.get("SBX_CWD", "/scratch")
RUNTIME_DIR = os.environ.get("SBX_RUNTIME_DIR", "/tmp/kernels")
# A Unix socket path is limited to about 104 bytes (macOS) or 108 (Linux), and each
# kernel adds a suffix to this name, so keep the directory short and the name tiny.
MAX_IPC_PREFIX = 80
# For diagnosing a kernel that will not start: the tests set this and read stderr. It is
# never set in the image, so nothing is written to stderr there.
DEBUG = bool(os.environ.get("SBX_DEBUG"))


def debug_trace():
    if DEBUG:
        traceback.print_exc(file=sys.stderr)
_kernel_numbers = itertools.count(1)


class Output:
    """The only writer to the real stdout. fd 1 itself is pointed at /dev/null,
    so a stray print or a library cannot add a line the caller must parse."""

    def __init__(self):
        self._out = os.fdopen(os.dup(1), "w", buffering=1, encoding="utf-8")
        devnull = os.open(os.devnull, os.O_WRONLY)
        os.dup2(devnull, 1)
        self._lock = threading.Lock()

    def emit(self, message):
        line = json.dumps(message, separators=(",", ":"), ensure_ascii=True, allow_nan=False)
        with self._lock:
            self._out.write(line + "\n")


def result_for(data):
    """Pick the one allowed representation of a display bundle, or None."""
    if TABLE_MIME in data:
        return {"mime": TABLE_MIME, "body": data[TABLE_MIME]}
    if "image/png" in data:
        message = {"mime": "image/png", "body": data["image/png"]}
        meta = data.get(FIGURE_META_MIME)
        if isinstance(meta, dict):
            message["description"] = meta
        return message
    if "text/plain" in data:
        return {"mime": "text/plain", "body": data["text/plain"]}
    # Nothing allowed: say what kind of output there was, never its content, so the researcher is told it was withheld.
    for mime in data:
        if isinstance(mime, str) and MIME_NAME.fullmatch(mime):
            return {"mime": mime, "body": ""}
    return None


class KernelDied(RuntimeError):
    pass


class Kernel:
    """One conversation's kernel. A single worker thread does everything that talks to it
    (start, cells, restart), so asyncio's per-thread event loop is created once and closed
    when the kernel ends. A thread per cell leaked descriptors with every loop."""

    def __init__(self, kernel_id, out, on_closed):
        self.id = kernel_id
        self.out = out
        self.on_closed = on_closed
        self.manager = None
        self.client = None
        self.jobs = queue.Queue()
        self.closed = False
        self.running = None  # the cell id being executed, for a matching interrupt
        self.queued = set()  # cells submitted and not yet started
        self.cancelled = set()  # queued cells that were interrupted: they will not start
        self.run_lock = threading.Lock()  # running and the signal move together
        self.lock = threading.Lock()
        threading.Thread(target=self._work, daemon=True).start()

    # -- called from the bridge's main thread ------------------------------------------

    def submit_exec(self, cell, code):
        with self.run_lock:
            self.queued.add(cell)
        self._submit(lambda: self._run_cell(cell, code), cell)

    def submit_restart(self):
        self._submit(self._restart, None)

    def interrupt(self, cell=None):
        """Interrupt the running cell. With ``cell``, only if that cell is the one running,
        so a late interrupt cannot hit the next cell."""
        with self.run_lock:
            if cell is not None and cell != self.running:
                if cell in self.queued:
                    self.cancelled.add(cell)
                return
            process = self._process()
            if process is not None:
                process.send_signal(signal.SIGINT)

    def stop(self):
        """Kill the kernel process now (a running cell then ends) and let the worker finish.
        Only the worker calls the manager's own shutdown: two threads in it at once
        deadlock, which froze the whole bridge. This thread only signals the process."""
        self._close()
        process = self._process()
        if process is not None:
            try:
                process.kill()
            except Exception:
                pass

    def _process(self):
        manager = self.manager
        provisioner = getattr(manager, "provisioner", None)
        return getattr(provisioner, "process", None)

    def _submit(self, job, cell):
        with self.lock:
            if not self.closed:
                self.jobs.put(job)
                return
        if cell is not None:  # raced with a close: say so rather than never answering
            self._cell_failed(cell, RuntimeError("kernel closed"))

    def _close(self):
        with self.lock:
            if self.closed:
                return
            self.closed = True
            self.jobs.put(None)
        self.on_closed(self)

    # -- the worker thread -------------------------------------------------------------

    def _work(self):
        try:
            while True:
                job = self.jobs.get()
                if job is None:
                    return
                job()
        finally:
            self._teardown()

    def _teardown(self):
        try:
            if self.client is not None:
                self.client.stop_channels()
        except Exception:
            pass
        try:
            if self.manager is not None:
                self.manager.shutdown_kernel(now=True)
        except Exception:
            pass
        try:
            asyncio.get_event_loop_policy().get_event_loop().close()
        except Exception:
            pass

    def _ensure_started(self):
        if self.manager is not None:
            return
        Path(RUNTIME_DIR).mkdir(parents=True, exist_ok=True)
        prefix = str(Path(RUNTIME_DIR) / f"{os.getpid()}-{next(_kernel_numbers)}")
        if len(prefix) > MAX_IPC_PREFIX:
            raise ValueError("SBX_RUNTIME_DIR is too long for a Unix socket path")
        manager = KernelManager(kernel_name="python3")
        manager.transport = "ipc"
        manager.ip = prefix
        manager.start_kernel(
            cwd=KERNEL_CWD,
            stdout=subprocess.DEVNULL,
            stderr=None if DEBUG else subprocess.DEVNULL,
        )
        self.manager = manager  # from here teardown can clean up a half-started kernel
        self.client = manager.client()
        self.client.start_channels()
        self.client.wait_for_ready(timeout=60)
        self._run_startup()

    def _run_startup(self):
        msg_id = self.client.execute(STARTUP, silent=True, store_history=False)
        self._drain(msg_id, None)

    def _run_cell(self, cell, code):
        try:
            if self._skip_cancelled(cell):  # before a possibly long kernel start
                return
            self._ensure_started()
            if self.closed:  # shut down while it was starting
                raise RuntimeError("kernel closed")
            if self._skip_cancelled(cell, begin=True):
                return
            msg_id = self.client.execute(code, store_history=False, allow_stdin=False)
            status = self._drain(msg_id, cell)
        except Exception as exc:
            self._set_idle()
            self._cell_failed(cell, exc)
            self._close()
            return
        self._set_idle()
        self.out.emit({"type": "done", "cell": cell, "status": status})

    def _skip_cancelled(self, cell, begin=False):
        """True (after ending the cell as an error) if it was interrupted while queued. With
        ``begin``, otherwise mark it as the running cell."""
        with self.run_lock:
            skip = cell in self.cancelled
            if skip:
                self.cancelled.discard(cell)
                self.queued.discard(cell)
            elif begin:
                self.queued.discard(cell)
                self.running = cell
        if skip:  # emit outside the lock: a full stdout pipe must not block the main thread
            self.out.emit({"type": "done", "cell": cell, "status": "error"})
        return skip

    def _set_idle(self):
        with self.run_lock:
            self.running = None

    def _cell_failed(self, cell, exc):
        debug_trace()
        self.out.emit({"type": "error", "cell": cell, "ename": "SandboxError",
                       "evalue": f"the kernel could not run the cell ({type(exc).__name__})",
                       "traceback": []})
        self.out.emit({"type": "done", "cell": cell, "status": "error"})

    def _restart(self):
        try:
            self._ensure_started()
            self.manager.restart_kernel(now=True)
            self.client.wait_for_ready(timeout=60)
            self._run_startup()
        except Exception:
            debug_trace()
            self._close()  # no `ready`: the caller times out and starts over
            return
        self.out.emit({"type": "ready", "kernel": self.id})

    def _drain(self, msg_id, cell):
        """Forward iopub messages for ``msg_id`` until the kernel goes idle."""
        status = "ok"
        while True:
            try:
                msg = self.client.get_iopub_msg(timeout=1)
            except queue.Empty:
                if not self.manager.is_alive():
                    if self.closed:  # stopped on purpose: just end the cell
                        return "error"
                    # Killed (out of memory, os._exit, a crash): fail the cell and close, so the
                    # next cell gets a fresh kernel rather than a dead one.
                    raise KernelDied("the kernel process ended")
                continue
            if msg["parent_header"].get("msg_id") != msg_id:
                continue
            kind, content = msg["msg_type"], msg["content"]
            if cell is not None:
                if kind == "stream":
                    self.out.emit({"type": "stream", "cell": cell,
                                   "stream": content["name"], "text": content["text"]})
                elif kind in ("display_data", "execute_result"):
                    picked = result_for(content.get("data", {}))
                    if picked:
                        self.out.emit({"type": "result", "cell": cell, **picked})
                elif kind == "error":
                    status = "error"
                    self.out.emit({"type": "error", "cell": cell, "ename": content["ename"],
                                   "evalue": content["evalue"], "traceback": content["traceback"]})
            if kind == "status" and content["execution_state"] == "idle":
                return status


class Bridge:
    def __init__(self, out):
        self.out = out
        self.kernels = {}
        self.guard = threading.Lock()

    def kernel(self, kernel_id, create):
        with self.guard:
            kernel = self.kernels.get(kernel_id)
            if kernel is None and create:
                kernel = Kernel(kernel_id, self.out, self._forget)
                self.kernels[kernel_id] = kernel
            return kernel

    def _forget(self, kernel):
        """A kernel that closed (failed, or was shut down) stops being addressable, so the
        next cell for that conversation gets a fresh one."""
        with self.guard:
            if self.kernels.get(kernel.id) is kernel:
                del self.kernels[kernel.id]

    def handle(self, message):
        kind = message.get("type")
        kernel_id = message.get("kernel")
        if kind == "shutdown":
            return self.shutdown(kernel_id)
        if not isinstance(kernel_id, str) or not KERNEL_ID.fullmatch(kernel_id):
            return True
        cell = message.get("cell")
        if isinstance(cell, bool) or not isinstance(cell, (int, str)):
            # Cell ids are stored in sets, so only ints and strings are accepted. An invalid id
            # on an interrupt is dropped, not widened to "whatever is running".
            if kind == "interrupt" and "cell" in message:
                return True
            cell = None
        if kind == "exec" and isinstance(message.get("code"), str) and cell is not None:
            self.kernel(kernel_id, create=True).submit_exec(cell, message["code"])
        elif kind == "interrupt":
            kernel = self.kernel(kernel_id, create=False)
            if kernel:
                try:
                    kernel.interrupt(cell)
                except Exception:
                    pass
        elif kind == "restart":
            self.kernel(kernel_id, create=True).submit_restart()
        return True

    def shutdown(self, kernel_id):
        with self.guard:
            if kernel_id is None:
                doomed = list(self.kernels.values())
            else:
                doomed = [k for k in [self.kernels.get(kernel_id)] if k]
        for kernel in doomed:
            kernel.stop()
        return kernel_id is not None

    def serve(self, stdin):
        self.out.emit({"type": "ready", "kernels": []})
        for line in stdin:
            try:
                message = json.loads(line)
            except ValueError:
                continue
            try:
                if isinstance(message, dict) and not self.handle(message):
                    return
            except Exception:
                debug_trace()
                continue  # one bad message must not take down every kernel
        self.shutdown(None)


def main():
    out = Output()
    Bridge(out).serve(sys.stdin)


if __name__ == "__main__":
    main()
