"""Small PDFs for the tests, built here so no binary files are kept in the repository."""

import base64
import io
import zlib

from pypdf import PdfReader, PdfWriter


def make_pdf(pages):
    """A PDF with one list of ``(x, y, text)`` runs per page, drawn in the order given."""
    objs = [b"<< /Type /Catalog /Pages 2 0 R >>", None,
            b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    kids = []
    for runs in pages:
        s = "\n".join(f"BT /F1 12 Tf {x} {y} Td ({t}) Tj ET" for x, y, t in runs).encode()
        objs.append(b"<< /Length %d >>\nstream\n%s\nendstream" % (len(s), s))
        objs.append(b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents %d 0 R "
                    b"/Resources << /Font << /F1 3 0 R >> >> >>" % len(objs))
        kids.append(len(objs))
    objs[1] = b"<< /Type /Pages /Count %d /Kids [%s] >>" % (
        len(kids), " ".join(f"{k} 0 R" for k in kids).encode())
    out, offsets = b"%PDF-1.4\n", []
    for i, o in enumerate(objs, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n%s\nendobj\n" % (i, o)
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
    return out + b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (
        len(objs) + 1, xref)


def lock(data, **kwargs):
    """The same PDF encrypted; ``kwargs`` go to ``PdfWriter.encrypt``."""
    writer = PdfWriter(clone_from=PdfReader(io.BytesIO(data)))
    writer.encrypt(**kwargs)
    out = io.BytesIO()
    writer.write(out)
    return out.getvalue()


TWO_COLUMN = make_pdf([[(72, 700, "left one"), (72, 680, "left two"),
                        (320, 700, "right one"), (320, 680, "right two")],
                       [(72, 700, "second page")]])
TWO_COLUMN_TEXT = ["left one\nleft two\nright one\nright two", "second page"]

# TWO_COLUMN with AES-256 and only an owner password. Kept as bytes because writing AES needs
# the `cryptography` package, which the image and the test environment do not have.
AES_LOCKED = zlib.decompress(base64.b64decode(
    "eNqtVF1oHFUUrrYWOogPguBDUi/oGhXtzL1zfyGE5mfXljQmJNpaTNT7N93VZDfszpZEpH82tlpq7VtISjEgtY1E8iDV"
    "hwo1WEERq9ZWhbRIS8XYKDTFH0TRO5s0DawPIs4Mw73fnPOdc75z7qQ6WjIPwTWhl7p46fQZD4IAFNQzXn295z862G+B"
    "3yxj2VvY4vkdcostAeQMOr2GBs/mTWKIqhwqdp7fXCjnY4A8vzVnSuAJECaOgFbePUsIwn8kSMIVbUJQiee3WZOTTYUB"
    "RxS4m0IEmECOyMXJx86wBPC8ZactFcpF7VJNGDPu6/wCAnI99flnIT5eEn+DzW+JswAKlBiU4qKVfd7uaHPqnbkrT9Ud"
    "3zG6/YHnV3678sL+zMWH7z6nD9Oas1k5e2rdHTc9+doHN3//xsTth8eGJ2H5weyzV5uz96yNXzjx1e9H1FufNE81taPm"
    "1csOnIWbh3cPNa46tmbHyKGRu2onxsY7Xpn9uufFneUPH6+79vKfu9rGJw++/W7de2uHZyYuTw7W3Pr55enufSsO3jfW"
    "dn/bbd0/71r2256d6zd9dk53r3r/6omZo/jL7NTJAdK66ZsVr86hDaWp1l9TPw6d/7j29fzwyBep2aTQhVIWSiZVkicy"
    "eX5XWcWVbQJCz2+SJVsR0F9ne7faOKflEuHo/9U49t8ax6obR/GSvvV8d77zo/GJfae9T18a3ZurGep4evWFmXv390fk"
    "+E9Hfpl+ZM9fd+q0PnlleXBg9I+9h96snfjh6JnpbXO3LD+17dr2S9W68SURNwLiUgZ0MTYibt0BMBJYUIbcCPmZXG9s"
    "i8DvimXeyKLx/HZQb6iC2iASUa0CaXEkQojchaUOLRRGWaNwaJnCKqI0JIIRFpiAcMKiUEWGQ2w5t8SGVmCtFdcwDHWk"
    "TBTCSAvS4PmPgfrIIBVxabnUUnCLQiiCQGJjtFREGom0DESoA2mYDKLIBBoLjgVRnDIbWOaS5CgwAnHjfJhSRFDp0rHQ"
    "IqwJdlGaM5X+dMVmYdVYjrPprUnv/ZaCbu+3+cSoDfiN6a6N4aJQIVroo3Pty4B5gmRTvLFpT4N6RMMAMsYVN4RApC2m"
    "RnJuUODqCoixOsQY6VAGLiWJpFtoRqjCNlSSUZkI4WgI5BISTLFRhAccc2ShQpDxCGnGNVU2kgIpTLWIuGaSBZa7Dgim"
    "mTA8SCrtsMU+N5XQYEcPIaGMCkKlUM4XOXlohCUO4dLhHCjayAuA8ILFC1BCQgIisIhBN9iVL/kbGMVVGESiCkOEVWHE"
    "7aowVo1Rwasw7s7lIhYXZa7XFitz3pV7zroy/M5CIQZw/qSub3GnuT6ZL1d15CYZKqcVQ4pBoRCO3FAqHjb8GxP3H0jn"
    "dXGwPwb8+ikvxbIYVwSEIWVeKpVuz3h/A72eAfQ="
))
