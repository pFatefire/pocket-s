#!/usr/bin/env python3
"""Stage the Mesa PanVK/lavapipe overlay included in the unified APK."""

from __future__ import annotations

import hashlib
import io
import json
import lzma
import shutil
import sys
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ARTIFACTS = ROOT / ".artifacts"
DEST = ROOT / "app" / "src" / "soft-assets" / "rootfs-overlay"

PACKAGES = {
    "vulkan-swrast-26.3.3-1-aarch64.pkg.tar.xz": "616ac91793c50b1f4e5118f74cf5c274a07d8c8c2f963becedb789dcb4860306",
    "llvm-libs-23.1.7-4-aarch64.pkg.tar.xz": "a7ee7fedaa88ace7003b498ef52d2064792c7217834b9f71c6b54175a7b277e5",
    "libdisplay-info-0.4.0-1-aarch64.pkg.tar.xz": "bd12e9a36ccab652e92a1d9b3f0a98e65e4805c68dd85916be95178f1c8a3e28",
}

PANVK_DEB = ARTIFACTS / "panvk-vulkan-debian13-arm64.deb"
PANVK_DEB_SHA256 = "00a4e6a44d84250d740c5c68e30084b330033fe8f0e6ab1f81f574a22a321b1a"
LIBDISPLAY_INFO_DEB = ARTIFACTS / "libdisplay-info2_0.2.0-2_arm64.deb"
LIBDISPLAY_INFO_DEB_SHA256 = "9719d01a5eaef520f41ee576af111c8f4c59246a8861178504d066b86d2ba7c9"

EXTRACT = {
    "vulkan-swrast-26.3.3-1-aarch64.pkg.tar.xz": {
        "usr/lib/libvulkan_lvp.so": "usr/lib/libvulkan_lvp.so",
    },
    "llvm-libs-23.1.7-4-aarch64.pkg.tar.xz": {
        "usr/lib/libLLVM.so.23.1": "usr/lib/libLLVM.so.23.1",
    },
    "libdisplay-info-0.4.0-1-aarch64.pkg.tar.xz": {
        "usr/lib/libdisplay-info.so.0.4.0": "usr/lib/libdisplay-info.so.4",
    },
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(4 * 1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def read_deb_member(path: Path, prefix: str) -> bytes:
    """Return one member (e.g. data.tar.xz) from a Debian ar archive."""
    with path.open("rb") as stream:
        if stream.read(8) != b"!<arch>\n":
            raise SystemExit(f"not an ar archive: {path}")
        while True:
            header = stream.read(60)
            if not header:
                break
            if len(header) < 60:
                raise SystemExit(f"truncated ar header in {path}")
            name = header[:16].decode("ascii", "replace").strip()
            if name.endswith("/"):
                name = name[:-1]
            size = int(header[48:58].decode("ascii").strip() or "0")
            payload = stream.read(size)
            if size % 2:
                stream.read(1)
            if name.startswith(prefix):
                return payload
    raise SystemExit(f"missing {prefix} in {path}")


def extract_deb_file(deb_path: Path, member_path: str, target: Path) -> None:
    payload = read_deb_member(deb_path, "data.tar")
    with tarfile.open(fileobj=io.BytesIO(payload), mode="r:*") as bundle:
        member = None
        for candidate in ("./" + member_path, member_path):
            try:
                member = bundle.getmember(candidate)
                break
            except KeyError:
                continue
        if member is None:
            raise SystemExit(f"missing {member_path} in {deb_path}")
        source = bundle.extractfile(member)
        if source is None:
            raise SystemExit(f"missing {member_path} data in {deb_path}")
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("wb") as output:
            shutil.copyfileobj(source, output)


def stage_panvk() -> None:
    """PanVK on Arm's vendor mali_kbase (/dev/mali0), no kernel patch needed."""
    for deb, expected in ((PANVK_DEB, PANVK_DEB_SHA256), (LIBDISPLAY_INFO_DEB, LIBDISPLAY_INFO_DEB_SHA256)):
        if not deb.is_file():
            raise SystemExit(f"missing artifact: {deb}")
        actual = sha256(deb)
        if actual != expected:
            raise SystemExit(f"sha256 mismatch for {deb.name}: {actual}")
    files = {
        "usr/lib/aarch64-linux-gnu/libvulkan_panfrost_kbase.so":
            "usr/lib/aarch64-linux-gnu/libvulkan_panfrost_kbase.so",
        "usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json":
            "usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json",
    }
    for member, relative in files.items():
        target = DEST / relative
        extract_deb_file(PANVK_DEB, member, target)
        print(f"{relative}: {target.stat().st_size} bytes")
    target = DEST / "usr/lib/libdisplay-info.so.2"
    extract_deb_file(LIBDISPLAY_INFO_DEB, "usr/lib/aarch64-linux-gnu/libdisplay-info.so.0.2.0", target)
    print(f"usr/lib/libdisplay-info.so.2: {target.stat().st_size} bytes")


def main() -> int:
    if DEST.exists():
        shutil.rmtree(DEST)
    for package, expected in PACKAGES.items():
        archive = ARTIFACTS / package
        if not archive.is_file():
            raise SystemExit(f"missing artifact: {archive}")
        if expected is not None:
            actual = sha256(archive)
            if actual != expected:
                raise SystemExit(f"sha256 mismatch for {package}: {actual}")
        with tarfile.open(archive) as bundle:
            for member_name, relative in EXTRACT[package].items():
                member = bundle.getmember(member_name)
                target = DEST / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                source = bundle.extractfile(member)
                if source is None:
                    raise SystemExit(f"missing member {member_name} in {package}")
                with target.open("wb") as output:
                    shutil.copyfileobj(source, output)
                print(f"{relative}: {target.stat().st_size} bytes")
                xz = target.with_name(target.name + ".xz")
                with target.open("rb") as source, lzma.open(xz, "wb", preset=6) as output:
                    while chunk := source.read(4 * 1024 * 1024):
                        output.write(chunk)
                target.unlink()
                print(f"{relative}.xz: {xz.stat().st_size} bytes")
    icd = {
        "file_format_version": "1.0.0",
        "ICD": {
            "api_version": "1.4.0",
            "library_path": "/usr/lib/libvulkan_lvp.so",
        },
    }
    icd_path = DEST / "usr/share/vulkan/icd.d/lvp_icd.json"
    icd_path.parent.mkdir(parents=True, exist_ok=True)
    icd_path.write_text(json.dumps(icd, indent=4) + "\n", encoding="utf-8")
    stage_panvk()
    print("staged soft overlay")
    return 0


if __name__ == "__main__":
    sys.exit(main())
