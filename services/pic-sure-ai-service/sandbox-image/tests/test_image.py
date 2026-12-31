"""Image checks that need a real container runtime. Skipped without one.

  SBX_IMAGE=<image id or tag> python -m pytest tests/test_image.py

Run on a machine with Docker or Podman, with the image loaded (scripts/build-image.sh).
"""

import base64
import json
import re
import subprocess
import uuid
from pathlib import Path

import pytest

from conftest import IMAGE, RUNTIME, BridgeProcess, production_flags
from pdf_samples import TWO_COLUMN, TWO_COLUMN_TEXT

pytestmark = pytest.mark.skipif(
    not (RUNTIME and IMAGE), reason="needs a container runtime and SBX_IMAGE"
)

REQUIREMENTS = Path(__file__).parent.parent / "requirements.txt"
BANNED = ["curl", "wget", "ssh", "scp", "sftp", "nc", "ncat", "netcat", "telnet", "ftp",
          "gcc", "cc", "c++", "g++", "clang", "make", "ld", "as", "rustc", "go",
          "apt", "apt-get", "dpkg", "pip", "pip3", "conda", "npm"]
PARSE_PDF = ["/opt/sandbox/parse_pdf.py", "50", "100000", "5", "30"]
RENDER_PAGE = ["/opt/sandbox/render_page.py", "1", "1568", "30", "2000000"]
SECRET_NAME = re.compile(r"SECRET|TOKEN|PASSWORD|PASSWD|KEY|CREDENTIAL|AWS_", re.I)


@pytest.fixture(scope="module")
def volume():
    name = f"sbx-test-{uuid.uuid4().hex[:12]}"
    yield name
    subprocess.run([RUNTIME, "volume", "rm", "-f", name], capture_output=True)


def sh(volume, script, *, entrypoint="/bin/sh"):
    result = subprocess.run(
        [RUNTIME, "run", *production_flags(volume), "--entrypoint", entrypoint, IMAGE,
         *(["-c", script] if entrypoint == "/bin/sh" else [])],
        capture_output=True, text=True, timeout=120,
    )
    return result


def test_runs_as_an_unprivileged_user(volume):
    assert sh(volume, "id -u").stdout.strip() == "10001"


def test_root_is_read_only_and_only_tmp_and_the_session_folder_are_writable(volume):
    assert sh(volume, "touch /usr/x").returncode != 0
    assert sh(volume, "touch /opt/x").returncode != 0
    assert sh(volume, "touch /tmp/x").returncode == 0
    assert sh(volume, "touch /scratch/x").returncode == 0


def test_the_bridge_files_are_readable_but_not_writable_by_the_sandbox_user(volume):
    # The modes come from the build checkout unless the Dockerfile sets them; a build host with umask 027 once made them root-only.
    for name in ("bridge.py", "kernel_startup.py", "parse_pdf.py", "render_page.py"):
        assert sh(volume, f"cat /opt/sandbox/{name} > /dev/null").returncode == 0
        assert sh(volume, f"test ! -w /opt/sandbox/{name}").returncode == 0


def test_installed_packages_match_the_list_in_the_repository(volume):
    pins = {}
    for line in REQUIREMENTS.read_text().splitlines():
        found = re.match(r"^([A-Za-z0-9_.-]+)==([^\s;\\]+)", line)
        if found:
            pins[re.sub(r"[-_.]+", "-", found.group(1)).lower()] = found.group(2)
    script = (
        "import importlib.metadata as m, re, json;"
        "print(json.dumps({re.sub(r'[-_.]+','-',d.metadata['Name']).lower(): d.version"
        " for d in m.distributions()}))"
    )
    out = subprocess.run(
        [RUNTIME, "run", *production_flags(volume), "--entrypoint", "/opt/venv/bin/python",
         IMAGE, "-c", script], capture_output=True, text=True, timeout=120,
    ).stdout
    assert json.loads(out) == pins


def test_banned_tools_are_absent(volume):
    script = "for b in " + " ".join(BANNED) + "; do command -v $b; done; true"
    assert sh(volume, script).stdout.strip() == ""


