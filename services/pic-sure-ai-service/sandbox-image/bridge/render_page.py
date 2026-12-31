"""Draws one page of the PDF on stdin as a PNG. Run by the service, not by a kernel.

  python -I render_page.py <page> <max_side_px> <timeout_seconds> <max_png_bytes>

Prints one JSON object on one line and exits 0, whatever the file holds:

  {"ok": true, "png": "<base64>"}
  {"ok": false, "error": "<code>"}

Codes: no_such_page, damaged, timeout.
The page's longest side is <max_side_px>, or less when its PNG would be over <max_png_bytes>.
Nothing is written to disk.
"""

import base64
import io
import json
import logging
import subprocess
import sys

# The sandbox's memory is shared with the kernels, so a hostile file must not use it all.
MEMORY_LIMIT = 512 * 1024 * 1024
SMALLEST_SIDE = 200  # below this nothing on a page can be read
WORKER = "--worker"


def refuse(code):
    return {"ok": False, "error": code}


def draw(page, side):
    width, height = page.get_size()
    # A sliver of a page still needs one pixel across.
    bitmap = page.render(scale=side / max(width, height))
    image = bitmap.to_pil()
    # Rounding up can make it a pixel longer than asked.
    if max(image.size) > side:
        image = image.resize([max(1, min(length, side)) for length in image.size])
    out = io.BytesIO()
    image.save(out, "PNG", optimize=True)
    return out.getvalue()


def render(data, number, max_side, max_bytes):
    import pypdfium2

    try:
        pdf = pypdfium2.PdfDocument(data)
        if not 1 <= number <= len(pdf):
            return refuse("no_such_page")
        page = pdf[number - 1]
        side = max_side
        png = draw(page, side)
        while len(png) > max_bytes and side > SMALLEST_SIDE:
            side = max(SMALLEST_SIDE, side * 3 // 4)
            png = draw(page, side)
    except Exception:  # MemoryError included
        return refuse("damaged")
    return {"ok": True, "png": base64.b64encode(png).decode("ascii")}


def limit_memory():
    if sys.platform == "linux":  # macOS does not support it
        import resource
        resource.setrlimit(resource.RLIMIT_AS, (MEMORY_LIMIT, MEMORY_LIMIT))


def work():
    logging.disable(logging.CRITICAL)
    number, max_side, _, max_bytes = [int(value) for value in sys.argv[2:6]]
    limit_memory()
    print(json.dumps(render(sys.stdin.buffer.read(), number, max_side, max_bytes)))


def main():
    """Draws in a process of its own: the library is C, so only killing it stops a slow page, and it may crash."""
    arguments = sys.argv[1:5]
    try:
        worker = subprocess.run(
            [sys.executable, "-I", __file__, WORKER, *arguments], input=sys.stdin.buffer.read(),
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=int(arguments[2]),
        )
        answer = json.loads(worker.stdout) if worker.returncode == 0 else refuse("damaged")
    except subprocess.TimeoutExpired:
        answer = refuse("timeout")
    print(json.dumps(answer))


if __name__ == "__main__":
    work() if sys.argv[1] == WORKER else main()
