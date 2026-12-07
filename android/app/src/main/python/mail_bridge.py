"""Android adapter for the on-device mail tools.

The upstream gmail_tool.py / mail163_tool.py are kept byte-for-byte identical.
This module adapts the desktop assumptions to the Android sandbox:

  * Path.home() -> app-private filesDir (passed in from Kotlin)
  * stdout/stderr -> captured strings instead of logcat only
  * SystemExit (used by the scripts on error) -> exit code, no process kill
  * credentials -> written to app-private .workbuddy/*.conf with 0600
"""
import io
import json
import os
import sys
import traceback
from pathlib import Path

def _ensure_home(home: str) -> None:
    """Point Path.home() at the app-private dir BEFORE the scripts are imported.

    Both tool modules compute CONF_PATH at import time, so this must run first.
    POSIX uses HOME; Windows uses USERPROFILE. Set both for cross-platform smoke tests.
    """
    if home:
        os.environ["HOME"] = home
        os.environ["USERPROFILE"] = home


class _Capture:
    """Minimal stdout/stderr replacement that also survives mail163's reconfigure call."""

    def __init__(self):
        self._buf = io.StringIO()

    def write(self, s):
        self._buf.write(str(s))

    def flush(self):
        pass

    def reconfigure(self, *args, **kwargs):
        # mail163_tool.py calls sys.stdout.reconfigure(encoding='utf-8') at import.
        pass

    def getvalue(self):
        return self._buf.getvalue()


def probe() -> str:
    """Verify the stdlib modules the mail tools need, plus SSL handshake module."""
    mods = ["ssl", "socket", "imaplib", "smtplib", "email", "argparse", "json", "base64"]
    result = {}
    for name in mods:
        try:
            __import__(name)
            result[name] = "ok"
        except Exception as exc:
            result[name] = "FAIL: " + str(exc)
    try:
        import ssl
        result["openssl_version"] = ssl.OPENSSL_VERSION
    except Exception as exc:
        result["openssl_version"] = "FAIL: " + str(exc)
    return json.dumps(result, ensure_ascii=False)


def set_credentials(provider: str, email: str, secret: str, home: str) -> str:
    """Write credentials into app-private .workbuddy/*.conf (0700 dir, 0600 file)."""
    _ensure_home(home)
    base = Path.home() / ".workbuddy"
    base.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(str(base), 0o700)
    except Exception:
        pass
    if provider == "gmail":
        conf = base / "gmail.conf"
        data = {"email": email, "app_password": secret}
    elif provider in ("163", "mail163"):
        conf = base / "mail163.conf"
        data = {"email": email, "auth_code": secret}
    else:
        raise ValueError("unknown provider: " + provider)
    with open(conf, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    try:
        os.chmod(str(conf), 0o600)
    except Exception:
        pass
    return "credentials saved for " + provider


def run(provider: str, argv: list, home: str, email: str = "", secret: str = "") -> str:
    """Run a mail tool with CLI-style argv and return captured output.

    provider: "gmail" or "163"
    argv:     e.g. ["inbox", "5"] or ["send", "--to", "x@y.com", "--subject", "s", "--body", "b"]
    email/secret: optional; when supplied, written to the private conf before import.
    """
    _ensure_home(home)
    # Chaquopy passes Kotlin/Java List as a Java ArrayList proxy; normalize to a Python list.
    argv = list(argv)
    if email and secret:
        set_credentials(provider, email, secret, home)

    if provider == "gmail":
        module_name = "gmail_tool"
    elif provider in ("163", "mail163"):
        module_name = "mail163_tool"
        # mail163_tool.py reads these env vars; conf file is the fallback.
        if email:
            os.environ["MAIL163_EMAIL"] = email
        if secret:
            os.environ["MAIL163_AUTH_CODE"] = secret
    else:
        raise ValueError("unknown provider: " + provider)

    old_argv = sys.argv
    old_out, old_err = sys.stdout, sys.stderr
    out, err = _Capture(), _Capture()
    code = 0
    try:
        sys.argv = [module_name] + [str(a) for a in argv]
        sys.stdout, sys.stderr = out, err
        module = __import__(module_name)
        try:
            module.main()
        except SystemExit as exc:
            code = exc.code if isinstance(exc.code, int) else (0 if not exc.code else 1)
    except BaseException:
        err.write(traceback.format_exc())
        code = 1
    finally:
        sys.argv = old_argv
        sys.stdout, sys.stderr = old_out, old_err

    text = out.getvalue()
    error = err.getvalue()
    parts = ["exit=" + str(code)]
    if text.strip():
        parts.append(text.rstrip()[:20000])
    if error.strip():
        parts.append("[stderr]\n" + error.rstrip()[:8000])
    return "\n".join(parts)


def run_code(code: str, home: str, bridge=None) -> str:
    """Run a short arbitrary Python snippet (opt-in, gated by python_enabled in Kotlin).

    `bridge` is the Kotlin PythonWorkspaceBridge proxy passed from LocalTools. When
    present it is exposed to the snippet as a `workspace` global, giving Python SAF-backed
    read/write/glob/list/exists over the working directory (.gpx/.md/.txt included).
    """
    _ensure_home(home)
    old_out, old_err = sys.stdout, sys.stderr
    out, err = _Capture(), _Capture()
    exit_code = 0
    try:
        sys.stdout, sys.stderr = out, err
        # Register the CJK font before any user code imports pyplot, so matplotlib
        # charts drawn via run_python also render Chinese labels correctly.
        try:
            import plot_bridge
            plot_bridge.ensure_cjk_font()
        except Exception:
            pass
        ns = {"__name__": "__main__"}
        if bridge is not None:
            try:
                import workspace_bridge
                ns["workspace"] = workspace_bridge.Workspace(bridge)
            except Exception:
                ns["workspace"] = None
        exec(compile(code, "<run_python>", "exec"), ns)
    except SystemExit as exc:
        exit_code = exc.code if isinstance(exc.code, int) else (0 if not exc.code else 1)
    except BaseException:
        err.write(traceback.format_exc())
        exit_code = 1
    finally:
        sys.stdout, sys.stderr = old_out, old_err
    parts = ["exit=" + str(exit_code)]
    text = out.getvalue().rstrip()
    error = err.getvalue().rstrip()
    if text:
        parts.append(text[:20000])
    if error:
        parts.append("[stderr]\n" + error[:8000])
    # If the snippet drew a matplotlib figure, attach a plot marker so the WebView can
    # render it in the answer bubble. Kept out of stdout to avoid polluting LLM context.
    try:
        if "matplotlib.pyplot" in sys.modules:
            import plot_bridge
            marker = plot_bridge.marker_from_current(bridge=bridge)
            if marker:
                parts.append(marker)
    except Exception:
        pass
    return "\n".join(parts)
