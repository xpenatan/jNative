package com.github.xpenatan.jnative;

import java.nio.file.Path;
import java.util.Locale;

/** Compilation target for a generated CMake project. */
public enum NativePlatform {
    HOST,
    WEB, MACOS, IOS, IOS_SIMULATOR, ANDROID;

    public static NativePlatform parse(String name) {
        return valueOf(name.toUpperCase(Locale.ROOT).replace('-', '_'));
    }

    public Path outputDirectory(Path project, BuildType type) {
        Path directory = this == HOST ? project : project.resolve(name().toLowerCase(Locale.ROOT).replace('_', '-'));
        if(this == ANDROID) directory = directory.resolve("arm64-v8a");
        return directory.resolve(type.name().toLowerCase(Locale.ROOT));
    }
}
