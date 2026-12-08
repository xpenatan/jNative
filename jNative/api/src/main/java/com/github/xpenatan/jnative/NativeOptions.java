package com.github.xpenatan.jnative;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Native build settings. Files are copied into the generated project's user directory.
 *
 * @param files     C/C++ sources and headers, with unique file names
 * @param cmake     executable used to configure and build
 * @param generator CMake generator, or empty for the platform default
 * @param timeout   maximum duration of each native tool invocation
 * @param platform  compilation target, HOST by default
 */
public record NativeOptions(
        List<Path> files,
        String cmake,
        String generator,
        Duration timeout,
        List<String> cmakeArguments,
        List<String> cmakeBuildArguments,
        List<String> buildToolArguments,
        NativePlatform platform) {
    public NativeOptions(List<Path> files, String cmake, String generator, Duration timeout,
                         List<String> cmakeArguments, List<String> cmakeBuildArguments,
                         List<String> buildToolArguments) {
        this(files, cmake, generator, timeout, cmakeArguments, cmakeBuildArguments,
                buildToolArguments, NativePlatform.HOST);
    }

    public NativeOptions(List<Path> files, String cmake, String generator, Duration timeout) {
        this(files, cmake, generator, timeout, List.of(), List.of(), List.of());
    }

    public NativeOptions {
        Objects.requireNonNull(platform, "platform");
        files = files.stream().map(p -> p.toAbsolutePath().normalize()).distinct().toList();
        if(cmake == null || cmake.isBlank())
            throw new IllegalArgumentException("cmake must be set");
        if(generator == null) throw new NullPointerException("generator");
        if(timeout == null || timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("timeout must be positive");
        cmakeArguments = arguments(cmakeArguments);
        cmakeBuildArguments = arguments(cmakeBuildArguments);
        buildToolArguments = arguments(buildToolArguments);
    }

    /** The NDK ABI used for both configuration and the distribution directory. */
    public String androidAbi() {
        String abi = "arm64-v8a";
        for(int i = 0; i < cmakeArguments.size(); ++i) {
            String argument = cmakeArguments.get(i);
            if(argument.equals("-D") && i + 1 < cmakeArguments.size()) argument = "-D" + cmakeArguments.get(++i);
            if(argument.matches("-DANDROID_ABI(?::[^=]+)?=.*")) abi = argument.substring(argument.indexOf('=') + 1);
        }
        if(!abi.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid ANDROID_ABI: " + abi);
        return abi;
    }

    public Path outputDirectory(Path project, BuildType type) {
        if(platform == NativePlatform.ANDROID)
            return project.resolve("android").resolve(androidAbi()).resolve(type.name().toLowerCase(Locale.ROOT));
        return platform.outputDirectory(project, type);
    }

    private static List<String> arguments(List<String> values) {
        var copy = List.copyOf(values);
        if(copy.stream().anyMatch(value -> value.indexOf('\0') >= 0))
            throw new IllegalArgumentException("Native arguments cannot contain a zero character");
        return copy;
    }

    public static NativeOptions defaults() {
        return new NativeOptions(List.of(), "cmake", "", Duration.ofMinutes(2));
    }
}
