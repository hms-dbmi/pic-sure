import importlib.util
import json
import subprocess
import sys
import time
import zlib
from pathlib import Path

import pypdf
import pytest

from pdf_samples import AES_LOCKED, TWO_COLUMN, TWO_COLUMN_TEXT, lock, make_pdf

SCRIPT = Path(__file__).parent.parent / "bridge" / "parse_pdf.py"


def parse(data, pages=50, chars=100_000, least=5, seconds=30):
    """Runs the script as the service does and returns the one object it printed."""
    result = subprocess.run(
        [sys.executable, "-I", str(SCRIPT), str(pages), str(chars), str(least), str(seconds)],
        input=data, capture_output=True, timeout=60,
    )
    assert result.returncode == 0, result.stderr.decode()
    lines = result.stdout.splitlines()
    assert len(lines) == 1
    return json.loads(lines[0])


@pytest.fixture
def script():
    spec = importlib.util.spec_from_file_location("parse_pdf", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def refused(code):
    return {"ok": False, "error": code}


def test_text_comes_back_by_page_and_column_order_is_kept():
    assert parse(TWO_COLUMN) == {"ok": True, "pages": TWO_COLUMN_TEXT}


@pytest.mark.parametrize("data, code", [
    (b"", "not_pdf"),
    (b"hello", "not_pdf"),
    (TWO_COLUMN[:200], "damaged"),
    (b"%PDF-1.4\n" + b"x" * 300, "damaged"),
    (lock(TWO_COLUMN, user_password="s", algorithm="RC4-128"), "locked"),
    (make_pdf([[]]), "no_text"),
], ids=["empty", "not-pdf", "truncated", "garbage", "password", "no-text"])
def test_each_refusal_has_its_own_code(data, code):
    assert parse(data) == refused(code)


def test_a_pdf_with_only_editing_restrictions_is_read():
    data = lock(TWO_COLUMN, user_password="", owner_password="o", algorithm="RC4-128")
    assert parse(data) == {"ok": True, "pages": TWO_COLUMN_TEXT}


def test_over_a_limit_gives_no_partial_text():
    assert parse(TWO_COLUMN, pages=1) == refused("too_many_pages")
    assert parse(TWO_COLUMN, chars=20) == refused("too_much_text")


def test_the_limits_themselves_are_allowed():
    total = sum(map(len, TWO_COLUMN_TEXT))
    assert parse(TWO_COLUMN, pages=2, chars=total)["ok"] is True
    assert parse(TWO_COLUMN, pages=2, chars=total - 1) == refused("too_much_text")


def test_too_many_pages_is_found_before_any_text_is_read(script, monkeypatch):
    def fail(*_, **__):
        raise AssertionError("text was extracted")
    monkeypatch.setattr(pypdf.PageObject, "extract_text", fail)
    assert script.parse(TWO_COLUMN, 1, 100_000, 5) == refused("too_many_pages")


def test_an_encryption_the_image_cannot_open_is_locked_not_damaged():
    assert parse(AES_LOCKED) == refused("locked")


def test_running_out_of_time_is_timeout(script, monkeypatch):
    monkeypatch.setattr(pypdf.PageObject, "extract_text", lambda *_, **__: time.sleep(10))
    started = time.monotonic()
    assert script.run(TWO_COLUMN, 50, 100_000, 5, 1) == refused("timeout")
    assert time.monotonic() - started < 5


def test_text_is_always_valid_unicode(script, monkeypatch):
    # A broken font map gives half a character, or a whole one in two halves.
    raw = "a\x00b\ud800\tc\ud835\udefd"
    monkeypatch.setattr(pypdf.PageObject, "extract_text", lambda *_, **__: raw)
    result = script.parse(make_pdf([[(72, 700, "x")]]), 50, 100_000, 1)
    assert result == {"ok": True, "pages": ["ab\ufffd\tc\U0001d6fd"]}
    assert json.loads(script.to_line(result)) == result


def test_a_file_that_expands_hugely_is_refused_not_a_crash():
    bomb = zlib.compress(b"\0" * 1_000_000_000, 9)
    plain = make_pdf([[(72, 700, "x")]])
    start = plain.index(b"<< /Length")
    end = plain.index(b"endstream") + len(b"endstream")
    data = (plain[:start] + b"<< /Length %d /Filter /FlateDecode >>\nstream\n" % len(bomb)
            + bomb + b"\nendstream" + plain[end:])
    assert parse(data, seconds=20)["ok"] is False
