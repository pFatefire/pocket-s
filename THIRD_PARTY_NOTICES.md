# Third-party notices

Pocket S is licensed under GPL-3.0; see `LICENSE`. It bundles or downloads
third-party software under its own licenses. This file is a summary, not a
complete license package.

## Components

- **WinNative** (GPL-3.0) — prebuilt native libraries and rootfs/runtime files
  from WinNative v0.8.0-beta. Our changes are in `native/` and `overlay/`.
  The upstream repository and Components release currently return 404;
  corresponding WinNative source is not included yet.
- **DroidDeck** (GPL-3.0) — webhelper preload approach used by
  `native/wnwebhelper`.
- **Winlator CMod** — JNI facade compatibility in
  `WaylandCompositor.java`; provenance and license still need confirmation.
- **Gamescope** — MIT and other permissive licenses of its bundled components.
- **Mesa / Turnip / PanVK kbase / lavapipe** — MIT and other permissive licenses.
- **LLVM libraries and libc++** — Apache-2.0 with LLVM exception.
- **PulseAudio 13, libsndfile, libltdl** — LGPL-2.1-or-later (PulseAudio
  libraries; shipped as binaries from WinNative).
- **Wayland, libffi, libdisplay-info** — MIT.
- **zstd-jni** — BSD-2-Clause. **Apache Commons Compress** — Apache-2.0.
  **XZ for Java** — 0BSD.
- **FEX** — MIT.
- **Arch Linux ARM runtime** — packages under their own licenses; audit pending.
- **Steam and Proton** are downloaded from Valve at runtime and are not bundled.

`third_party/panvk-kbase/` contains license material for the PanVK kbase
component.

## License status

This beta does not yet include complete third-party license texts or
corresponding sources. Those still need to be collected and supplied with the
runtime and binaries in a later release.
