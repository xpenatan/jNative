package com.github.xpenatan.jnative.benchmarks;

import com.github.xpenatan.jnative.NativePlatform;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

/** One repository-owned build, verification and timing workflow. */
public final class ProjectComparison {
    private static final List<String> ALL_SUITES = ComparisonSuite.ids();

    private ProjectComparison() {
    }

    public static void main(String[] args) throws Exception {
        if(args.length == 1 && args[0].equals("--list")) {
            listCases();
            return;
        }
        if(args.length != 8 || !args[2].matches("[a-zA-Z0-9_-]+"))
            throw new IllegalArgumentException("Use compareImplementations -PcomparisonRun=<new-name>");
        String suite = args[3];
        selectedSuites(suite);
        var platform = NativePlatform.parse(System.getProperty("jnative.comparison.platform", "host"));
        boolean desktop = PlatformComparison.desktop(platform);
        if(desktop && args[0].isBlank())
            throw new IllegalArgumentException("Desktop comparisons require -PcomparisonTools=<properties>");
        if(!desktop && !args[7].isBlank())
            throw new IllegalArgumentException("comparisonBaseline is only supported for desktop comparisons");
        if(suite.equals("all")) {
            runAll(args, platform);
            return;
        }
        ComparisonSuite definition = ComparisonSuite.named(suite);
        if(cases(suite, args[5]).isEmpty())
            throw new IllegalArgumentException("The case filter selected no workloads");
        int processes = Integer.parseInt(args[6]);
        if(processes < 1 || processes > 32)
            throw new IllegalArgumentException("comparisonProcesses must be between 1 and 32");
        var calibrationOptions = new Properties();
        calibrationOptions.setProperty("calibration.enabled", System.getProperty("jnative.comparison.calibrate", "true"));
        calibrationOptions.setProperty("calibration.targetMillis", System.getProperty("jnative.comparison.targetMillis", "100"));
        calibrationOptions.setProperty("calibration.maxSampleMillis", System.getProperty("jnative.comparison.maxSampleMillis", "2000"));
        calibrationOptions.setProperty("calibration.maxBatchMillis", System.getProperty("jnative.comparison.maxBatchMillis", "0"));
        calibrationOptions.setProperty("calibration.maxSetupMiB", System.getProperty("jnative.comparison.maxSetupMiB", "64"));
        BenchmarkCalibration.from(calibrationOptions);
        Path cppSource = Path.of(args[4]).resolve(definition.cppSource()).toAbsolutePath().normalize();
        if(!Files.isRegularFile(cppSource)) throw new IllegalArgumentException("Missing C++ workload: " + cppSource);
        Path baseline = args[7].isBlank() ? null : Path.of(args[7]).toAbsolutePath().normalize();
        if(baseline != null && !Files.isRegularFile(baseline) && !Files.isDirectory(baseline))
            throw new IllegalArgumentException("Missing prior jNative executable: " + baseline);
        Path toolsFile = desktop ? Path.of(args[0]).toAbsolutePath().normalize() : null;
        Properties tools = desktop ? desktopTools(toolsFile) : new Properties();
        Instant started = Instant.now();
        Path root = Path.of(args[1]).toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path output = Files.createDirectory(root.resolve(args[2]));
        System.out.println("Building " + suite + " comparison for " + platform + ": " + output);
        var config = desktop ? buildDesktop(definition, platform, output, cppSource, toolsFile)
                : PlatformComparison.build(definition, platform, output, cppSource);
        config.setProperty("platform", platform.name());
        config.setProperty("general.cppCases", ".*");
        config.setProperty("cases", suite + ":(?:" + args[5] + ")");
        config.setProperty("pairs", Integer.toString(processes));
        if(desktop && !System.getProperty("os.name").startsWith("Mac")) {
            config.setProperty("affinity", BenchmarkScores.affinity(tools, false));
            config.setProperty("workerAffinity", BenchmarkScores.affinity(tools, true));
        }
        config.setProperty("profileGc", "false");
        config.setProperty("runName", "measurements");
        config.putAll(calibrationOptions);
        if(baseline != null) config.setProperty(suite + ".Baseline",
                verifiedBaseline(baseline, suite, output.resolve("j/b")).toString());
        Path combined = output.resolve("benchmark.properties");
        try(var writer = Files.newBufferedWriter(combined)) {
            config.store(writer, "Project-owned comparison for " + platform);
        }
        System.out.println("All builds finished. Verifying JVM checksums before timing.");
        BenchmarkScores.main(new String[]{combined.toString(), output.toString()});
        System.out.println("Total build, verification and measurement time: "
                + Duration.between(started, Instant.now()).toMillis() + " ms");
    }

