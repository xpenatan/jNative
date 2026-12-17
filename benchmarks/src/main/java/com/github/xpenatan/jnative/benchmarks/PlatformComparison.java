package com.github.xpenatan.jnative.benchmarks;

import com.github.xpenatan.jnative.NativePlatform;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/** Builds both programs with the target toolchain and stages them once per suite. */
final class PlatformComparison implements AutoCloseable {
    private final NativePlatform platform;
    private final Path output;
    private final String remote = "/data/local/tmp/jnative-benchmark-" + UUID.randomUUID();
    private boolean staged;
    private WebBenchmark browser;

    PlatformComparison(NativePlatform platform, Path output) {
        this.platform = platform;
        this.output = output;
    }

    static boolean desktop(NativePlatform platform) {
        return platform == NativePlatform.HOST || platform == NativePlatform.MACOS;
    }

    static Properties build(ComparisonSuite suite, NativePlatform platform, Path output, Path source) throws Exception {
        Path work = Files.createDirectories(output.resolve("j/b"));
        Path classes = BuildLookupComparisons.compileFixture(suite, work);
        var builder = BuildLookupComparisons.builder(classes, suite.mainClass(), work.resolve("jnative"))
                .platform(platform).targetFileName("generated");
        var config = new Properties();
        if(platform == NativePlatform.ANDROID) {
            String abi = System.getProperty("jnative.androidAbi", "");
            if(abi.isBlank())
                abi = BenchmarkProcess.run(work, List.of(adb(), "shell", "getprop", "ro.product.cpu.abi"), 30).strip();
            builder.cmakeDefine("ANDROID_ABI", abi).cmakeDefine("ANDROID_STL", "c++_static");
            config.setProperty("androidAbi", abi);
        } else if(platform == NativePlatform.IOS) {
            environment("IOS_DEVICE");
            String prefix = environment("IOS_BUNDLE_PREFIX");
            builder.generator("Xcode").cmakeDefine("JNATIVE_OUTPUT_KIND", "EXECUTABLE")
                    .cmakeDefine("CMAKE_XCODE_ATTRIBUTE_DEVELOPMENT_TEAM", environment("IOS_DEVELOPMENT_TEAM"))
                    .cmakeDefine("BENCHMARK_BUNDLE_PREFIX", prefix);
            config.setProperty("iosBundlePrefix", prefix);
        }
        var generated = builder.generate();
        // Use the project's optional user CMake hook. Passing reference.cpp as a
        // nativeFile would also link its main into the generated application.
        Path user = Files.createDirectories(generated.request().buildRoot().resolve("native/user"));
        Files.copy(source.resolveSibling("platform/CMakeLists.txt"), user.resolve("CMakeLists.txt"));
        Files.copy(source, user.resolve("reference.cpp"));
        var artifact = builder.compile(generated).artifact();
        Path application = artifact.path();
        Path reference = Path.of(Files.readString(artifact.buildDirectory().resolve("reference-Release.txt")).strip());
        if(platform == NativePlatform.WEB) {
            application = application.resolveSibling("generated.wasm");
            reference = reference.resolveSibling("reference.wasm");
        }
        config.setProperty(suite.referenceKey(), classes.toString());
        config.setProperty(suite.id() + ".jNative", application.toString());
        config.setProperty(suite.id() + ".Cpp", reference.toString());
        return config;
    }

    void stage(List<Path> programs) throws Exception {
        if(platform == NativePlatform.ANDROID) {
            BenchmarkProcess.run(output, List.of(adb(), "shell", "mkdir", remote), 30);
            staged = true;
            for(Path program : programs) {
                String path = remotePath(program);
                BenchmarkProcess.run(output, List.of(adb(), "push", program.toString(), path), 60);
                BenchmarkProcess.run(output, List.of(adb(), "shell", "chmod", "700", path), 30);
            }
        } else if(platform == NativePlatform.IOS) {
            for(Path program : programs)
                BenchmarkProcess.run(output, List.of("xcrun", "devicectl", "device", "install", "app",
                        "--device", environment("IOS_DEVICE"), program.getParent().toString()), 120);
        }
    }

    private String remotePath(Path program) {
        String name = program.getFileName().toString();
        if(!name.equals("generated") && !name.equals("reference"))
            throw new IllegalArgumentException("Unexpected Android executable " + name);
        return remote + "/" + name;
    }

    List<String> command(Path program, List<String> args, Properties config) {
        var command = new ArrayList<>(switch(platform) {
            case ANDROID -> List.of(adb(), "shell", remotePath(program));
            case IOS_SIMULATOR -> List.of("xcrun", "simctl", "spawn",
                    System.getenv().getOrDefault("SIMULATOR_UDID", "booted"), program.toString());
            case IOS -> List.of("xcrun", "devicectl", "device", "process", "launch", "--device",
                    environment("IOS_DEVICE"), "--console", config.getProperty("iosBundlePrefix") + "." + program.getFileName());
            default -> throw new IllegalStateException("Not a mobile platform: " + platform);
        });
        command.addAll(args);
        return command;
    }

    String web(Path program, List<String> args, long timeout) throws Exception {
        if(browser == null) browser = new WebBenchmark(output);
        return browser.run(program, args, timeout);
    }

    private static String environment(String key) {
        String value = System.getenv(key);
        if(value == null || value.isBlank()) throw new IllegalArgumentException("Set " + key + " for iOS device runs");
        return value;
    }

    private static String adb() {
        for(String key : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String root = System.getenv(key);
            if(root == null) continue;
            String name = System.getProperty("os.name").startsWith("Windows") ? "adb.exe" : "adb";
            Path executable = Path.of(root, "platform-tools", name);
            if(Files.isRegularFile(executable)) return executable.toString();
        }
        return "adb";
    }

    @Override
    public void close() throws Exception {
        if(browser != null) browser.close();
        if(staged) {
            BenchmarkProcess.run(output, List.of(adb(), "shell", "rm", "-f",
                    remote + "/generated", remote + "/reference"), 30);
            BenchmarkProcess.run(output, List.of(adb(), "shell", "rmdir", remote), 30);
        }
    }
}
