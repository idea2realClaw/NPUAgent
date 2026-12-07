"""Python-side wrapper for the Kotlin PythonWorkspaceBridge.

Injected into `run_python` / `plot` exec namespaces as the global `workspace`.
Every call delegates to the app's SAF DocumentFile tree, so Python can read/write
.gpx / .md / .txt under the working directory even though its own open() is blocked
by Android's media-extension gate on raw /sdcard paths.
"""


class Workspace:
    def __init__(self, java_bridge):
        self._b = java_bridge

    def read(self, path, max_chars=200000):
        """Read a UTF-8 text file relative to the workspace root."""
        return self._b.readText(str(path), int(max_chars))

    def write(self, path, content):
        """Overwrite/create a UTF-8 text file; creates missing parent dirs."""
        return self._b.writeText(str(path), str(content))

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
