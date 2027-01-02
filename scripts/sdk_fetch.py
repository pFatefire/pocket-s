#!/usr/bin/env python3
"""Fetch selected Android SDK packages by parsing Google's repository manifest."""

from __future__ import annotations

import sys
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SDK = ROOT / ".tools" / "android-sdk"
DOWNLOADS = ROOT / ".tools" / "downloads"
BASE = "https://dl.google.com/android/repository/"
UA = {"User-Agent": "pocket-s-build/0.1"}


def get(url: str) -> bytes:
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=300) as response:
        return response.read()


def find_windows_zip(manifest: ET.Element, package_path: str) -> str:
    for remote in manifest.iter("remotePackage"):
        if remote.get("path") != package_path:
            continue
        for archive in remote.iter("archive"):
            host = archive.findtext("host-os")
            if host not in (None, "windows"):
                continue
            url = archive.findtext("complete/url")
            if url:
                return url
        raise RuntimeError(f"{package_path}: no Windows archive")
    raise RuntimeError(f"{package_path}: package not found in manifest")


def main() -> int:
    wanted = {
        "platform-tools": SDK,
        "build-tools;35.0.0": SDK / "build-tools" / "35.0.0",
        "platforms;android-35": SDK / "platforms" / "android-35",
    }
    if len(sys.argv) > 1:
        wanted = {arg: SDK for arg in sys.argv[1:]}
    manifest = ET.fromstring(get(BASE + "repository2-3.xml"))
    DOWNLOADS.mkdir(parents=True, exist_ok=True)
    for package, target in wanted.items():
        relative = find_windows_zip(manifest, package)
        archive = DOWNLOADS / relative.rsplit("/", 1)[-1]
        if not archive.exists():
            print(f"downloading {relative}")
            archive.write_bytes(get(BASE + relative))
        print(f"unpacking {archive.name} -> {target}")
        target.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(archive) as bundle:
            bundle.extractall(target)
        # Google's Windows zips sometimes add an extra top-level directory.
        if not (target / "aapt2.exe").exists() and not (target / "android.jar").exists():
            directories = [child for child in target.iterdir() if child.is_dir()]
            if len(directories) == 1 and not any(child.is_file() for child in target.iterdir()):
                inner = directories[0]
                for child in inner.iterdir():
                    child.rename(target / child.name)
                inner.rmdir()
    print("SDK packages ready")
    return 0


if __name__ == "__main__":
    sys.exit(main())
