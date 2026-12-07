"""Python-side wrapper for the Kotlin PythonWorkspaceBridge.

Injected into `run_python` / `plot` exec namespaces as the global `workspace`.
Every call delegates to the app's SAF DocumentFile tree, so Python can read/write
.gpx / .md / .txt under the working directory even though its own open() is blocked
by Android's media-extension gate on raw /sdcard paths.

For large files (GPX tracks, logs) prefer read_range() / iter_lines() over read():
the latter pulls the whole file into the model context.
"""
import json as _json


class Workspace:
    def __init__(self, java_bridge):
        self._b = java_bridge

    def read(self, path, max_chars=4000):
        """Read a UTF-8 text file, capped at max_chars (default 4000).

        For big files use read_range()/iter_lines() instead of raising this cap.
        """
        return self._b.readText(str(path), int(max_chars))

    def read_range(self, path, start_line=1, line_count=200, max_chars=8000):
        """Read a bounded line window. Returns dict with text, nextLine, lineCount, truncated.

        nextLine == -1 means EOF. Page forward by setting start_line = previous nextLine.
        Only `line_count` lines / `max_chars` chars are streamed from the file.
        """
        raw = self._b.readRange(str(path), int(start_line), int(line_count), int(max_chars))
        return _json.loads(raw)

    def iter_lines(self, path, line_count=200, max_pages=50):
        """Generator over all lines of a file in bounded pages (won't load the whole file at once)."""
        start = 1
        for _ in range(int(max_pages)):
            page = self.read_range(path, start, line_count)
            if page.get("lineCount", 0) == 0:
                return
            for line in page["text"].split("\n"):
                yield line
            nxt = page.get("nextLine", -1)
            if nxt < 0:
                return
            start = nxt

    def write(self, path, content):
        """Overwrite/create a UTF-8 text file; creates missing parent dirs."""
        return self._b.writeText(str(path), str(content))

    def write_bytes(self, path, data):
        """Write raw bytes to a workspace file. `data` may be bytes or a base64 str."""
        import base64 as _b64
        if isinstance(data, str):
            b64 = data
        else:
            b64 = _b64.b64encode(bytes(data)).decode('ascii')
        return self._b.writeBytes(str(path), b64)

    def glob(self, pattern, cwd=""):
        """Return a list of workspace-relative paths matching a glob pattern."""
        out = self._b.globFiles(str(pattern), str(cwd))
        return out.splitlines() if out else []

    def list(self, path=""):
        """List workspace-relative file paths under a directory."""
        out = self._b.listFiles(str(path))
        return out.splitlines() if out else []

    def exists(self, path):
        return bool(self._b.exists(str(path)))
