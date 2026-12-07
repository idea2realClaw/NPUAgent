"""matplotlib drawing bridge for NPUAgent (Chaquopy / CPython 3.13).

Exports the current matplotlib figure as a PNG data URI so the WebView can render it
inside the assistant's answer bubble ("画板"). No GUI backend is used: matplotlib is
forced to Agg, which is the only backend available on Android.

Two entry points:
  * draw(code, home, title, animate, fps) -> JSON envelope (used by the `plot` tool)
  * marker_from_current()   -> "__NL_PLOT__data:image/png;base64,..." (used by run_code)

When animate=True, the code must define `ani = matplotlib.animation.FuncAnimation(...)`
(or ArtistAnimation); it is saved with PillowWriter to a private temp file and returned
as a data:image/gif;base64 URI. PillowWriter needs a real path (BytesIO is rejected by
matplotlib 3.8.4), hence the temp-file round trip. The static PNG path is unchanged.
"""
import base64
import datetime
import io
import json
import os
import sys
import traceback
import uuid


# All Python-generated plots live under Python/plot/ in the SAF workspace root
# (/sdcard/NPUAgent/Python/plot). Never write plots to a raw /sdcard path: Android's
# scoped-storage media-extension gate denies Python's own open()/ani.save() there.
PLOT_DIR = "Python/plot"


def _plot_filename(ext: str) -> str:
    """Unique, human-readable filename: Plot_YYYYMMDD_HHMMSS_<rand>.<ext>."""
    stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    return "Plot_%s_%s.%s" % (stamp, uuid.uuid4().hex[:6], ext)


def _persist(bridge, raw: bytes, ext: str) -> str:
    """Save rendered bytes into the SAF workspace under Python/plot/. Return relative path or ''."""
    if bridge is None:
        return ""
    name = _plot_filename(ext)
    rel = PLOT_DIR + "/" + name
    try:
        import workspace_bridge
        ws = workspace_bridge.Workspace(bridge)
        ws.write_bytes(rel, raw)
        return rel
    except Exception:
        return ""


def _ensure_home(home: str) -> None:
    if home:
        os.environ["HOME"] = home
        os.environ["USERPROFILE"] = home


_CJK_FONT_PATH = "/system/fonts/NotoSansCJK-Regular.ttc"


def ensure_cjk_font() -> str:
    """Register Android's Noto CJK font so Chinese titles/labels render as glyphs, not tofu boxes.

    No-op on desktop hosts where the font is absent. Safe to call repeatedly. Must be
    called BEFORE user code imports pyplot, because matplotlib snapshots the default
    font family when pyplot first loads.
    """
    try:
        import matplotlib
        from matplotlib import font_manager
        if not os.path.exists(_CJK_FONT_PATH):
            return ""
        if "matplotlib.pyplot" not in sys.modules:
            matplotlib.use("Agg")
        font_manager.fontManager.addfont(_CJK_FONT_PATH)
        name = font_manager.FontProperties(fname=_CJK_FONT_PATH).get_name()
        matplotlib.rcParams["font.family"] = name
        matplotlib.rcParams["axes.unicode_minus"] = False
        return name
    except Exception:
        return ""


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


def _export_animation(ns: dict, fps: int, dpi: int = 100):
    """Return (gif_bytes, error). Expects an Animation object named `ani` in ns."""
    ani = ns.get("ani")
    if ani is None:
        return None, "animate=true 时请在 code 里定义 ani = FuncAnimation(...)。"
    if not hasattr(ani, "save"):
        return None, "变量 ani 不是 matplotlib Animation 对象。"

    home = os.environ.get("HOME") or "."
    path = os.path.join(home, "_nl_plot_%s.gif" % uuid.uuid4().hex[:8])
    try:
        ani.save(path, writer="pillow", fps=fps, dpi=dpi)
        with open(path, "rb") as f:
            gif = f.read()
        if not gif or gif[:6] not in (b"GIF87a", b"GIF89a"):
            return None, "GIF 编码结果无效。"
        # Reject "fake animations": frames<2 or all frames identical (e.g. update()
        # forgot line.set_data(), so the figure never changes). Let the model retry.
        try:
            from PIL import Image as _Image
            _im = _Image.open(path)
            _n = getattr(_im, "n_frames", 1)
            if _n < 2:
                return None, "动画只有 1 帧：update(frame) 里必须调用 line.set_data(...) 让每帧画面变化，且 frames 要 >1。"
            _first = None; _distinct = 0
            for _i in range(_n):
                _im.seek(_i)
                _sig = _im.convert("RGB").tobytes()
                if _first is None: _first = _sig
                elif _sig != _first: _distinct += 1
            if _distinct == 0:
                return None, "动画所有帧画面相同（没真正动起来）：update(frame) 里必须调用 line.set_data(vr[:,0], vr[:,1]) 更新线条数据。"
        except ImportError:
            pass
        return gif, None
    except Exception:
        return None, traceback.format_exc()[:3000]
    finally:
        try:
            os.remove(path)
        except OSError:
            pass


