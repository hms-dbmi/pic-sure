"""Bridge protocol tests against a real ipykernel (no container needed).

The container-level checks (user, read-only root, banned binaries, package
list) are in test_image.py, which needs a Docker or Podman host.
"""

import json
import os
import sys
import tempfile
import time

import pytest

PNG_MAGIC = "iVBORw0KGgo"  # base64 of the PNG signature


def results(messages):
    return [m for m in messages if m["type"] == "result"]


def test_first_line_is_ready_and_nothing_came_before(bridge):
    assert bridge.raw_stdout[0].strip() == '{"type":"ready","kernels":[]}'


def test_python_cell_streams_and_returns_expected_messages(bridge):
    messages = bridge.run("conv-a", 1, "print('hello')\n1 + 1")
    assert [m["type"] for m in messages] == ["stream", "result", "done"]
    assert messages[0] == {"type": "stream", "cell": 1, "stream": "stdout", "text": "hello\n"}
    assert messages[1]["mime"] == "text/plain" and messages[1]["body"] == "2"
    assert messages[2]["status"] == "ok"


def test_error_cell_reports_error_and_done_error(bridge):
    messages = bridge.run("conv-a", 2, "1/0")
    assert messages[0]["type"] == "error" and messages[0]["ename"] == "ZeroDivisionError"
    assert messages[-1] == {"type": "done", "cell": 2, "status": "error"}


def test_plot_is_png_only_with_labels_read_from_the_figure(bridge):
    messages = bridge.run(
        "conv-a", 3,
        "import matplotlib.pyplot as plt\n"
        "fig, ax = plt.subplots()\nax.plot([1, 2, 3])\n"
        "ax.set_title('Age by group'); ax.set_xlabel('group'); ax.set_ylabel('age')\nNone",
    )
    found = results(messages)
    assert len(found) == 1
    assert found[0]["mime"] == "image/png" and found[0]["body"].startswith(PNG_MAGIC)
    assert found[0]["description"]["axes"] == [
        {"title": "Age by group", "xlabel": "group", "ylabel": "age"}
    ]


def test_table_is_a_json_table_and_not_html(bridge):
    messages = bridge.run(
        "conv-a", 4, "import pandas as pd\npd.DataFrame({'a': [1, 2], 'b': ['x', None]})"
    )
    found = results(messages)
    assert len(found) == 1
    assert found[0]["mime"] == "application/vnd.picsure.table+json"
    body = found[0]["body"]
    assert body["columns"] == [{"name": "a", "dtype": "int64"}, {"name": "b", "dtype": "object"}]
    assert body["rows"] == [[1, "x"], [2, None]]
    assert body["totalRows"] == 2 and body["truncated"] is False
    assert "<table" not in json.dumps(messages)


def test_table_over_the_row_cap_is_truncated_and_says_so(bridge):
    messages = bridge.run("conv-a", 5, "import pandas as pd\npd.DataFrame({'a': range(10_050)})")
    body = results(messages)[0]["body"]
    assert len(body["rows"]) == 10_000
    assert body["totalRows"] == 10_050 and body["truncated"] is True


def test_html_and_svg_get_no_such_result(bridge):
    messages = bridge.run(
        "conv-a", 6,
        "from IPython.display import HTML, SVG, display\n"
        "display(HTML('<b>x</b>'))\ndisplay(SVG('<svg xmlns=\"http://www.w3.org/2000/svg\"/>'))\n",
    )
    assert all(m["mime"] == "text/plain" for m in results(messages))
    assert "<b>" not in json.dumps(messages) and "<svg" not in json.dumps(messages)


def test_a_bundle_with_no_allowed_form_is_reported_by_its_type_with_no_content(bridge):
    messages = bridge.run(
        "conv-a", 40,
        "from IPython.display import display\n"
        "display({'text/html': '<b>x</b>'}, raw=True)\n"
        "display({'image/svg+xml': '<svg xmlns=\"http://www.w3.org/2000/svg\"/>'}, raw=True)\n",
    )
    assert [(m["mime"], m["body"]) for m in results(messages)] == [("text/html", ""), ("image/svg+xml", "")]
    assert "<b>" not in json.dumps(messages) and "<svg" not in json.dumps(messages)


