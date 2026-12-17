package com.github.xpenatan.jnative.benchmarks;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.CrashReportMode;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativeCompilationResult;
import com.github.xpenatan.jnative.StackTraceMode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Measures the same Release program under each diagnostics configuration. */
public final class DiagnosticsBenchmark {
    public static final List<String> PRESETS = List.of("off", "native", "strong", "java");

    private DiagnosticsBenchmark() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[1].matches("[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("Specify a new directory name with -PbenchmarkRun=<name>");
        Path root = Files.createDirectories(Path.of(args[0]));
        Path output = Files.createDirectory(root.resolve(args[1]));
        Path classes = BuildKernelBenchmark.compile(output, "DiagnosticsCost");
        for (String preset : PRESETS) {
            var built = build(classes, output, preset);
            for (int i = 0; i < 3; ++i) {
                long start = System.nanoTime();
                String result = BenchmarkProcess.run(output, List.of(built.executable().toString(), "bench"), 30);
                long elapsed = System.nanoTime() - start;
                if (!result.startsWith("loop_ms=") || !result.contains(" capture_us=") || !result.strip().endsWith("\n7"))
                    throw new IOException("Unexpected diagnostics output: " + result);
                System.out.println(preset + " run=" + i + " wall_ms=" + elapsed / 1_000_000
                        + " exe_bytes=" + Files.size(built.executable())
                        + " source_zip_bytes=" + Files.size(built.diagnostics().sources())
                        + " symbols_bytes=" + Files.size(symbols(built))
                        + " " + result.strip());
            }
        }
    }

    public static Path symbols(NativeCompilationResult built) {
        return built.diagnostics().directory().resolve("symbols").resolve(built.executable().getFileName() + ".debug");
    }

    public static NativeCompilationResult build(Path classes, Path directory, String preset) throws IOException {
        StackTraceMode traces = switch (preset) {
            case "off" -> StackTraceMode.NONE;
            case "java" -> StackTraceMode.JAVA;
            case "native", "strong" -> StackTraceMode.NATIVE;
            default -> throw new IllegalArgumentException("Unknown diagnostics preset: " + preset);
        };
        Path nativeFile = Path.of(System.getProperty("jnative.root", "."), ComparisonSuite.CPP_SOURCES,
                "diagnostics_cost.cpp");
        var builder = NativeBuilder.create().classpath(classes).mainClass("DiagnosticsCost")
                .nativeFile(nativeFile).buildRoot(directory.resolve(preset)).buildType(BuildType.RELEASE)
                .stackTraces(traces).crashReports(preset.equals("off") ? CrashReportMode.OFF : CrashReportMode.LOCAL);
        var generation = builder.generate();
        if (preset.equals("strong")) {
            Path project = generation.request().buildRoot().resolve("native");
            Files.writeString(project.resolve("user/CMakeLists.txt"),
                    "set(JNATIVE_STRONG_UNWIND ON CACHE BOOL \"\" FORCE)\n");
        }
        return builder.compile(generation);
    }
}
