#!/usr/bin/env python3
"""Download third-party runtime artifacts used by the first developer build."""

from __future__ import annotations

import hashlib
import time
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ARTIFACTS = ROOT / ".artifacts"
UA = {"User-Agent": "pocket-s-build/0.1"}

ARTIFACTS_BY_NAME = {
    "winnative-apk": (
        "https://github.com/WinNative-Emu/WinNative/releases/download/v0.8.0-beta/WinNative-v0.8.0-beta-Standard-signed.apk",
        "21b23474801f8bc161a72bc0ed27e04d1c052c600589c054cd402ea12b2340c5",
    ),
    "linuxfs": (
        "https://github.com/pFatefire/pocket-s/releases/download/runtime-202609201900/linuxfs.tar.zst",
        "95a8084480af7a7e837ec20ec3edc4b04d5e1394c29aee74dc296a961a0ad1d8",
    ),
    "linuxfs.json": (
        "https://github.com/pFatefire/pocket-s/releases/download/runtime-202609201900/linuxfs.json",
        "369555ae9c9e7eacc645cf092b3145697370574e737d997548b02fc67b153881",
    ),
    "turnip": (
        "https://github.com/nicholasx417/WinNative-Components/releases/download/WinNative-Turnip/WN-Turnip-1.16-p_Axxx.zip",
        "146023e8cb402390d2792087f3af6569d24a95d490105cbf41be1a7dacee8957",
    ),
    "commons-compress": (
        "https://repo1.maven.org/maven2/org/apache/commons/commons-compress/1.21/commons-compress-1.21.jar",
        None,
    ),
    "zstd-jni": (
        "https://repo1.maven.org/maven2/com/github/luben/zstd-jni/1.5.7-9/zstd-jni-1.5.7-9.jar",
        None,
    ),
    "xz": (
        "https://repo1.maven.org/maven2/org/tukaani/xz/1.10/xz-1.10.jar",
        None,
    ),
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(4 * 1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def download(name: str) -> None:
    url, expected = ARTIFACTS_BY_NAME[name]
    targets = {
        "winnative-apk": "WinNative-v0.8.0-beta-Standard-signed.apk",
        "linuxfs": "linuxfs.tar.zst",
        "linuxfs.json": "linuxfs.json",
        "turnip": "WN-Turnip-1.16-p_Axxx.zip",
    }
    target = ARTIFACTS / targets.get(name, "jars/" + Path(url).name)
    if target.exists():
        print(f"cached {target.name} ({target.stat().st_size} bytes)")
    else:
        ARTIFACTS.mkdir(parents=True, exist_ok=True)
        target.parent.mkdir(parents=True, exist_ok=True)
        partial = target.with_suffix(target.suffix + ".part")
        print(f"downloading {url}")
        last_error: Exception | None = None
        for attempt in range(1, 8):
            try:
                have = partial.stat().st_size if partial.exists() else 0
                headers = dict(UA)
                if have:
                    headers["Range"] = f"bytes={have}-"
                request = urllib.request.Request(url, headers=headers)
                with urllib.request.urlopen(request, timeout=120) as response, partial.open("ab" if have and response.status == 206 else "wb") as out:
                    while True:
                        chunk = response.read(256 * 1024)
                        if not chunk:
                            break
                        out.write(chunk)
                partial.replace(target)
                last_error = None
                break
            except Exception as error:
                last_error = error
                print(f"attempt {attempt} failed: {error}; retrying")
                time.sleep(min(10, attempt * 2))
        if last_error is not None:
            raise last_error
        print(f"downloaded {target.name} ({target.stat().st_size} bytes)")
    if expected is None:
        digest_text = urllib.request.urlopen(urllib.request.Request(url + ".sha256", headers=UA), timeout=30).read().decode().split()[0].strip()
        expected = digest_text
    actual = sha256(target)
    if actual != expected:
        raise RuntimeError(f"{target.name}: sha256 {actual} does not match {expected}")
    print(f"sha256 ok: {target.name}")


def main() -> int:
    names = sys.argv[1:] or ["winnative-apk"]
    for name in names:
        download(name)
    return 0


if __name__ == "__main__":
    sys.exit(main())
