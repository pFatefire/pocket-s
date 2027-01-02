#!/usr/bin/env python3
"""Build and sign a Pocket S APK without Gradle."""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JDK_BIN = ROOT / ".tools" / "jdk-17" / "bin"
SDK = ROOT / ".tools" / "android-sdk"
BUILD_TOOLS = SDK / "build-tools" / "35.0.0"
ANDROID_JAR = SDK / "platforms" / "android-35" / "android.jar"
AAPT2 = BUILD_TOOLS / "aapt2.exe"
ZIPALIGN = BUILD_TOOLS / "zipalign.exe"
D8_JAR = BUILD_TOOLS / "lib" / "d8.jar"
APKSIGNER_JAR = BUILD_TOOLS / "lib" / "apksigner.jar"
JARS = [
    ROOT / ".artifacts" / "jars" / "commons-compress-1.21.jar",
    ROOT / ".artifacts" / "jars" / "zstd-jni-1.5.7-9.jar",
    ROOT / ".artifacts" / "jars" / "xz-1.10.jar",
]
MAIN = ROOT / "app" / "src" / "main"
PROJECT_OVERLAY = ROOT / "overlay"
JNI = MAIN / "jniLibs" / "arm64-v8a"
REQUIRED_JNI = [
    "libc++_shared.so",
    "libffi.so",
    "libfile_redirect_hook.so",
    "libgsl_alloc_hook.so",
    "libhook_impl.so",
    "libltdl.so",
    "libmain_hook.so",
    "libproot-loader.so",
    "libproot.so",
    "libpulse.so",
    "libpulseaudio.so",
    "libpulsecommon-13.0.so",
    "libpulsecore-13.0.so",
    "libsndfile.so",
    "libwayland-server.so",
    "libwnfence.so",
    "libwnwayland.so",
    "libwnworker.so",
    "libzstd-jni-1.5.7-9.so",
]
DIST = ROOT / "dist"
KEYSTORE = ROOT / ".deps" / "debug.keystore"
NDK = ROOT / ".tools" / "android-ndk-r27d"
WNFENCE_SOURCE = ROOT / "native" / "wnfence" / "src" / "wnfence.c"
WNFENCE = JNI / "libwnfence.so"
WNWORKER_SOURCE = ROOT / "native" / "wnworker" / "src" / "wnworker.c"
WNWORKER = JNI / "libwnworker.so"


def run(command: list[str], **kwargs) -> None:
    print("+", " ".join(str(part) for part in command))
    subprocess.run(command, check=True, **kwargs)


def app_version() -> tuple[str, int]:
    source = (MAIN / "java" / "com" / "fatefire" / "pockets" / "AppConfig.java").read_text(encoding="utf-8")
    name = re.search(r'\bVERSION\s*=\s*"([^"]+)"', source)
    code = re.search(r"\bVERSION_CODE\s*=\s*(\d+)", source)
    if not name or not code:
        raise SystemExit("AppConfig.VERSION / VERSION_CODE not found")
    return name.group(1), int(code.group(1))


def build_wnfence() -> None:
    """Build the tiny JNI store-fence helper when its source is newer."""
    if not WNFENCE_SOURCE.is_file():
        return
    if WNFENCE.is_file() and WNFENCE.stat().st_mtime >= WNFENCE_SOURCE.stat().st_mtime:
        return
    if sys.platform.startswith("win"):
        prebuilt = "windows-x86_64"
        clang = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin" / "clang.exe"
    elif sys.platform == "darwin":
        prebuilt = "darwin-x86_64"
        clang = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin" / "clang"
    else:
        prebuilt = "linux-x86_64"
        clang = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin" / "clang"
    sysroot = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "sysroot"
    if not clang.is_file():
        raise SystemExit(f"NDK clang not found: {clang}")
    WNFENCE.parent.mkdir(parents=True, exist_ok=True)
    temp = ROOT / ".tmp"
    temp.mkdir(exist_ok=True)
    env = dict(os.environ)
    env["TMP"] = str(temp)
    env["TEMP"] = str(temp)
    run([
        str(clang), "--target=aarch64-linux-android28", f"--sysroot={sysroot}",
        "-I", str(sysroot / "usr" / "include"),
        "-shared", "-fPIC", "-O2", "-Wl,-z,max-page-size=16384",
        "-o", str(WNFENCE), str(WNFENCE_SOURCE),
    ], env=env)
    print(f"built {WNFENCE.name}")


