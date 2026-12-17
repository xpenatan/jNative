package com.github.xpenatan.jnative.benchmarks;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.CrashReportMode;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativePlatform;
import com.github.xpenatan.jnative.NativeSymbols;
import com.github.xpenatan.jnative.StackTraceMode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import javax.tools.ToolProvider;

/** Preserves a new baseline and builds Native Image from exactly the same class files. */
public final class BuildLookupComparisons {
    private static int sequence;

    static Path compileFixture(ComparisonSuite definition, Path output) throws Exception {
        Path source = Files.copy(definition.javaFile(), output.resolve(definition.mainClass() + ".java"));
        Path classes = Files.createDirectory(output.resolve("classes"));
        if (ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17", "-g", "-encoding", "UTF-8", "-d", classes.toString(), source.toString()) != 0)
            throw new IOException("Fixture compilation failed");
        StringBuilder hashes = new StringBuilder("File,SHA256\n");
        try (var files = Files.list(classes)) {
            for (Path file : files.sorted().toList()) hashes.append(file.getFileName()).append(',')
                    .append(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))).append('\n');
        }
        Files.writeString(output.resolve("inputs.csv"), hashes);
        return classes;
    }

    static NativeBuilder builder(Path classes, String main, Path root) {
        return NativeBuilder.create().classpath(classes).mainClass(main)
                .buildRoot(root).buildType(BuildType.RELEASE).nativeSymbols(NativeSymbols.NONE)
                .stackTraces(StackTraceMode.NONE).crashReports(CrashReportMode.OFF)
                .cmakeBuildArgs("--parallel", "2").timeout(Duration.ofMinutes(10));
    }

    public static void main(String[] args) throws Exception {
        if ((args.length != 3 && args.length != 4) || args[0].isBlank() || !args[2].matches("[a-zA-Z0-9_-]+"))
            throw new IllegalArgumentException("Use -PlookupTools=<properties> and a new -PlookupRun=<name>");
        String suite = args.length == 4 ? args[3] : "lookup";
        build(Path.of(args[0]), Path.of(args[1]).resolve(args[2]), ComparisonSuite.named(suite), NativePlatform.HOST);
    }

    static void build(Path toolsFile, Path output, ComparisonSuite definition, NativePlatform platform) throws Exception {
        String suite = definition.id();
        String main = definition.mainClass();
        var tools = new Properties();
        try (var reader = Files.newBufferedReader(toolsFile)) { tools.load(reader); }
        Files.createDirectories(output.getParent());
        Files.createDirectory(output);
        Files.copy(toolsFile, output.resolve("tools.properties"));
        Path classes = compileFixture(definition, output);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        String generator = tools.getProperty("generator", windows ? "Visual Studio 18 2026" : "Unix Makefiles");
        var nativeResult = builder(classes, main, output.resolve("jnative")).platform(platform)
                .generator(generator).cmakeDefine("JNATIVE_IPO", "ON").build();
        System.out.println("Built current jNative " + suite + " probe.");
        Path priorExecutable = null;
        String priorRuntime = tools.getProperty("priorRuntime");
        if (priorRuntime != null) {
            var priorBuilder = builder(classes, main, output.resolve("prior")).platform(platform)
                    .generator(generator).cmakeDefine("JNATIVE_IPO", "ON");
            var generation = priorBuilder.generate();
            Path runtime = generation.request().buildRoot().resolve("native/runtime");
            StringBuilder priorHashes = new StringBuilder("File,SHA256\n");
            for (Path target : generation.generatedFiles()) {
                if (!target.getParent().equals(runtime)) continue;
                Path sourceFile = Path.of(priorRuntime).resolve(target.getFileName());
                Files.copy(sourceFile, target, StandardCopyOption.REPLACE_EXISTING);
                priorHashes.append(target.getFileName()).append(',').append(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)))).append('\n');
            }
            if (priorHashes.toString().lines().count() < 2) throw new IOException("No prior runtime files copied");
            Files.writeString(output.resolve("prior-runtime.csv"), priorHashes);
            priorExecutable = priorBuilder.compile(generation).executable();
            System.out.println("Built matching fixture with the preserved prior runtime; source hashes recorded.");
        }
        Path graal = output.resolve("graal-" + suite);
        Path nativeImage = Path.of(required(tools, "nativeImage")).toAbsolutePath();
        var flags = List.of("--no-fallback", "-O3", "-march=native", "--gc=serial");
        if (windows) {
            String command = "call " + quote(Path.of(required(tools, "vcvars"))) + " >nul && call "
                    + quote(nativeImage) + " " + String.join(" ", flags) + " -cp " + quote(classes)
                    + " -o " + quote(graal) + " " + main;
            run(output, List.of("cmd.exe", "/d", "/s", "/c", command), 600);
        } else {
            var command = new ArrayList<>(List.of(nativeImage.toString()));
            command.addAll(flags);
            command.addAll(List.of("-cp", classes.toString(), "-o", graal.toString(), main));
            run(output, command, 600);
        }
        System.out.println("Built GraalVM " + suite + " comparator.");
        var config = new Properties();
        config.setProperty("runName", suite + "-" + output.getFileName());
        config.setProperty("generator", generator);
        config.setProperty(definition.referenceKey(), classes.toString());
        config.setProperty(suite + ".jNative", nativeResult.executable().toString());
        if (priorExecutable != null) config.setProperty(suite + ".Baseline", priorExecutable.toString());
        config.setProperty(suite + ".GraalVM", windows ? graal + ".exe" : graal.toString());
        config.setProperty("cases", suite + ":.*");
        config.setProperty("pairs", "6");
        config.setProperty("profileGc", "true");
        try (var writer = Files.newBufferedWriter(output.resolve("benchmark.properties"))) {
            config.store(writer, "All variants use the same fixture bytecode. Raw times only.");
        }
        System.out.println("Ready: " + output.resolve("benchmark.properties"));
    }

    private static String required(Properties tools, String key) {
        String value = tools.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static String quote(Path path) {
        String value = path.toAbsolutePath().toString();
        if (value.matches(".*[&|<>^%\"!\\r\\n].*")) throw new IllegalArgumentException("Unsupported path");
        return "\"" + value + "\"";
    }

    static void run(Path output, List<String> command, int seconds) throws Exception {
        String prefix = String.format("%02d", sequence++);
        Path stdout = output.resolve(prefix + ".out.log"), stderr = output.resolve(prefix + ".err.log");
        Files.writeString(output.resolve(prefix + ".command.txt"), String.join("\n", command));
        Process process = new ProcessBuilder(command).directory(output.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        process.getOutputStream().close();
        try {
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) throw new IOException("Build timed out: " + prefix);
            if (process.exitValue() != 0) throw new IOException("Build failed: " + prefix + "\n"
                    + Files.readString(stderr) + "\n" + Files.readString(stdout));
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