def test_kernels_share_the_folder_but_not_variables(bridge):
    bridge.run("conv-b", 7, "secret = 41\nopen('cohort.csv', 'w').write('a\\n1\\n')")
    other = bridge.run("conv-c", 8, "import os\nprint(os.getcwd())\nprint(open('cohort.csv').read())\nsecret")
    assert other[0]["text"].split() == [bridge.cwd, "a", "1"]
    assert any(m["type"] == "error" and m["ename"] == "NameError" for m in other)
    assert bridge.run("conv-b", 9, "secret")[0]["body"] == "41"


def test_interrupt_stops_a_runaway_cell_and_the_kernel_is_usable(bridge):
    bridge.send(type="exec", kernel="conv-d", cell=10,
                code="print('running', flush=True)\nwhile True: pass")
    # Interrupt only once the cell is really running: a new kernel can take a while to
    # start, and an interrupt that arrives before the cell does nothing.
    while True:
        started = bridge.next()
        if started["type"] == "stream" and started["cell"] == 10:
            break
    bridge.send(type="interrupt", kernel="conv-d", cell=10)
    messages = bridge.until_done(10)
    assert messages[-1]["status"] == "error"
    assert bridge.run("conv-d", 11, "'alive'")[0]["body"] == "'alive'"


def test_a_kernel_that_dies_mid_cell_fails_the_cell_and_the_next_cell_gets_a_fresh_kernel(bridge):
    bridge.run("conv-g", 17, "kept = 1")
    expected, bridge.fail_on_sandbox_error = bridge.fail_on_sandbox_error, False  # this one is meant
    try:
        died = bridge.run("conv-g", 18, "import os\nos._exit(1)")
    finally:
        bridge.fail_on_sandbox_error = expected
    assert any(m["type"] == "error" and m["ename"] == "SandboxError" for m in died)
    assert died[-1] == {"type": "done", "cell": 18, "status": "error"}
    after = bridge.run("conv-g", 19, "kept")
    assert any(m["type"] == "error" and m["ename"] == "NameError" for m in after)


def test_an_interrupt_for_another_cell_does_not_touch_the_running_one(bridge):
    bridge.send(type="exec", kernel="conv-h", cell=20, code="import time\nprint('go', flush=True)\ntime.sleep(3)\n'finished'")
    while bridge.next()["type"] != "stream":
        pass
    bridge.send(type="interrupt", kernel="conv-h", cell=19)
    messages = bridge.until_done(20)
    assert messages[-1]["status"] == "ok"
    assert any(m["type"] == "result" and m["body"] == "'finished'" for m in messages)


def test_an_interrupt_for_a_queued_cell_stops_it_from_starting(bridge):
    bridge.send(type="exec", kernel="conv-i", cell=22,
                code="import time\nprint('go', flush=True)\ntime.sleep(2)")
    while bridge.next()["type"] != "stream":
        pass
    bridge.send(type="exec", kernel="conv-i", cell=23, code="print('should not run')")
    bridge.send(type="interrupt", kernel="conv-i", cell=23)
    assert bridge.until_done(22)[-1]["status"] == "ok"
    assert bridge.until_done(23) == [{"type": "done", "cell": 23, "status": "error"}]


def test_a_title_set_on_the_left_is_still_reported(bridge):
    messages = bridge.run(
        "conv-a", 21,
        "import matplotlib.pyplot as plt\nfig, ax = plt.subplots()\n"
        "ax.set_title('Survival by arm', loc='left')\nNone",
    )
    assert results(messages)[0]["description"]["axes"][0]["title"] == "Survival by arm"


def test_restart_clears_variables_and_says_ready_again(bridge):
    bridge.run("conv-e", 12, "x = 1\nopen('kept.txt', 'w').write('k')")
    bridge.send(type="restart", kernel="conv-e")
    assert bridge.next() == {"type": "ready", "kernel": "conv-e"}
    after = bridge.run("conv-e", 13, "import os\nprint(os.path.exists('kept.txt'))\nx")
    assert after[0]["text"].strip() == "True"
    assert any(m["type"] == "error" and m["ename"] == "NameError" for m in after)


def test_kernel_shutdown_stops_one_kernel_and_a_new_exec_gets_a_fresh_one(bridge):
    bridge.run("conv-f", 14, "z = 5")
    bridge.send(type="shutdown", kernel="conv-f")
    fresh = bridge.run("conv-f", 15, "z")
    assert any(m["type"] == "error" and m["ename"] == "NameError" for m in fresh)