def test_pip_cannot_run_at_all(volume):
    result = subprocess.run(
        [RUNTIME, "run", *production_flags(volume), "--entrypoint", "/opt/venv/bin/python",
         IMAGE, "-m", "pip", "--version"], capture_output=True, text=True, timeout=120,
    )
    assert result.returncode != 0


def test_environment_and_image_hold_no_secrets(volume):
    env = dict(line.split("=", 1) for line in sh(volume, "env").stdout.splitlines() if "=" in line)
    suspicious = [n for n in env if SECRET_NAME.search(n)]
    # The python base image sets GPG_KEY to the public key ID it verifies Python's source
    # with. Allow that name only while its value is a key fingerprint (hex, 16 to 40 chars).
    if "GPG_KEY" in suspicious and re.fullmatch(r"[0-9A-Fa-f]{16,40}", env["GPG_KEY"]):
        suspicious.remove("GPG_KEY")
    assert suspicious == []
    files = sh(
        volume,
        "find / -xdev \\( -name '.aws' -o -name 'credentials' -o -name '.netrc' "
        "-o -name '.git-credentials' -o -name 'id_rsa*' -o -name '*.pem' -o -name '.env' \\) "
        "-not -path '/proc/*' -not -path '*/site-packages/*' -not -path '/etc/ssl/*' "
        "-not -path '/usr/share/*' -not -path '/usr/lib/ssl/*' 2>/dev/null",
    ).stdout
    assert files.strip() == ""


def test_the_parse_script_reads_a_pdf_and_leaves_the_session_folder_alone(volume):
    listing = "find /scratch -printf '%p %s %T@\\n' | sort"
    assert sh(volume, "echo cohort > /scratch/cohort.csv").returncode == 0
    before = sh(volume, listing).stdout
    result = subprocess.run(
        [RUNTIME, "run", "-i", *production_flags(volume), "--entrypoint", "/opt/venv/bin/python",
         IMAGE, "-I", *PARSE_PDF], input=TWO_COLUMN, capture_output=True, timeout=120,
    )
    assert json.loads(result.stdout) == {"ok": True, "pages": TWO_COLUMN_TEXT}
    assert "cohort.csv" in before
    assert sh(volume, listing).stdout == before


def test_the_page_script_draws_a_page_and_leaves_the_session_folder_alone(volume):
    listing = "find /scratch -printf '%p %s %T@\\n' | sort"
    before = sh(volume, listing).stdout
    result = subprocess.run(
        [RUNTIME, "run", "-i", *production_flags(volume), "--entrypoint", "/opt/venv/bin/python",
         IMAGE, "-I", *RENDER_PAGE], input=TWO_COLUMN, capture_output=True, timeout=120,
    )
    answer = json.loads(result.stdout)
    assert answer["ok"] is True, answer
    assert base64.b64decode(answer["png"]).startswith(b"\x89PNG")
    assert sh(volume, listing).stdout == before


def test_the_parse_script_runs_beside_a_busy_kernel(volume):
    name = f"sbx-test-{uuid.uuid4().hex[:12]}"
    process = BridgeProcess(
        [RUNTIME, "run", "-i", "--name", name, *production_flags(volume), IMAGE])
    try:
        assert process.next() == {"type": "ready", "kernels": []}
        process.run("conv", 1, "import time")
        process.send(type="exec", kernel="conv", cell=2,
                     code="print('started', flush=True); time.sleep(5)")
        assert process.next()["text"].strip() == "started"
        result = subprocess.run(
            [RUNTIME, "exec", "-i", name, "/opt/venv/bin/python", "-I", *PARSE_PDF],
            input=TWO_COLUMN, capture_output=True, timeout=60,
        )
        assert json.loads(result.stdout) == {"ok": True, "pages": TWO_COLUMN_TEXT}
        assert process.lines.empty(), "the cell ended before the parse did"
        assert process.until_done(2)[-1]["status"] == "ok"
    finally:
        process.close()
