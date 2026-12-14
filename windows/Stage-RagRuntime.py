"""Stage a slim, project-local ARM64 Python/QNN runtime for Windows RAG.

Run with a compatible ARM64 Python environment that provides qai_appbuilder,
numpy and tokenizers. The output contains only the QNN AppBuilder binding (no
Genie binding), its QNN HTP runtime files, Python, NumPy and tokenizers.
"""
from __future__ import annotations

import argparse
import importlib.metadata
import json
import os
import pathlib
import shutil
import site
import sys
import sysconfig


def copytree(src: pathlib.Path, dst: pathlib.Path, *, ignore=None) -> None:
    if not src.is_dir():
        raise FileNotFoundError(f"Required runtime directory missing: {src}")
    shutil.copytree(src, dst, dirs_exist_ok=True, ignore=ignore)


def copy_file(src: pathlib.Path, dst: pathlib.Path) -> None:
    if not src.is_file():
        raise FileNotFoundError(f"Required runtime file missing: {src}")
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--target",
        default=str(pathlib.Path(__file__).resolve().parent / "RagRuntime"),
        help="project-local runtime directory (default: windows/RagRuntime)",
    )
    parser.add_argument("--force", action="store_true", help="replace the target directory")
    args = parser.parse_args()

    if os.name != "nt" or sysconfig.get_platform() != "win-arm64":
        raise SystemExit(f"Run this with native Windows ARM64 Python, got {sysconfig.get_platform()}.")
    if sys.version_info[:2] != (3, 13):
        raise SystemExit(f"This staging recipe currently requires ARM64 Python 3.13; got {sys.version}.")

    prefix = pathlib.Path(sys.prefix).resolve()
    base = pathlib.Path(sys.base_prefix).resolve()
    site_packages = next(
        (pathlib.Path(p).resolve() for p in site.getsitepackages() if pathlib.Path(p, "qai_appbuilder").is_dir()),
        None,
    )
    if site_packages is None:
        raise SystemExit("The source Python environment has no qai_appbuilder package.")

    source_qai = site_packages / "qai_appbuilder"
    appbuilder_ext = next(source_qai.glob("appbuilder*.pyd"), None)
    if appbuilder_ext is None:
        raise FileNotFoundError(f"ARM64 AppBuilder native binding missing under {source_qai}")
    if "arm64" not in appbuilder_ext.name.lower():
        raise SystemExit(f"Expected an ARM64 AppBuilder extension, got {appbuilder_ext.name}.")

    target = pathlib.Path(args.target).resolve()
    repo_root = pathlib.Path(__file__).resolve().parents[1]
    if not target.is_relative_to(repo_root):
        raise SystemExit(f"Runtime staging target must stay inside LocalLLMTest: {target}")
    if target.exists():
        if not args.force:
            raise SystemExit(f"Target already exists; pass --force to replace it: {target}")
        shutil.rmtree(target)
    target.mkdir(parents=True)

    # Copy a portable interpreter base, not the source venv. This avoids a
    # pyvenv.cfg reference back to the environment used to stage the runtime.
    for filename in ("python.exe", "python3.dll", "python313.dll", "vcruntime140.dll", "vcruntime140_1.dll"):
        source = base / filename
        if source.exists():
            copy_file(source, target / filename)
    if (base / "LICENSE.txt").exists():
        copy_file(base / "LICENSE.txt", target / "LICENSE.txt")
    for dirname in ("DLLs", "Lib"):
        source = base / dirname
        if dirname == "Lib":
            def ignore_site_packages(directory: str, names: list[str]) -> set[str]:
                if pathlib.Path(directory).resolve() == source.resolve():
                    return {"site-packages"} if "site-packages" in names else set()
                return set()
            copytree(source, target / dirname, ignore=ignore_site_packages)
        else:
            copytree(source, target / dirname)

    target_site = target / "Lib" / "site-packages"
    target_site.mkdir(parents=True, exist_ok=True)

    # Keep the binding's Python QNN wrapper and native QNN API only. In
    # particular, do not ship Genie.dll, geniebuilder, or Genie context files.
    target_qai = target_site / "qai_appbuilder"
    target_qai.mkdir()
    for filename in (appbuilder_ext.name, "libappbuilder.dll", "qnncontext.py", "_stderr_filter.py"):
        source = source_qai / filename
        if source.exists():
            copy_file(source, target_qai / filename)
    copytree(source_qai / "libs", target_qai / "libs")
    (target_qai / "__init__.py").write_text(
        "\"\"\"QNN-only LocalLLMTest facade for the AppBuilder Python binding.\"\"\"\n"
        "from importlib.metadata import PackageNotFoundError, version\n"
        "try:\n    __version__ = version('qai_appbuilder')\n"
        "except PackageNotFoundError:\n    __version__ = 'local-qnn-runtime'\n"
        "from .qnncontext import QNNConfig, QNNContext, Runtime, LogLevel, ProfilingLevel, PerfProfile\n"
        "__all__ = ['QNNConfig', 'QNNContext', 'Runtime', 'LogLevel', 'ProfilingLevel', 'PerfProfile']\n",
        encoding="utf-8",
    )

    # Preserve package metadata so importlib.metadata.version() remains valid.
    qai_metadata = next(site_packages.glob("qai_appbuilder-*.dist-info"), None)
    if qai_metadata:
        copytree(qai_metadata, target_site / qai_metadata.name)

    # These are the only third-party Python packages used by the RAG NPU path.
    for package in ("numpy", "numpy.libs", "tokenizers"):
        source = site_packages / package
        if source.exists():
            copytree(source, target_site / package)
    for pattern in ("numpy-*.dist-info", "tokenizers-*.dist-info"):
        for source in site_packages.glob(pattern):
            copytree(source, target_site / source.name)

    qai_version = importlib.metadata.version("qai_appbuilder")
    manifest = {
        "python": sys.version.split()[0],
        "architecture": sysconfig.get_platform(),
        "qai_appbuilder": qai_version,
        "qnn_libraries": sorted(p.name for p in (target_qai / "libs").iterdir() if p.is_file()),
        "genie_runtime_included": False,
    }
    (target / "rag-runtime.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Staged LocalLLMTest RAG runtime: {target}")
    print(json.dumps(manifest, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
