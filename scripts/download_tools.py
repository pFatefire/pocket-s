#!/usr/bin/env python3
"""Download the minimal host toolchain into .tools (portable JDK + Android SDK)."""

from __future__ import annotations

import json
import os
import sys
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / ".tools"
UA = {"User-Agent": "pocket-s-build/0.1"}


def get(url: str) -> bytes:
    request = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(request, timeout=120) as response:
        return response.read()


def download(url: str, target: Path) -> None:
    if target.exists() and target.stat().st_size > 0:
        print(f"cached {target.name} ({target.stat().st_size} bytes)")
        return
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_suffix(target.suffix + ".part")
    print(f"downloading {url} -> {target}")
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=300) as response, open(partial, "wb") as out:
        while True:
            chunk = response.read(1024 * 1024)
            if not chunk:
                break
            out.write(chunk)
    partial.replace(target)
    print(f"downloaded {target.name} ({target.stat().st_size} bytes)")


def unzip(archive: Path, destination: Path) -> None:
    marker = destination / f".{archive.name}.unpacked"
    if marker.exists():
        print(f"already unpacked {archive.name}")
        return
    destination.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as bundle:
        bundle.extractall(destination)
    marker.write_text("ok", encoding="utf-8")
    print(f"unpacked {archive.name}")


def first_directory(path: Path) -> Path:
    directories = [child for child in path.iterdir() if child.is_dir()]
    if len(directories) != 1:
        raise RuntimeError(f"expected one directory in {path}, found {[p.name for p in directories]}")
    return directories[0]


def main() -> int:
    TOOLS.mkdir(parents=True, exist_ok=True)

    jdk_meta = json.loads(get("https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse"))
    jdk = jdk_meta[0]["binary"]["package"]
    jdk_zip = TOOLS / "downloads" / jdk["name"]
    download(jdk["link"], jdk_zip)
    jdk_home = TOOLS / "jdk-17"
    if not jdk_home.exists():
        unzip(jdk_zip, TOOLS / "_jdk_unpack")
        child = first_directory(TOOLS / "_jdk_unpack")
        child.rename(jdk_home)
        (TOOLS / "_jdk_unpack").rmdir()
        print(f"JDK ready: {jdk_home}")

    sdk_zip_url = "https://dl.google.com/android/repository/commandlinetools-win-13114758_latest.zip"
    sdk_zip = TOOLS / "downloads" / "commandlinetools-win-13114758_latest.zip"
    download(sdk_zip_url, sdk_zip)
    sdk_root = TOOLS / "android-sdk"
    cmdline_root = sdk_root / "cmdline-tools" / "latest"
    if not cmdline_root.exists():
        unzip(sdk_zip, sdk_root / "cmdline-tools" / "_unpack")
        child = first_directory(sdk_root / "cmdline-tools" / "_unpack")
        child.rename(cmdline_root)
        (sdk_root / "cmdline-tools" / "_unpack").rmdir()
        print(f"cmdline-tools ready: {cmdline_root}")

    print(json.dumps({"jdk": str(jdk_home), "sdk": str(sdk_root)}, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