    private static Properties desktopTools(Path toolsFile) throws IOException {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        var tools = new Properties();
        try(var reader = Files.newBufferedReader(toolsFile)) {
            tools.load(reader);
        }
        if(tools.containsKey("priorRuntime"))
            throw new IllegalArgumentException("Use comparisonBaseline for a prior build; omit priorRuntime");
        for(String key : windows ? List.of("vcvars", "nativeImage") : List.of("nativeImage")) {
            String value = tools.getProperty(key, "");
            if(value.isBlank() || !Files.isRegularFile(Path.of(value)))
                throw new IllegalArgumentException("Missing installed tool: " + key);
        }
        return tools;
    }

    private static Properties buildDesktop(ComparisonSuite definition, NativePlatform platform, Path output,
            Path cppSource, Path toolsFile) throws Exception {
        String suite = definition.id();
        BuildLookupComparisons.build(toolsFile, output.resolve("j/b"), definition, platform);
        Path configuration = output.resolve("j/b/benchmark.properties");
        var config = new Properties();
        try(var reader = Files.newBufferedReader(configuration)) {
            config.load(reader);
        }
        String generator = config.getProperty("generator");
        Path cppExecutable = BuildMapCppComparison.build(cppSource, output.resolve("cpp/build"), generator, definition);
        config.setProperty(suite + ".Cpp", cppExecutable.toString());
        if(suite.equals("map-growth") && Boolean.getBoolean("jnative.comparison.cppTuning")) {
            Path build = output.resolve("cpp/build/native");
            config.setProperty("map-growth.CppValue", BuildMapCppComparison.executable(build, "map_growth_value_cpp").toString());
        }
        if(suite.equals("general") && Boolean.getBoolean("jnative.comparison.cppTuning")) {
            Path build = output.resolve("cpp/build/native");
            config.setProperty("general.CppStack", BuildMapCppComparison.executable(build, "general_stack_cpp").toString());
            config.setProperty("general.CppSmall", BuildMapCppComparison.executable(build, "general_small_cpp").toString());
            config.setProperty("general.CppSmall32", BuildMapCppComparison.executable(build, "general_small32_cpp").toString());
        }
        return config;
    }

    // A prior build directory contains the hashes of the exact class files
    // consumed by its compiler. Keep direct executable paths for local runs.
    static Path verifiedBaseline(Path prior, String suite, Path current) throws IOException {
        if(!Files.isDirectory(prior)) return prior;
        var hashes = Files.readAllLines(prior.resolve("inputs.csv")).stream().sorted().toList();
        if(hashes.size() < 2 || !hashes.equals(Files.readAllLines(current.resolve("inputs.csv")).stream().sorted().toList()))
            throw new IOException("Benchmark bytecode differs from the previous build for " + suite);
        Properties config = new Properties();
        try(var reader = Files.newBufferedReader(prior.resolve("benchmark.properties"))) {
            config.load(reader);
        }
        String path = config.getProperty(suite + ".jNative");
        if(path == null || !Files.isRegularFile(Path.of(path)))
            throw new IOException("Missing previous jNative executable for " + suite);
        return Path.of(path);
    }

    static List<String> selectedSuites(String selection) {
        if(selection.equals("all")) return ALL_SUITES;
        return List.of(ComparisonSuite.named(selection).id());
    }

    private static List<BenchmarkScores.Case> cases(String suite, String filter) {
        var selection = new Properties();
        selection.setProperty("cases", suite + ":(?:" + filter + ")");
        return BenchmarkScores.cases(selection);
    }

