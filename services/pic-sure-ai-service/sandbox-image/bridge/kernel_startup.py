"""Runs once inside every kernel before any model code.

Only PNG, JSON tables and plain text may leave the sandbox. This file makes
DataFrames and matplotlib figures produce exactly those, so nothing depends on
the HTML or SVG renderers. Titles and axis labels are read from the figure
object, never from the pixels.
"""

import base64
import io
import json

TABLE_MIME = "application/vnd.picsure.table+json"
FIGURE_META_MIME = "application/vnd.picsure.figure+json"
MAX_TABLE_ROWS = 10_000


def _table_bundle(frame):
    import pandas as pd

    if isinstance(frame, pd.Series):
        frame = frame.to_frame()
    total = len(frame)
    head = frame.head(MAX_TABLE_ROWS)
    if isinstance(head.index, pd.RangeIndex):
        head = head.copy()
    else:  # after the cut, so a huge filtered frame is not copied whole
        head = head.reset_index()
    head.columns = [
        " / ".join(map(str, c)) if isinstance(c, tuple) else str(c) for c in head.columns
    ]
    split = json.loads(head.to_json(orient="split", date_format="iso", index=False))
    body = {
        "columns": [
            {"name": name, "dtype": str(dtype)} for name, dtype in zip(head.columns, head.dtypes)
        ],
        "rows": split["data"],
        "totalRows": total,
        "truncated": total > MAX_TABLE_ROWS,
    }
    return {TABLE_MIME: body}


def _text(value):
    return None if value is None else str(value.get_text())


def _figure_bundle(figure):
    buffer = io.BytesIO()
    figure.savefig(buffer, format="png", dpi=100, bbox_inches="tight")
    suptitle = getattr(figure, "_suptitle", None)
    meta = {
        "title": _text(suptitle),
        "axes": [
            {
                "title": ax.get_title() or ax.get_title("left") or ax.get_title("right") or None,
                "xlabel": ax.get_xlabel() or None,
                "ylabel": ax.get_ylabel() or None,
            }
            for ax in figure.axes
        ],
    }
    return {
        "image/png": base64.b64encode(buffer.getvalue()).decode("ascii"),
        FIGURE_META_MIME: meta,
    }


def _install():
    ip = get_ipython()  # noqa: F821 (provided by IPython)
    ip.run_line_magic("matplotlib", "inline")
    formatter = ip.display_formatter.mimebundle_formatter
    for module, name in (("pandas.core.frame", "DataFrame"), ("pandas.core.series", "Series")):
        formatter.for_type_by_name(
            module, name, lambda obj, include=None, exclude=None: _table_bundle(obj)
        )
    formatter.for_type_by_name(
        "matplotlib.figure",
        "Figure",
        lambda obj, include=None, exclude=None: _figure_bundle(obj),
    )


_install()
del _install
