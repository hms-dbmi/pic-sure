# Sandbox image

The container model-written Python runs in. One
pinned image: Python kernels (ipykernel, no JupyterLab) driven by a small bridge
over line-delimited JSON on stdin and stdout. No network, no installs, no
credentials. Isolation settings (network, capabilities, limits) are applied by
whatever starts the container, not by the image.

| File | What it is |
| ---- | ---------- |
| `Dockerfile` | The recipe. Base image pinned by digest; wheels only, hash-checked. |
| `requirements.in` | The packages model code can use. Edit this to change them. |
| `requirements-macos.txt` | One extra pin (`appnope`) for running the tests natively on macOS. Not used by the image. |
| `requirements.txt` | The full pinned list with hashes (`scripts/lock-requirements.sh`). Review this. |
| `bridge/bridge.py` | The bridge. Protocol in its docstring. |
| `bridge/kernel_startup.py` | Runs in each kernel first: PNG, JSON tables and text only. |
| `bridge/parse_pdf.py` | Turns a PDF into text by page. Run by the service, not by a kernel. |
| `bridge/render_page.py` | Draws one page of a PDF as a PNG. Run by the service, not by a kernel. |
| `scripts/build-image.sh` | Build, `save` to a tarball, print the image ID and tarball sha256. |
| `tests/` | `test_bridge.py` (protocol, real kernel), `test_parse_pdf.py` and `test_render_page.py` (PDF scripts) and `test_image.py` (container). |

## Build and carry to a host with no internet

```sh
scripts/build-image.sh docker # or podman
# copy sbx-image.tar over; on the host:
docker load --input sbx-image.tar
docker image inspect --format '{{.Id}}' pic-sure-sandbox:local
```

A loaded tarball has no registry digest, so pin the **image ID** (`sha256:...`),
which is the same on every host that loads the same tarball. Start it with
`--pull never`. Podman prints the ID without the `sha256:` prefix; the script
prints it with the prefix, so compare after adding it.

## Tests

There are two layers. Run them in this order:

1. **Bridge and PDF tests** need only the Python venv: no Docker, no image. The
   bridge tests use a real kernel. Quick, so do them first.
2. **Image tests** need the built image, so build it before running them. They
   check the image itself and rerun the bridge tests inside the container.