    private static void listCases() {
        System.out.println("Suite,Operation,Size,DefaultRounds,CppSource,JavaSource");
        int count = 0;
        for(String suite : ALL_SUITES) {
            ComparisonSuite definition = ComparisonSuite.named(suite);
            for(var work : cases(suite, ".*")) {
                System.out.println(suite + "," + work.operation() + "," + work.size() + "," + work.rounds()
                        + "," + ComparisonSuite.CPP_SOURCES + definition.cppSource()
                        + "," + ComparisonSuite.JAVA_SOURCES + definition.mainClass() + ".java");
                count++;
            }
        }
        System.out.println("Total: " + ALL_SUITES.size() + " suites, " + count + " cases; calibrated rounds may differ.");
    }

    private static void runAll(String[] args, NativePlatform platform) throws Exception {
        Pattern.compile(args[5]);
        var selected = ALL_SUITES.stream().filter(suite -> !cases(suite, args[5]).isEmpty()).toList();
        if(selected.isEmpty()) throw new IllegalArgumentException("The case filter selected no workloads");
        if(!args[7].isBlank() && selected.size() > 1)
            throw new IllegalArgumentException("comparisonBaseline requires a single suite; select comparisonSuite explicitly");
        Path parent = Path.of(args[1]).toAbsolutePath().normalize();
        Files.createDirectories(parent);
        Path output = Files.createDirectory(parent.resolve(args[2]));
        var status = new StringBuilder("Suite,Cases,Status,ElapsedMillis,TimingsFile,ErrorFile\n");
        var failures = new ArrayList<String>();
        int totalCases = selected.stream().mapToInt(suite -> cases(suite, args[5]).size()).sum();
        int completedCases = 0;
        Instant started = Instant.now();
        System.out.println("Full comparison: " + selected.size() + " suites, " + totalCases + " cases. "
                + "Native builds and measured processes run sequentially.");
        for(int index = 0; index < selected.size(); index++) {
            String suite = selected.get(index);
            String directory = String.format("%02d", index);
            int count = cases(suite, args[5]).size();
            String[] single = args.clone();
            single[1] = output.toString();
            single[2] = directory;
            single[3] = suite;
            Instant suiteStarted = Instant.now();
            System.out.println("Starting suite " + (index + 1) + "/" + selected.size() + ": " + suite + " (" + count + " cases)");
            try {
                main(single);
                completedCases += count;
                status.append(suite).append(',').append(count).append(",PASS,")
                        .append(Duration.between(suiteStarted, Instant.now()).toMillis()).append(',')
                        .append(directory).append("/measurements/timings.csv,\n");
            } catch(Exception failure) {
                String errorName = directory + "-" + suite + "-failure.log";
                var error = new StringWriter();
                failure.printStackTrace(new PrintWriter(error));
                Files.writeString(output.resolve(errorName), error.toString());
                status.append(suite).append(',').append(count).append(",FAIL,")
                        .append(Duration.between(suiteStarted, Instant.now()).toMillis()).append(",,")
                        .append(errorName).append('\n');
                failures.add(suite);
                System.out.println("Suite failed: " + suite + "; " + failure.getMessage());
            }
            Files.writeString(output.resolve("suite-status.csv"), status);
            System.out.println("Coverage so far: " + completedCases + "/" + totalCases + " cases in completed suites; "
                    + failures.size() + " failed suites.");
        }
        long elapsed = Duration.between(started, Instant.now()).toMillis();
        var metadata = new Properties();
        metadata.setProperty("Platform", platform.name());
        metadata.setProperty("Suites", Integer.toString(selected.size()));
        metadata.setProperty("Cases", Integer.toString(totalCases));
        metadata.setProperty("CasesInCompletedSuites", Integer.toString(completedCases));
        metadata.setProperty("FailedSuites", String.join(",", failures));
        metadata.setProperty("TotalElapsedMillis", Long.toString(elapsed));
        metadata.setProperty("CaseFilter", args[5]);
        try(var writer = Files.newBufferedWriter(output.resolve("metadata.txt"))) {
            metadata.store(writer, "Completed comparison");
        }
        System.out.println("Full comparison completed in " + elapsed + " ms: " + output.resolve("suite-status.csv"));
        ComparisonReport.write(output);
        if(!failures.isEmpty())
            throw new IOException("Comparison incomplete; failed suites: " + failures + ". Successful results remain in " + output);
    }
}