def marker_from_current(title: str = "", bridge=None) -> str:
    """Append-only marker consumed by the WebView. Empty string when no figure exists."""
    png, count = _export_current()
    if not png:
        return ""
    saved = _persist(bridge, png, "png")
    b64 = base64.b64encode(png).decode("ascii")
    marker = "__NL_PLOT__data:image/png;base64," + b64
    # Keep the marker regex-compatible: filename appended after the data URI on the same line.
    if saved:
        marker += "__NL_FILE__" + saved
    return marker


def draw(code: str, home: str, title: str = "", animate: bool = False, fps: int = 10, bridge=None) -> str:
    """Execute matplotlib code and return a JSON envelope with a PNG or GIF data URI.

    When `bridge` (Kotlin PythonWorkspaceBridge) is supplied, `workspace` is injected
    into the code namespace so plots can read .gpx/.md/.txt from the SAF working dir.
    """
    _ensure_home(home)
    old_out, old_err = sys.stdout, sys.stderr
    out, err = _Capture(), _Capture()
    try:
        import matplotlib
        matplotlib.use("Agg")  # must precede pyplot import
        ensure_cjk_font()      # register Noto Sans CJK so Chinese labels are not tofu boxes
        import matplotlib.pyplot as plt

        def _regular_polygon(n, r=1.0, cx=0.0, cy=0.0, rot=0.0):
            """Return a CLOSED (n+1)x2 vertex array of a regular n-gon (first point repeated at end).

            Use this instead of hand-building vertex arrays: `v = regular_polygon(3, r=1.0)`
            then `line, = ax.plot(v[:,0], v[:,1], 'o-')`. To rotate, build R from the angle
            and use `vr = v @ R.T`, then `line.set_data(vr[:,0], vr[:,1])`.
            """
            import math
            import numpy as np
            n = max(3, int(n))
            ang = [rot + 2.0 * math.pi * i / n for i in range(n)] + [rot]
            # Return a numpy (n+1)x2 array so callers can use v[:,0] / v@R.T directly.
            return np.array([[cx + r * math.cos(a), cy + r * math.sin(a)] for a in ang], dtype=float)

        ns = {"__name__": "__main__", "plt": plt, "regular_polygon": _regular_polygon}
        if bridge is not None:
            try:
                import workspace_bridge
                ns["workspace"] = workspace_bridge.Workspace(bridge)
            except Exception:
                ns["workspace"] = None
        if animate:
            from matplotlib.animation import FuncAnimation, ArtistAnimation
            ns["FuncAnimation"] = FuncAnimation
            ns["ArtistAnimation"] = ArtistAnimation

        sys.stdout, sys.stderr = out, err
        exec(compile(code, "<plot>", "exec"), ns)

        stdout_text = out.getvalue().strip()[:4000]
        if animate:
            fps = int(fps) if fps else 10
            fps = max(1, min(fps, 30))
            gif, error = _export_animation(ns, fps)
            plt.close("all")
            if error:
                return json.dumps({
                    "__nl_plot": True,
                    "ok": False,
                    "error": error,
                    "stdout": stdout_text,
                }, ensure_ascii=False)
            b64 = base64.b64encode(gif).decode("ascii")
            saved = _persist(bridge, gif, "gif")
            return json.dumps({
                "__nl_plot": True,
                "ok": True,
                "image": "data:image/gif;base64," + b64,
                "mime": "image/gif",
                "animated": True,
                "bytes": len(gif),
                "fps": fps,
                "title": title or "matplotlib 动画",
                "filename": saved,
                "stdout": stdout_text,
            }, ensure_ascii=False)

        png, count = _export_current(dpi=120)
        if not png:
            return json.dumps({
                "__nl_plot": True,
                "ok": False,
                "error": "代码没有生成 matplotlib 图形；请在 code 里用 plt.plot()/plt.scatter() 等画图。",
                "stdout": stdout_text,
            }, ensure_ascii=False)
        b64 = base64.b64encode(png).decode("ascii")
        saved = _persist(bridge, png, "png")
        return json.dumps({
            "__nl_plot": True,
            "ok": True,
            "image": "data:image/png;base64," + b64,
            "bytes": len(png),
            "figures": count,
            "title": title or "matplotlib 绘图",
            "filename": saved,
            "stdout": stdout_text,
        }, ensure_ascii=False)
    except BaseException:
        return json.dumps({
            "__nl_plot": True,
            "ok": False,
            "error": traceback.format_exc()[:4000],
        }, ensure_ascii=False)
    finally:
        sys.stdout, sys.stderr = old_out, old_err