def test_malformed_lines_and_unsafe_kernel_ids_are_ignored(bridge):
    bridge.proc.stdin.write("not json\n[1]\n")
    bridge.send(type="exec", kernel="../evil", cell=99, code="1")
    bridge.send(type="bogus", kernel="conv-a")
    assert bridge.run("conv-a", 16, "'still fine'")[0]["body"] == "'still fine'"


def test_nothing_but_protocol_lines_on_stdout(bridge):
    for line in bridge.raw_stdout:
        assert json.loads(line)["type"] in {"ready", "stream", "result", "error", "done"}


def test_a_kernel_that_cannot_start_is_an_error_and_the_bridge_survives(tmp_path):
    """A socket directory too long for a Unix socket path used to leave a dead kernel
    registered, and the next interrupt crashed the bridge."""
    import os
    import sys
    from conftest import BRIDGE, BridgeProcess

    env = dict(os.environ, SBX_CWD=str(tmp_path), SBX_RUNTIME_DIR="/tmp/" + "x" * 100)
    process = BridgeProcess([sys.executable, str(BRIDGE)], env=env, cwd=str(tmp_path))
    try:
        assert process.next() == {"type": "ready", "kernels": []}
        first = process.run("conv-a", 1, "1")
        assert first[0]["type"] == "error" and first[0]["ename"] == "SandboxError"
        process.send(type="interrupt", kernel="conv-a", cell=1)
        again = process.run("conv-a", 2, "1")
        assert again[-1] == {"type": "done", "cell": 2, "status": "error"}
        assert process.proc.poll() is None
    finally:
        process.close()


@pytest.mark.skipif(not os.path.isdir("/proc/self/fd"), reason="counts descriptors via /proc")
def test_cells_and_restarts_do_not_leak_file_descriptors(tmp_path):
    """Each cell used to run in a new thread whose asyncio event loop was never closed, and
    each restart leaked a few more, so a long session crept toward the open-file limit."""
    from conftest import BRIDGE, BridgeProcess

    socket_dir = tempfile.mkdtemp(prefix="sbx", dir="/tmp")
    env = dict(os.environ, SBX_CWD=str(tmp_path), SBX_RUNTIME_DIR=socket_dir, SBX_DEBUG="1")
    process = BridgeProcess([sys.executable, str(BRIDGE)], env=env, cwd=str(tmp_path))
    process.fail_on_sandbox_error = True

    def open_fds():
        return len(os.listdir(f"/proc/{process.proc.pid}/fd"))

    try:
        assert process.next() == {"type": "ready", "kernels": []}
        for cell in range(1, 6):
            process.run("conv-leak", cell, "1")
        baseline = open_fds()
        for cell in range(6, 66):
            process.run("conv-leak", cell, "1")
        assert open_fds() - baseline <= 3, "cells leak descriptors"
        before = open_fds()
        for _ in range(3):
            process.send(type="restart", kernel="conv-leak")
            assert process.next() == {"type": "ready", "kernel": "conv-leak"}
        assert open_fds() - before <= 3, "restarts leak descriptors"
        process.send(type="shutdown", kernel="conv-leak")
        deadline = time.time() + 10
        while open_fds() > baseline - 20 and time.time() < deadline:
            time.sleep(0.2)
        assert open_fds() <= baseline - 20, "a shut down kernel still holds its descriptors"
    finally:
        process.close()


def test_shutting_down_a_kernel_and_running_a_cell_at_once_does_not_hang(tmp_path):
    """The main thread and the kernel's worker both called shutdown_kernel and deadlocked,
    which froze the whole bridge. Own process, so a hang cannot poison other tests."""
    from conftest import BRIDGE, BridgeProcess

    socket_dir = tempfile.mkdtemp(prefix="sbx", dir="/tmp")
    env = dict(os.environ, SBX_CWD=str(tmp_path), SBX_RUNTIME_DIR=socket_dir, SBX_DEBUG="1")
    process = BridgeProcess([sys.executable, str(BRIDGE)], env=env, cwd=str(tmp_path))
    process.fail_on_sandbox_error = True
    try:
        assert process.next() == {"type": "ready", "kernels": []}
        for cell in range(1, 9, 2):
            process.run("conv-quick", cell, "z = 5")
            process.send(type="shutdown", kernel="conv-quick")
            fresh = process.run("conv-quick", cell + 1, "z")
            assert any(m["type"] == "error" and m["ename"] == "NameError" for m in fresh)
    finally:
        process.close()
