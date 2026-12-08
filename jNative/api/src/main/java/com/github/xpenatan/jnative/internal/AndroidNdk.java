package com.github.xpenatan.jnative.internal;

import com.github.xpenatan.jnative.CompilerException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public final class AndroidNdk {
    private AndroidNdk() {}

    public static Path toolchain() {
        for(String key : List.of("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK")) {
            String value = System.getenv(key);
            if(value == null || value.isBlank()) continue;
            Path file = Path.of(value, "build", "cmake", "android.toolchain.cmake");
            if(Files.isRegularFile(file)) return file.toAbsolutePath().normalize();
            throw new CompilerException("JN3020 " + key + " does not contain an Android NDK: " + value);
        }
        Path file = sdkTool("ndk", "build/cmake/android.toolchain.cmake");
        if(file != null) return file;
        throw new CompilerException("JN3020 Set ANDROID_NDK_HOME or install a side-by-side NDK under ANDROID_HOME.");
    }

    public static Path sdkTool(String component, String relativeFile) {
        for(String key : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String value = System.getenv(key);
            if(value == null || value.isBlank()) continue;
            Path directory = Path.of(value, component);
            if(!Files.isDirectory(directory)) continue;
            try(var installed = Files.list(directory)) {
                var latest = installed.filter(p -> p.getFileName().toString().matches("[1-9][0-9]*(\\.[0-9]+)*"))
                        .filter(p -> Files.isRegularFile(p.resolve(relativeFile)))
                        .max(Comparator.comparing(p -> Arrays.stream(p.getFileName().toString().split("\\."))
                                .mapToInt(Integer::parseInt).toArray(), Arrays::compare));
                if(latest.isPresent()) return latest.get().resolve(relativeFile).toAbsolutePath().normalize();
            } catch(IOException error) {
                throw new CompilerException("JN3020 Cannot inspect Android SDK directory " + directory, error);
            }
        }
        return null;
    }

    public static Path addr2line() {
        Path ndk = toolchain().getParent().getParent().getParent();
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String host = os.contains("win") ? "windows" : os.contains("mac") ? "darwin" : "linux";
        return ndk.resolve("toolchains/llvm/prebuilt/" + host + "-x86_64/bin")
                .resolve(host.equals("windows") ? "llvm-addr2line.exe" : "llvm-addr2line");
    }
}