def build_wnworker() -> None:
    """Build the clean-room worker exec helper when its source is newer."""
    if not WNWORKER_SOURCE.is_file():
        return
    if WNWORKER.is_file() and WNWORKER.stat().st_mtime >= WNWORKER_SOURCE.stat().st_mtime:
        return
    if sys.platform.startswith("win"):
        prebuilt = "windows-x86_64"
        clang = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin" / "clang.exe"
    elif sys.platform == "darwin":
        prebuilt = "darwin-x86_64"
        clang = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin" / "clang"
    else:
        prebuilt = "linux-x86_64"
        clang = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin" / "clang"
    sysroot = NDK / "toolchains" / "llvm" / "prebuilt" / prebuilt / "sysroot"
    if not clang.is_file():
        raise SystemExit(f"NDK clang not found: {clang}")
    WNWORKER.parent.mkdir(parents=True, exist_ok=True)
    temp = ROOT / ".tmp"
    temp.mkdir(exist_ok=True)
    env = dict(os.environ)
    env["TMP"] = str(temp)
    env["TEMP"] = str(temp)
    run([
        str(clang), "--target=aarch64-linux-android28", f"--sysroot={sysroot}",
        "-I", str(sysroot / "usr" / "include"),
        "-shared", "-fPIC", "-O2", "-Wl,-z,max-page-size=16384",
        "-llog",
        "-o", str(WNWORKER), str(WNWORKER_SOURCE),
    ], env=env)
    print(f"built {WNWORKER.name}")


