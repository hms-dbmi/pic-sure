"""Turns the PDF on stdin into text by page. Run by the service, not by a kernel.

  python -I parse_pdf.py <max_pages> <max_chars> <min_chars> <timeout_seconds>

Prints one JSON object on one line and exits 0, whatever the file holds:

  {"ok": true, "pages": ["text of page 1", ...]}
  {"ok": false, "error": "<code>"}

Codes: not_pdf, damaged, locked, no_text, too_many_pages, too_much_text, timeout.
A PDF over a limit is refused, never cut. Nothing is written to disk.
"""

import io
import json
import logging
import signal
import sys
import unicodedata

import pypdf

HEADER_WINDOW = 1024  # readers accept a PDF whose header is anywhere in here
# The sandbox's memory is shared with the kernels, so a hostile file must not use it all.
MEMORY_LIMIT = 512 * 1024 * 1024


class OutOfTime(BaseException):
    """Not an Exception, so nothing in pypdf that catches those can swallow it."""


def refuse(code):
    return {"ok": False, "error": code}


def clean(text):
    """Valid Unicode, without control characters except the newlines and tabs that carry layout."""
    # A broken font map can give half a character, which the caller could not write as UTF-8.
    text = text.encode("utf-16-le", "surrogatepass").decode("utf-16-le", "replace")
    return "".join(c for c in text if c in "\n\t" or unicodedata.category(c) != "Cc")


def open_pdf(data):
    """The reader, or None when the text cannot be read without a password."""
    try:
        reader = pypdf.PdfReader(io.BytesIO(data))
        # Many papers only restrict editing: those open with an empty password.
        if reader.is_encrypted and not reader.decrypt(""):
            return None
        return reader
    except (pypdf.errors.FileNotDecryptedError, pypdf.errors.DependencyError):
        # DependencyError: AES needs a library the image does not have.
        return None


def parse(data, max_pages, max_chars, min_chars):
    if b"%PDF-" not in data[:HEADER_WINDOW]:
        return refuse("not_pdf")
    try:
        reader = open_pdf(data)
        if reader is None:
            return refuse("locked")
        if len(reader.pages) > max_pages:
            return refuse("too_many_pages")
        pages, total = [], 0
        for page in reader.pages:
            # The default mode: "layout" drops rotated text.
            text = clean(page.extract_text())
            total += len(text)
            if total > max_chars:
                return refuse("too_much_text")
            pages.append(text)
    except Exception:  # MemoryError and RecursionError included
        return refuse("damaged")
    if sum(len("".join(text.split())) for text in pages) < min_chars:
        return refuse("no_text")
    return {"ok": True, "pages": pages}


def run(data, max_pages, max_chars, min_chars, timeout_seconds):
    """``parse`` with a time limit."""
    def stop(*_):
        raise OutOfTime

    signal.signal(signal.SIGALRM, stop)
    signal.alarm(timeout_seconds)
    try:
        return parse(data, max_pages, max_chars, min_chars)
    except OutOfTime:
        return refuse("timeout")
    finally:
        signal.alarm(0)


def to_line(result):
    return json.dumps(result)  # ASCII escapes, so any character is safe to print


def limit_memory():
    if sys.platform == "linux":  # macOS does not support it
        import resource
        resource.setrlimit(resource.RLIMIT_AS, (MEMORY_LIMIT, MEMORY_LIMIT))


def main():
    logging.disable(logging.CRITICAL)
    limits = [int(value) for value in sys.argv[1:5]]
    limit_memory()
    print(to_line(run(sys.stdin.buffer.read(), *limits)))


if __name__ == "__main__":
    main()
