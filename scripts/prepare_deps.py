#!/usr/bin/env python3
"""Stage third-party native components from the pinned reference build into the app."""

from __future__ import annotations

import shutil
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / ".artifacts" / "WinNative-v0.8.0-beta-Standard-signed.apk"
TURNIP = ROOT / ".artifacts" / "WN-Turnip-1.16-p_Axxx.zip"
JNI = ROOT / "app" / "src" / "main" / "jniLibs" / "arm64-v8a"
ASSETS = ROOT / "app" / "src" / "main" / "assets"
# These files are owned by the project (overlay/) or deliberately removed.
# Skip the upstream copies so the staged tree never carries stale versions;
# build_apk.py lays the project overlay over the staged assets afterwards.
SKIP_OVERLAY = {
    "usr/local/bin/winnative-session",
    "usr/local/bin/winnative-proton-launch",
    "usr/local/bin/steamlinuxruntime-proton-shim",
    "usr/local/bin/winnative-steam-compat",
    "usr/local/bin/winnative-steam-install",
    "usr/local/lib/libwninput.so",
}

NATIVE_LIBS = [
    "libwnwayland.so",
    "libwayland-server.so",
    "libc++_shared.so",
    "libffi.so",
    "libproot.so",
    "libproot-loader.so",
    "libhook_impl.so",
    "libmain_hook.so",
    "libgsl_alloc_hook.so",
    "libfile_redirect_hook.so",
    "libzstd-jni-1.5.7-9.so",
    "libpulse.so",
    "libpulseaudio.so",
    "libpulsecommon-13.0.so",
    "libpulsecore-13.0.so",
    "libsndfile.so",
    "libltdl.so",
]


def main() -> int:
    if not APK.exists() or not TURNIP.exists():
        raise SystemExit("run scripts/fetch_artifacts.py winnative-apk turnip first")
    JNI.mkdir(parents=True, exist_ok=True)
    ASSETS.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(APK) as apk:
        names = set(apk.namelist())
        for library in NATIVE_LIBS:
            member = f"lib/arm64-v8a/{library}"
            if member not in names:
                raise SystemExit(f"missing {member}")
            (JNI / library).write_bytes(apk.read(member))
            print(f"native {library}")
        overlay_root = ASSETS / "rootfs-overlay"
        if overlay_root.exists():
            shutil.rmtree(overlay_root)
        count = 0
        for member in names:
            prefix = "assets/linuxfs/"
            if not member.startswith(prefix) or member.endswith("/"):
                continue
            relative = member[len(prefix):]
            if relative in SKIP_OVERLAY:
                continue
            target = overlay_root / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(apk.read(member))
            count += 1
        for member, relative in (("assets/wayland/keymap.xkb", "wayland/keymap.xkb"),):
            target = ASSETS / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(apk.read(member))
        print(f"overlay files {count}")
    shutil.copyfile(TURNIP, ASSETS / "wn-turnip.zip")
    print("staged wn-turnip.zip")
    return 0


if __name__ == "__main__":
    sys.exit(main())
