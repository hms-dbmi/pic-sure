import base64
import io
import json
import subprocess
import sys
import time
from pathlib import Path

import numpy as np
import pytest
from PIL import Image

from pdf_samples import TWO_COLUMN, lock, make_pdf

SCRIPT = Path(__file__).parent.parent / "bridge" / "render_page.py"


def render(data, page=1, side=1568, seconds=30, size=2_000_000):
    """Runs the script as the service does and returns the one object it printed."""
    result = subprocess.run(
        [sys.executable, "-I", str(SCRIPT), str(page), str(side), str(seconds), str(size)],
        input=data, capture_output=True, timeout=60,
    )
    assert result.returncode == 0, result.stderr.decode()
    lines = result.stdout.splitlines()
    assert len(lines) == 1
    return json.loads(lines[0])


def image(answer):
    assert answer["ok"] is True, answer
    return Image.open(io.BytesIO(base64.b64decode(answer["png"], validate=True)))


def refused(code):
    return {"ok": False, "error": code}


def with_page_size(data, width, height):
    # Same length, so the cross-reference table still holds.
    box = b"[0 0 %d %d]" % (width, height)
    return data.replace(b"[0 0 612 792]", box.ljust(len(b"[0 0 612 792]")))


def noisy_pdf(side=1500):
    """A page that is one photograph-like image, which PNG hardly compresses."""
    pixels = np.random.default_rng(1).integers(0, 256, (side, side, 3), dtype=np.uint8)
    out = io.BytesIO()
    Image.fromarray(pixels).save(out, "PDF", quality=95)
    return out.getvalue()


def test_a_page_becomes_a_png_whose_longest_side_is_the_limit():
    page = image(render(TWO_COLUMN, side=800))
    assert page.format == "PNG"
    assert max(page.size) == 800
    assert page.convert("L").getextrema()[0] < 128, "the text was drawn"


def test_the_page_asked_for_is_the_one_drawn():
    assert render(TWO_COLUMN, page=1) != render(TWO_COLUMN, page=2)


@pytest.mark.parametrize("page", [0, -1, 3])
def test_a_page_outside_the_paper_is_refused(page):
    assert render(TWO_COLUMN, page=page) == refused("no_such_page")


@pytest.mark.parametrize("width, height", [(10000, 800), (9999, 1)], ids=["wide", "sliver"])
def test_an_odd_page_size_is_scaled_not_refused(width, height):
    page = image(render(with_page_size(TWO_COLUMN, width, height), side=1000))
    assert page.size[0] == 1000
    assert page.size[1] >= 1


@pytest.mark.parametrize("data", [b"", b"hello", TWO_COLUMN[:200], b"%PDF-1.4\n" + b"x" * 300])
def test_a_file_that_cannot_be_opened_is_damaged(data):
    assert render(data) == refused("damaged")


def test_a_pdf_with_only_editing_restrictions_is_drawn():
    data = lock(TWO_COLUMN, user_password="", owner_password="o", algorithm="RC4-128")
    assert image(render(data, side=500))


def test_a_page_over_the_size_limit_is_drawn_smaller():
    data = noisy_pdf()
    assert max(image(render(data, side=1000, size=20_000_000)).size) == 1000

    answer = render(data, side=1000, size=1_000_000)

    assert max(image(answer).size) < 1000
    assert len(base64.b64decode(answer["png"])) <= 1_000_000


def test_running_out_of_time_is_timeout_even_inside_the_renderer():
    # Many overlapping transparent shapes: one long call into the library, which a signal cannot interrupt.
    shapes = "/G gs " + "0 0 600 780 re f " * 400_000
    plain = make_pdf([[]])
    start, end = plain.index(b"<< /Length"), plain.index(b"endstream") + len(b"endstream")
    data = plain[:start] + b"<< /Length %d >>\nstream\n%s\nendstream" % (len(shapes), shapes.encode()) + plain[end:]
    data = data.replace(b"/Resources << ", b"/Resources << /ExtGState << /G << /ca 0.01 >> >> ")
    started = time.monotonic()
    assert render(data, seconds=1) == refused("timeout")
    assert time.monotonic() - started < 10