From this directory. Use **Python 3.12**, the image's version: the lock file was
resolved for it, and an older Python (macOS's system `python3` is 3.9) fails with
"no matching distribution" errors.

```sh
# set up once
python3.12 -m venv .venv
.venv/bin/python --version # must be 3.12.x
.venv/bin/pip install --require-hashes --only-binary=:all: --no-binary=autograd-gamma -r requirements.txt
.venv/bin/pip install pytest  # separate: requirements.txt is hash-locked

# 1. bridge and PDF tests (no container)
.venv/bin/python -m pytest tests/test_bridge.py tests/test_parse_pdf.py tests/test_render_page.py

# 2. build the image, then run everything against it
docker build --tag pic-sure-sandbox:local .
SBX_IMAGE=pic-sure-sandbox:local .venv/bin/python -m pytest
```

**On macOS**, two changes (the Linux image and CI need neither):

- Add `--no-deps` to the install line above. `requirements.txt` is locked on Linux,
  so it omits macOS-only dependencies, and pip's hash mode refuses an unpinned one.
  The lock already lists everything else, and every file is still hash-checked.
- Then install the one macOS-only package, hash-pinned: `ipykernel` imports
  `appnope` on macOS, and the kernel will not start without it.

```sh
.venv/bin/pip install --require-hashes --no-deps -r requirements-macos.txt
```

`autograd-gamma` (a `lifelines` dependency) is published only as a source
package, so the install allows a source build for that one package. It is pure
Python and still hash-checked; nothing else is built from source.

`scripts/build-image.sh` is not part of testing. It is the separate step for
producing the tarball for the no-internet host: it saves the tarball and builds
for `linux/amd64` (the BDC host's architecture; override with `SBX_PLATFORM`).
The local `docker build` above is native, so on an Apple Silicon machine it is
arm64 and only good for testing. Anything carried to the host must come from
`build-image.sh`, and the image ID to pin is that tarball's, since the ID differs
by architecture.

The image tests need Docker or Podman (`SBX_RUNTIME` overrides which). They skip
without one.

## Protocol

One JSON object per line, key `type` (full list in the `bridge.py` docstring):

- To the bridge: `exec{kernel, cell, code}`, `interrupt{kernel, cell}`,
  `restart{kernel}`, `shutdown{kernel?}`.
- From the bridge: `ready`, `stream`, `result`, `error`, `done`.

Details:

- `stream{cell, stream, text}`: the field is `stream` (`stdout` or `stderr`).
- `ready{kernels: []}` once at start; `ready{kernel}` after each `restart`.
- `shutdown{kernel}` stops one kernel (for eviction); `shutdown` alone stops all.
- `result` for a figure may carry `description{title, axes[{title, xlabel,
  ylabel}]}`, read from the figure object. Treat it like any other output.
- Table results use mime `application/vnd.picsure.table+json`; the body is a
  JSON object `{columns[{name, dtype}], rows, totalRows, truncated}`, at most
  10,000 rows.
- `done.status` is `ok` or `error`. A timeout is the caller's call:
  it sends `interrupt` and the cell ends `error`.
  `interrupt` with a `cell` acts only if that cell is running; if it is still queued it
  never starts and ends with a bare `done{error}`; otherwise it is ignored. Without
  `cell` it interrupts whatever is running. Cell ids are ints or strings, unique per
  kernel; an `exec` with another kind of id is ignored.
- A kernel that dies mid-cell (out of memory, `os._exit`) fails that cell with a
  `SandboxError`; the next `exec` gets a fresh kernel.
- The bridge ignores malformed lines and unsafe kernel ids rather than dying.
  The caller should still enforce the same rules on what it receives: the
  bridge is untrusted.

## Reading a PDF

`parse_pdf.py` turns an attached paper into text. The service runs it with the
runtime's `exec` beside the bridge, with the PDF on stdin:

```sh
docker exec -i <container> /opt/venv/bin/python -I /opt/sandbox/parse_pdf.py \
  <max_pages> <max_chars> <min_chars> <timeout_seconds> < paper.pdf
```

It prints one JSON object on one line and exits 0, whatever the file holds:
`{"ok": true, "pages": ["text of page 1", ...]}` or `{"ok": false, "error": "<code>"}`.

| Code | Meaning |
| ---- | ------- |
| `not_pdf` | No PDF header |
| `damaged` | It could not be read, or needed more than 512 MB of memory |
| `locked` | It needs a password, or uses AES encryption, which `pypdf` cannot open without another library |
| `no_text` | Fewer than `min_chars` characters, not counting spaces. Probably a scan |
| `too_many_pages`, `too_much_text` | Over a limit. No partial text is returned |
| `timeout` | It took longer than `timeout_seconds` |

It writes nothing to disk. A PDF is untrusted, so the caller should check the
shape and size of the output again.

## Drawing a page of a PDF

`render_page.py` draws one page, for a model that takes images to be asked about its
figures. The service runs it the same way, only when images are switched on:

```sh
docker exec -i <container> /opt/venv/bin/python -I /opt/sandbox/render_page.py \
  <page> <max_side_px> <timeout_seconds> <max_png_bytes> < paper.pdf
```

It prints `{"ok": true, "png": "<base64>"}` or `{"ok": false, "error": "<code>"}`, on
one line, and exits 0. The longest side is `max_side_px`, or less when the PNG would be
over `max_png_bytes`.

| Code | Meaning |
| ---- | ------- |
| `no_such_page` | The page is not in the paper. Pages count from 1 |
| `damaged` | It could not be drawn, or needed more than 512 MB of memory |
| `timeout` | It took longer than `timeout_seconds` |

The drawing runs in a child process, because the library (`pypdfium2`) is native: only
killing it stops a slow page. It writes nothing to disk.

## Linting

There is no formatter or linter for the Python here (Spotless is Java-only). Add
`ruff` (`ruff check` and `ruff format --check`, as a step in
`.github/workflows/sandbox-image.yml`) once the Python under `bridge/` and
`tests/` passes about 200 lines.

## Session folder ownership

`/scratch` is created in the image owned by uid 10001 (`sandbox`). A new named
volume copies that ownership, so the sandbox can write there. The helper
container (same image) runs as the same uid with no capabilities, so it owns
what the sandbox makes and can clear it. `test_image.py` checks the sandbox can
write `/scratch`, and `SbxRuntimeChecks` (see the service README) checks the
helper and the sandbox can read, write and clear each other's files, on Docker
and on Podman.
