package com.github.xpenatan.jnative.benchmarks;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.CrashReportMode;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativeSymbols;
import com.github.xpenatan.jnative.StackTraceMode;
import com.github.xpenatan.jnative.interop.NativeImport;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import javax.tools.ToolProvider;

/** Builds the standalone Java 25 kernels and keeps the exact input alongside the executable. */
public final class BuildKernelBenchmark {
    private BuildKernelBenchmark() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[2].matches("[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("Specify a directory name with -PbenchmarkRun=<name>");
        String main = args[0];
        String kind = switch (main) {
            case "NativeArrayKernels" -> "ARRAY";
            case "FloatConversionKernels" -> "FLOAT";
            case "SpriteOptimizationKernels" -> "SPRITE";
            default -> throw new IllegalArgumentException("Unknown kernel: " + main);
        };
        Path root = Path.of(args[1]);
        Path directory = root.resolve(args[2]);
        Path baseline = root.resolve("baseline/NativeArrayKernels.java");
        Path classes = kind.equals("ARRAY") && !args[2].equals("baseline") && Files.isRegularFile(baseline)
                ? compile(directory, baseline)
                : compile(directory, main);
        String generator = System.getProperty("jnative.benchmark.generator", "");
        var builder = NativeBuilder.create().generator(generator)
                .classpath(classes).mainClass(main).buildRoot(directory.resolve("out"))
                .buildType(BuildType.RELEASE).timeout(Duration.ofMinutes(5));
        String flags = System.getProperty("jnative.benchmark.releaseFlags", "");
        if (!flags.isEmpty()) builder.cmakeDefine("CMAKE_CXX_FLAGS_RELEASE", flags);
        boolean array = kind.equals("ARRAY");
        if (!array || generator.startsWith("Visual Studio")) {
            builder.nativeSymbols(NativeSymbols.NONE)
                    .stackTraces(array ? StackTraceMode.JAVA : StackTraceMode.NONE)
                    .crashReports(CrashReportMode.OFF);
        }
        if (!array) builder.cmakeDefine("JNATIVE_IPO", "ON").cmakeBuildArgs("--parallel", "2");
        Path executable = builder.build().executable();
        Files.writeString(directory.resolve("executable.txt"), executable + "\n");
        if (!array) {
            Files.writeString(directory.resolve("manifest.txt"),
                    "mainClass=" + main + "\nclasses=" + classes + "\nexecutable=" + executable
                    + "\nbuildType=RELEASE\nnativeSymbols=NONE\nstackTraces=NONE\ncrashReports=OFF"
                    + "\nJNATIVE_IPO=ON\ncmakeParallel=2\nfixture=current-source\n"
                    + (kind.equals("FLOAT") ? "operationsPerPass=256\nlanes=4\nwarmupSamples=3\n" : ""));
        }
        System.out.println("JNATIVE_" + kind + "_BENCHMARK_EXECUTABLE=" + executable);
    }

    public static Path compile(Path directory, String main) throws IOException, URISyntaxException {
        Path input = Path.of(System.getProperty("jnative.root", "."), ComparisonSuite.JAVA_SOURCES, main + ".java");
        return compile(directory, input);
    }

    private static Path compile(Path directory, Path input) throws IOException, URISyntaxException {
        Path classes = Files.createDirectories(directory.resolve("classes"));
        Path source = Files.copy(input, directory.resolve(input.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        Path interop = Path.of(NativeImport.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "25",
                "-encoding", "UTF-8", "-g", "-cp", interop.toString(), "-d", classes.toString(), source.toString());
        if (status != 0) throw new IOException("Failed to compile " + source);
        return classes;
    }
}
