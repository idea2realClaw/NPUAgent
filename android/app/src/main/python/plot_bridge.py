"""matplotlib drawing bridge for NPUAgent (Chaquopy / CPython 3.13).

Exports the current matplotlib figure as a PNG data URI so the WebView can render it
inside the assistant's answer bubble ("画板"). No GUI backend is used: matplotlib is
forced to Agg, which is the only backend available on Android.

Two entry points:
  * draw(code, home, title) -> JSON envelope (used by the `plot` tool)
  * marker_from_current()   -> "__NL_PLOT__data:image/png;base64,..." (used by run_code)
"""
import base64
import io
import json
import os
import sys
import traceback


def _ensure_home(home: str) -> None:
    if home:
        os.environ["HOME"] = home
        os.environ["USERPROFILE"] = home


class _Capture:
    def __init__(self):
        self._buf = io.StringIO()

    def write(self, s):
        self._buf.write(str(s))

    def flush(self):
        pass

    def reconfigure(self, *args, **kwargs):
        pass

    def getvalue(self):
        return self._buf.getvalue()


def _export_current(dpi: int = 120):
    """Return (png_bytes, figure_count) for the last open figure, or (None, 0)."""
    try:
        import matplotlib.pyplot as plt
        nums = plt.get_fignums()
        if not nums:
            return None, 0
        fig = plt.figure(nums[-1])
        buf = io.BytesIO()
        fig.savefig(buf, format="png", dpi=dpi, bbox_inches="tight")
        plt.close("all")
        return buf.getvalue(), len(nums)
    except Exception:
        return None, 0


def marker_from_current(title: str = "") -> str:
    """Append-only marker consumed by the WebView. Empty string when no figure exists."""
    png, count = _export_current()
    if not png:
        return ""
    b64 = base64.b64encode(png).decode("ascii")
    return "__NL_PLOT__data:image/png;base64," + b64


def draw(code: str, home: str, title: str = "") -> str:
    """Execute matplotlib code and return a JSON envelope containing a PNG data URI."""
    _ensure_home(home)
    old_out, old_err = sys.stdout, sys.stderr
    out, err = _Capture(), _Capture()
    try:
        import matplotlib
        matplotlib.use("Agg")  # must precede pyplot import
        import matplotlib.pyplot as plt

        sys.stdout, sys.stderr = out, err
        ns = {"__name__": "__main__", "plt": plt}
        exec(compile(code, "<plot>", "exec"), ns)
        png, count = _export_current(dpi=120)
        if not png:
            return json.dumps({
                "__nl_plot": True,
                "ok": False,
                "error": "代码没有生成 matplotlib 图形；请在 code 里用 plt.plot()/plt.scatter() 等画图。",
                "stdout": out.getvalue().strip()[:4000],
            }, ensure_ascii=False)
        b64 = base64.b64encode(png).decode("ascii")
        return json.dumps({
            "__nl_plot": True,
            "ok": True,
            "image": "data:image/png;base64," + b64,
            "bytes": len(png),
            "figures": count,
            "title": title or "matplotlib 绘图",
            "stdout": out.getvalue().strip()[:4000],
        }, ensure_ascii=False)
    except BaseException:
        return json.dumps({
            "__nl_plot": True,
            "ok": False,
            "error": traceback.format_exc()[:4000],
        }, ensure_ascii=False)
    finally:
        sys.stdout, sys.stderr = old_out, old_err