def build(name: str) -> Path:
    if name not in ("dev", "release"):
        raise SystemExit(f"unknown variant: {name}")
    variant = name
    build = ROOT / "app" / "build" / name
    if build.exists():
        shutil.rmtree(build)
    for directory in ("generated", "classes", "dex", "res"):
        (build / directory).mkdir(parents=True, exist_ok=True)
    assets = build / "assets"
    shutil.copytree(MAIN / "assets", assets)
    if PROJECT_OVERLAY.is_dir():
        shutil.copytree(PROJECT_OVERLAY, assets / "rootfs-overlay", dirs_exist_ok=True)
    else:
        raise SystemExit("missing overlay/ directory")
    soft_overlay = ROOT / "app" / "src" / "soft-assets" / "rootfs-overlay"
    if not soft_overlay.is_dir():
        raise SystemExit("run scripts/stage_soft_overlay.py before building")
    shutil.copytree(soft_overlay, assets / "soft-overlay")
    for required in (
        assets / "soft-overlay" / "usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json",
        assets / "soft-overlay" / "usr/share/vulkan/icd.d/lvp_icd.json",
        assets / "rootfs-overlay" / "usr/lib/libvulkan_freedreno.so",
        assets / "rootfs-overlay" / "usr/local/bin/gamescope",
        assets / "rootfs-overlay" / "usr/local/bin/winnative-session",
        assets / "rootfs-overlay" / "usr/local/bin/winnative-steam-install",
        assets / "rootfs-overlay" / "usr/local/lib/libwnsession.so",
        assets / "rootfs-overlay" / "usr/local/lib/libwnwebhelper.so",
        assets / "rootfs-overlay" / "usr/local/lib/libwninput.so",
        assets / "wayland" / "keymap.xkb",
        assets / "wn-turnip.zip",
        assets / "pulseaudio" / "pactl",
        assets / "session" / "pockets-soft-session",
    ):
        if not required.is_file():
            raise SystemExit(f"missing required asset: {required.relative_to(assets)}")
    missing_jni = [name for name in REQUIRED_JNI if not (JNI / name).is_file()]
    if missing_jni:
        raise SystemExit("missing JNI libraries (run scripts/prepare_deps.py): "
                         + ", ".join(missing_jni))

    version_name, version_code = app_version()
    full_version = version_name if variant == "release" else f"{version_name}-{variant}"

    run([str(AAPT2), "compile", "--dir", str(MAIN / "res"), "-o", str(build / "res" / "resources.zip")])
    link = [
        str(AAPT2), "link",
        "-o", str(build / "base.apk"),
        "-I", str(ANDROID_JAR),
        "--manifest", str(MAIN / "AndroidManifest.xml"),
        "--java", str(build / "generated"),
        "--min-sdk-version", "28",
        "--target-sdk-version", "28",
        "--version-code", str(version_code),
        "--version-name", full_version,
        "-A", str(assets),
        "--auto-add-overlay",
        str(build / "res" / "resources.zip"),
    ]
    if variant == "dev":
        link.insert(2, "--debug-mode")
    run(link)

    sources = sorted((MAIN / "java").rglob("*.java"))
    sources += sorted((ROOT / "app" / "src" / variant / "java").rglob("*.java"))
    sources += sorted((build / "generated").rglob("*.java"))
    classpath = ";".join([str(ANDROID_JAR), *[str(jar) for jar in JARS]])
    run([
        str(JDK_BIN / "javac.exe"),
        "-encoding", "UTF-8",
        "-source", "8", "-target", "8",
        "-Xlint:-options",
        "-classpath", classpath,
        "-d", str(build / "classes"),
        *[str(source) for source in sources],
    ])
    run([str(JDK_BIN / "jar.exe"), "cf", str(build / "classes.jar"), "-C", str(build / "classes"), "."])

    run([
        str(JDK_BIN / "java.exe"),
        "-cp", str(D8_JAR),
        "com.android.tools.r8.D8",
        "--release",
        "--min-api", "28",
        "--lib", str(ANDROID_JAR),
        "--output", str(build / "dex"),
        str(build / "classes.jar"),
        *[str(jar) for jar in JARS],
    ])
    dex_files = sorted((build / "dex").glob("classes*.dex"))
    if not dex_files:
        raise SystemExit("D8 produced no dex")

    unsigned = build / "unsigned.apk"
    with zipfile.ZipFile(build / "base.apk") as base, zipfile.ZipFile(unsigned, "w") as apk:
        for info in base.infolist():
            apk.writestr(info, base.read(info.filename))
        for dex in dex_files:
            apk.write(dex, dex.name, compress_type=zipfile.ZIP_DEFLATED)
        for library in sorted(JNI.glob("*.so")):
            apk.write(library, f"lib/arm64-v8a/{library.name}", compress_type=zipfile.ZIP_DEFLATED)

    aligned = build / "aligned.apk"
    run([str(ZIPALIGN), "-p", "-f", "4", str(unsigned), str(aligned)])

    DIST.mkdir(parents=True, exist_ok=True)
    if not KEYSTORE.exists():
        KEYSTORE.parent.mkdir(parents=True, exist_ok=True)
        run([
            str(JDK_BIN / "keytool.exe"), "-genkeypair", "-v",
            "-keystore", str(KEYSTORE),
            "-storepass", "android", "-alias", "androiddebugkey", "-keypass", "android",
            "-dname", "CN=Pocket S Dev,O=Local,C=US",
            "-keyalg", "RSA", "-validity", "10000",
        ])
    output_name = f"pocket-s-{version_name}.apk" if variant == "release" else f"pocket-s-{name}.apk"
    output = DIST / output_name
    run([
        str(JDK_BIN / "java.exe"), "-jar", str(APKSIGNER_JAR), "sign",
        "--ks", str(KEYSTORE),
        "--ks-pass", "pass:android",
        "--key-pass", "pass:android",
        "--out", str(output),
        str(aligned),
    ])
    run([
        str(JDK_BIN / "java.exe"), "-jar", str(APKSIGNER_JAR), "verify", "--verbose",
        str(output),
    ], stdout=subprocess.PIPE)
    with zipfile.ZipFile(output) as apk:
        print(f"APK: {output} ({output.stat().st_size} bytes, {len(apk.infolist())} entries)")
    return output


def main() -> int:
    build_wnfence()
    build_wnworker()
    variants = sys.argv[1:] or ["release"]
    for variant in variants:
        build(variant)
    return 0


if __name__ == "__main__":
    sys.exit(main())
