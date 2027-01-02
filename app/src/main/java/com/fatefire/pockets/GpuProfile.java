package com.fatefire.pockets;

import android.util.Log;

import java.io.File;

final class GpuProfile {
    enum Kind {
        ADRENO_TURNIP,
        MALI_PANVK,
        SYSTEM_VULKAN_SOFTWARE
    }

    final Kind kind;

    private GpuProfile(Kind kind) {
        this.kind = kind;
    }

    static GpuProfile detect() {
        boolean hasKgsl = new File("/dev/kgsl-3d0").exists();
        boolean hasMali = new File("/dev/mali0").exists();
        GpuProfile profile = new GpuProfile(hasKgsl ? Kind.ADRENO_TURNIP
                : (hasMali ? Kind.MALI_PANVK : Kind.SYSTEM_VULKAN_SOFTWARE));
        Log.i(AppConfig.TAG, "GPU path: " + profile.kind
                + (hasKgsl ? " (/dev/kgsl-3d0 present)" : (hasMali ? " (/dev/mali0 present)" : " (no KGSL/Mali device)")));
        return profile;
    }

    boolean isAdreno() {
        return kind == Kind.ADRENO_TURNIP;
    }

    boolean isPanvk() {
        return kind == Kind.MALI_PANVK;
    }
}
