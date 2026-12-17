package com.github.xpenatan.jnative.benchmarks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.NativePlatform;
import com.github.xpenatan.jnative.tests.ProcessHarness;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BenchmarkComparisonTest {
    @TempDir
    Path temporary;

    @Test
    void pairedBuildRequiresIdenticalFixtureClasses() throws Exception {
        Path prior = Files.createDirectory(temporary.resolve("prior"));
        Path current = Files.createDirectory(temporary.resolve("current"));
        Path executable = Files.createFile(prior.resolve("previous"));
        var config = new Properties();
        config.setProperty("general.jNative", executable.toString());
        try(var out = Files.newBufferedWriter(prior.resolve("benchmark.properties"))) {
            config.store(out, null);
        }
        Files.writeString(prior.resolve("inputs.csv"), "File,SHA256\nA.class,123\nB.class,234\n");
        Files.writeString(current.resolve("inputs.csv"), "File,SHA256\nB.class,234\nA.class,123\n");
        assertEquals(executable, ProjectComparison.verifiedBaseline(prior, "general", current));
        assertThrows(IOException.class, () -> ProjectComparison.verifiedBaseline(prior, "allocation", current));
        Files.writeString(current.resolve("inputs.csv"), "File,SHA256\nA.class,345\nB.class,234\n");
        assertThrows(IOException.class, () -> ProjectComparison.verifiedBaseline(prior, "general", current));
        assertEquals(executable, ProjectComparison.verifiedBaseline(executable, "general", current));
    }

    @Test
    void workerAndScalarAffinityMasksAreIndependentAndValidated() {
        var settings = new Properties();
        assertEquals("1", BenchmarkScores.affinity(settings, false));
        assertEquals("3", BenchmarkScores.affinity(settings, true));
        settings.setProperty("affinity", "4");
        settings.setProperty("workerAffinity", "C");
        assertEquals("4", BenchmarkScores.affinity(settings, false));
        assertEquals("C", BenchmarkScores.affinity(settings, true));
        for (String mask : List.of("0", "", "10000000000000000", "3 /b", "0x4")) {
            settings.setProperty("affinity", mask);
            assertThrows(IllegalArgumentException.class, () -> BenchmarkScores.affinity(settings, false));
        }
    }

    @Test
    void launchesBenchmarksWithTheRequestedProcessorMask() {
        Path binary = Path.of("native build", "application");
        var args = List.of("read-relative", "64", "100", "5");
        assertEquals(List.of("taskset", "0xC", binary.toString(), "read-relative", "64", "100", "5"),
                BenchmarkScores.launch("Linux", binary, args, "C"));
        var windows = BenchmarkScores.launch("Windows 11", binary, args, "4");
        assertEquals("cmd.exe", windows.getFirst());
        assertTrue(windows.getLast().contains("/affinity 4 \"" + binary + "\" read-relative 64 100 5"));
        assertEquals(List.of(binary.toString(), "read-relative", "64", "100", "5"),
                BenchmarkScores.launch("Mac OS X", binary, args, "4"));
        assertThrows(IllegalArgumentException.class, () -> BenchmarkScores.launch("unsupported", binary, args, "4"));
    }

    @Test
    void mobileLaunchersKeepTheSameArgumentsAndNeverRunHostBinaries() {
        var arguments = List.of("prefix-sum", "4096", "488", "5");
        var android = new PlatformComparison(NativePlatform.ANDROID, temporary);
        var generated = android.command(temporary.resolve("generated"), arguments, new Properties());
        var reference = android.command(temporary.resolve("reference"), arguments, new Properties());
        assertEquals("shell", generated.get(1));
        assertTrue(generated.get(2).startsWith("/data/local/tmp/jnative-benchmark-"));
        assertEquals(generated.get(2).replace("/generated", "/reference"), reference.get(2));
        assertEquals(arguments, generated.subList(3, generated.size()));
        assertEquals(arguments, reference.subList(3, reference.size()));
        assertThrows(IllegalArgumentException.class,
                () -> android.command(temporary.resolve("other"), arguments, new Properties()));
        var simulator = new PlatformComparison(NativePlatform.IOS_SIMULATOR, temporary);
        var command = simulator.command(temporary.resolve("generated"), arguments, new Properties());
        assertEquals(List.of("xcrun", "simctl", "spawn"), command.subList(0, 3));
        assertEquals(temporary.resolve("generated").toString(), command.get(4));
        assertEquals(arguments, command.subList(5, command.size()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"web", "android", "ios", "ios-simulator"})
    void nonDesktopReplayRequiresDistinctGeneratedAndHandwrittenPrograms(String name) throws Exception {
        Path configuration = configuration(compileReference(false));
        var config = new Properties();
        try(var reader = Files.newBufferedReader(configuration)) {
            config.load(reader);
        }
        config.setProperty("platform", name);
        config.setProperty("general.GraalVM", "missing-desktop-tool");
        try(var writer = Files.newBufferedWriter(configuration)) {
            config.store(writer, null);
        }
        var error = assertThrows(IllegalArgumentException.class,
                () -> BenchmarkScores.main(new String[]{configuration.toString(), temporary.resolve("results").toString()}));
        assertTrue(error.getMessage().contains("distinct generated and reference programs"), error.getMessage());
        assertFalse(Files.exists(temporary.resolve("results/validation/timings.csv")));
    }

    @Test
    void fullSelectionContainsAllOwnedSuitesAndCases() {
        var suites = ProjectComparison.selectedSuites("all");
        assertEquals(15, suites.size());
        assertEquals(suites.size(), suites.stream().distinct().count());
        int cases = 0;
        int operations = 0;
        for(String suite : suites) {
            var definition = ComparisonSuite.named(suite);
            assertTrue(Files.isRegularFile(definition.javaFile()), definition.javaFile().toString());
            assertTrue(Files.isRegularFile(definition.cppFile()), definition.cppFile().toString());
            var selection = new Properties();
            selection.setProperty("cases", suite + ":.*");
            var workloads = BenchmarkScores.cases(selection);
            assertFalse(workloads.isEmpty(), suite);
            cases += workloads.size();
            operations += (int)workloads.stream().map(BenchmarkScores.Case::operation).distinct().count();
            assertTrue(workloads.stream().allMatch(work -> work.suite().equals(suite)));
        }
        assertEquals(94, operations);
        assertEquals(259, cases);
        assertEquals(1, ProjectComparison.selectedSuites("general").size());
    }

    private Path compileFixture(ComparisonSuite suite) throws Exception {
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(suite.javaFile(), classes, 17);
        return classes;
    }

    @ParameterizedTest
    @ValueSource(strings = {"prefix-sum", "lower-bound"})
    void algorithmChecksumsMatchIndependentResultsAcrossSamples(String operation) throws Exception {
        var suite = ComparisonSuite.named("algorithms");
        checkAlgorithm(List.of(ProcessHarness.java(), "-cp", compileFixture(suite).toString(), suite.mainClass()), operation);
    }

    @Test
    void generatedAndStandaloneAlgorithmsMatchIndependentResults() throws Exception {
        var suite = ComparisonSuite.named("algorithms");
        var app = ProcessHarness.behavioralBuilder().classpath(compileFixture(suite)).mainClass(suite.mainClass())
                .buildRoot(temporary.resolve("generated")).buildType(BuildType.RELEASE)
                .timeout(Duration.ofMinutes(5)).build();
        Path cpp = buildStandalone(suite);
        for (String operation : List.of("prefix-sum", "lower-bound")) {
            checkAlgorithm(List.of(app.executable().toString()), operation);
            checkAlgorithm(List.of(cpp.toString()), operation);
        }
    }

    @Test
    void pointerAndValueMapsVerifyEveryEntryAcrossTheBoxCacheBoundary() throws Exception {
        var suite = ComparisonSuite.named("map-growth");
        Path classes = compileFixture(suite);
        Path pointers = buildStandalone(suite);
        Path values = BuildMapCppComparison.executable(temporary.resolve("standalone/native"), "map_growth_value_cpp");
        int size = 129, rounds = 3;
        long checksum = (long) rounds * size + (long) size * (size + 1) / 2;
        long keySum = 0;
        for (int i = 0; i < size; ++i) {
            long product = i * 2654435769L % (1L << 31);
            keySum += product ^ (product >>> 13);
        }
        for (String operation : List.of("boxed-grow", "preboxed-grow", "boxed-presized", "preboxed-presized",
                "preboxed-scattered-presized", "preboxed-linked-presized")) {
            long extra = switch (operation) {
                case "preboxed-scattered-presized" -> keySum;
                case "preboxed-linked-presized" -> (long) size * (size - 1) * (size + 1) / 6;
                default -> 0;
            };
            String expected = Long.toString(checksum + extra);
            for (var program : List.of(List.of(ProcessHarness.java(), "-cp", classes.toString(), suite.mainClass()),
                    List.of(pointers.toString()), List.of(values.toString()))) {
                checkSamples(program, new BenchmarkScores.Case(suite.id(), operation, size, rounds), expected);
            }
        }
    }

    @Test
    void removedEntriesSurvivePartialAndWrappedRetention() throws Exception {
        var suite = ComparisonSuite.named("lookup");
        Path classes = compileFixture(suite);
        Path cpp = buildStandalone(suite);
        for (int size : List.of(1, 17, 257)) {
            for (int rounds : List.of(3, 37)) {
                String expected = Long.toString((long) size * rounds + (long) size * (size + 1) / 2 - 1);
                var work = new BenchmarkScores.Case(suite.id(), "retain-removed", size, rounds);
                checkSamples(List.of(ProcessHarness.java(), "-cp", classes.toString(), suite.mainClass()), work, expected);
                checkSamples(List.of(cpp.toString()), work, expected);
            }
        }
    }

    @Test
    void turnoverConsumesThePreviousValuesOnBothPasses() throws Exception {
        var suite = ComparisonSuite.named("lookup");
        Path classes = compileFixture(suite);
        Path cpp = buildStandalone(suite);
        int size = 17;
        long forward = 0, backward = 0;
        for (int i = 0; i < size; ++i) {
            forward += (i + 1) ^ i;
            backward += (size - i) ^ i;
        }
        for (int rounds : List.of(1, 2, 5)) {
            String expected = Long.toString(forward * ((rounds + 1) / 2) + backward * (rounds / 2));
            for (var program : List.of(List.of(ProcessHarness.java(), "-cp", classes.toString(), suite.mainClass()),
                    List.of(cpp.toString()))) {
                checkSamples(program, new BenchmarkScores.Case(suite.id(), "remove-insert", size, rounds), expected);
            }
        }
    }

    private void checkSamples(List<String> program, BenchmarkScores.Case work, String expected) throws Exception {
        var command = new ArrayList<>(program);
        command.addAll(work.arguments(2));
        var result = ProcessHarness.run(temporary, command, Duration.ofSeconds(30));
        assertEquals(0, result.exitCode(), result.text());
        assertEquals(List.of(expected, expected),
                BenchmarkScores.parseChecksums(result.text(), work.operation(), work.size(), work.rounds(), 2));
    }

    private Path buildStandalone(ComparisonSuite suite) throws Exception {
        String generator = System.getProperty("jnative.test.generator", "");
        if (generator.isBlank())
            generator = System.getProperty("os.name").startsWith("Windows") ? "MinGW Makefiles" : "Unix Makefiles";
        return BuildMapCppComparison.build(suite.cppFile(), temporary.resolve("standalone"), generator, suite);
    }

    @ParameterizedTest
    @ValueSource(strings = {"access", "lifecycle", "game", "simulation"})
    void runtimeWorkloadsMatchJvmAcrossSamples(String id) throws Exception {
        var suite = ComparisonSuite.named(id);
        Path classes = compileFixture(suite);
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass(suite.mainClass())
                .buildRoot(temporary.resolve("generated")).buildType(BuildType.RELEASE)
                .timeout(Duration.ofMinutes(5));
        var generated = builder.generate();
        if (id.equals("simulation")) {
            var bodies = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(), suite.mainClass());
            String matrices = bodies.get("matrices"), skin = bodies.get("skin"), path = bodies.get("path");
            assertTrue(matrices.contains("Float4::load("), matrices);
            assertTrue(skin.contains(".require_span(a, 4)"), skin);
            int loop = path.indexOf("for (; direction < 4;");
            assertTrue(loop > 0 && path.substring(0, loop).stripTrailing().endsWith("loop_safepoints.poll();"), path);
        }
        if (id.equals("game")) {
            var bodies = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(), suite.mainClass());
            for (String name : List.of("readIndexed", "readRelative"))
                assertTrue(bodies.get(name).contains("accumulate_floats("), bodies.get(name));
            for (String name : List.of("writeIndexed", "writeRelative"))
                assertTrue(bodies.get(name).contains("std::memcpy("), bodies.get(name));
            assertFalse(bodies.get("translate").contains("std::memcpy("), bodies.get("translate"));
            assertTrue(bodies.get("translate").contains("store_offset_floats("), bodies.get("translate"));
            String stencil = bodies.get("stencil");
            assertTrue(stencil.contains("ConfinedArrayView<std::int32_t>"), stencil);
            assertTrue(stencil.contains("Int4::load("), stencil);
        }
        if (id.equals("access")) {
            var bodies = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(), suite.mainClass());
            for (String name : List.of("getBytes", "putBytes", "getFloats", "sumFloats")) {
                String body = bodies.get(name);
                assertTrue(body.contains("buffer_detail::indexed_data<"), body);
                assertTrue(body.contains("loop_safepoints.poll()"), body);
            }
            for (String name : List.of("getFloats", "castArray"))
                assertTrue(bodies.get(name).contains("sum_float_as_int("), bodies.get(name));
            assertFalse(bodies.get("sumFloats").contains("sum_float_as_int("), bodies.get("sumFloats"));
            String observed = bodies.get("copyObserved");
            assertFalse(observed.contains("::jnative::new_array("), observed);
            assertTrue(observed.contains("::shared.get(") && observed.contains("::shared.set("), observed);
            assertFalse(bodies.get("copyPrivate").contains("::jnative::new_array("));
        }
        Path nativeApp = builder.compile(generated).executable();
        Path cpp = buildStandalone(suite);
        var selection = new Properties();
        selection.setProperty("cases", id + ":.*");
        var operations = BenchmarkScores.cases(selection).stream().map(BenchmarkScores.Case::operation).distinct().toList();
        int size = id.equals("game") || id.equals("simulation") ? 257 : 65;
        int rounds = 7;
        var checksums = new HashMap<String, String>();
        for (String operation : operations) {
            // Check thread teardown across repeated joins and fresh processes.
            boolean handoff = operation.equals("worker-handoff");
            int samples = handoff ? 32 : 2;
            var command = new ArrayList<>(List.of(ProcessHarness.java(), "-cp", classes.toString(), suite.mainClass()));
            var arguments = List.of(operation, Integer.toString(size), Integer.toString(rounds), Integer.toString(samples));
            command.addAll(arguments);
            var reference = ProcessHarness.run(temporary, command, Duration.ofSeconds(30));
            assertEquals(0, reference.exitCode(), reference.text());
            var expected = BenchmarkScores.parseChecksums(reference.text(), operation, size, rounds, samples);
            assertEquals(1, expected.stream().distinct().count(), operation);
            checksums.put(operation, expected.getFirst());
            for (Path program : List.of(nativeApp, cpp)) {
                var nativeCommand = new ArrayList<>(List.of(program.toString()));
                nativeCommand.addAll(arguments);
                int processes = handoff ? 8 : 1;
                for (int run = 0; run < processes; ++run) {
                    String context = program + " " + operation + " run " + (run + 1);
                    var result = ProcessHarness.run(temporary, nativeCommand, Duration.ofSeconds(30));
                    assertEquals(0, result.exitCode(), context + "\n" + result.text());
                    assertEquals(expected, BenchmarkScores.parseChecksums(result.text(), operation, size, rounds,
                            samples), context);
                }
            }
        }
        if (id.equals("access")) {
            assertEquals(checksums.get("float-get"), checksums.get("float-sum"));
            assertEquals(checksums.get("float-get"), checksums.get("float-array-cast"));
        }
        if (id.equals("game")) {
            assertEquals(12, checksums.size());
            assertEquals(checksums.get("particles-soa"), checksums.get("particles-packed"));
            assertEquals(checksums.get("write-indexed"), checksums.get("write-relative"));
            assertEquals(checksums.get("read-indexed"), checksums.get("read-relative"));
            assertEquals(tileChecksum(size, rounds, false), checksums.get("histogram"));
            assertEquals(tileChecksum(size, rounds, true), checksums.get("counting-sort"));
        }
        if (id.equals("simulation")) {
            assertEquals(5, checksums.size());
            assertEquals(shortestPaths(size, rounds), checksums.get("pathfinding"));
            long hits = 0;
            for (int i = 0; i < size; ++i) {
                int x = seed(i), y = seed(17 * i), side = 1 + seed(i + 9) % 32;
                for (int r = 0; r < rounds; ++r) {
                    int left = r % 1024, top = (11 * r) % 1024;
                    if (Math.min(x + side, left + 128) > Math.max(x, left)
                            && Math.min(y + side, top + 96) > Math.max(y, top)) hits += i + 1;
                }
            }
            assertEquals(Long.toString(hits), checksums.get("collision"));
        }
    }

    private static int seed(int index) {
        return (index * 73 + (index / 16) * 19 + 13) % 1024;
    }

    // Relax distances to a fixed point without using the timed queue traversal.
    private static String shortestPaths(int size, int rounds) {
        int width = size < 4096 ? 8 : 64;
        int[] distance = new int[size];
        Arrays.fill(distance, size);
        distance[0] = 0;
        boolean changed;
        do {
            changed = false;
            for (int i = 1; i < size; ++i) {
                if (i % width != 0 && i / width != (size - 1) / width && seed(i) % 8 == 0) continue;
                int prior = distance[i];
                if (i >= width) distance[i] = Math.min(distance[i], distance[i - width] + 1);
                if (i + width < size) distance[i] = Math.min(distance[i], distance[i + width] + 1);
                if (i % width != 0) distance[i] = Math.min(distance[i], distance[i - 1] + 1);
                if (i + 1 < size && i % width != width - 1)
                    distance[i] = Math.min(distance[i], distance[i + 1] + 1);
                changed |= distance[i] < prior;
            }
        } while (changed);
        long hash = 0;
        for (int r = 0; r < rounds; ++r) {
            int result = distance[size - 1 - r % size];
            hash = hash * 31 + (result == size ? -1 : result);
        }
        return Long.toString(hash & Long.MAX_VALUE);
    }

    // Sort (tile, original index) pairs independently of the benchmark's
    // scatter loop. The low bits make instability observable for tied keys.
    private static String tileChecksum(int size, int rounds, boolean sort) {
        int[] tiles = new int[size];
        Arrays.setAll(tiles, i -> (i * 73 + (i / 16) * 19 + 13) & 255);
        int[] keys = new int[size];
        int[] counts = new int[256];
        long hash = 0;
        for (int r = 0; r < rounds; ++r) {
            tiles[r % size] = r & 255;
            Arrays.fill(counts, 0);
            for (int tile : tiles) ++counts[tile];
            Arrays.setAll(keys, i -> (tiles[i] << 16) | i);
            Arrays.sort(keys);
            hash += sort ? (keys[r % size] & 65535) : counts[r & 255];
        }
        if (sort) Arrays.parallelPrefix(counts, Integer::sum);
        for (int count : counts) hash = hash * 31 + count;
        if (sort)
            for (int key : keys) hash = hash * 31 + (key & 65535);
        return Long.toString(hash & Long.MAX_VALUE);
    }

    private void checkAlgorithm(List<String> program, String operation) throws Exception {
        int size = 257, rounds = 10;
        var command = new ArrayList<>(program);
        command.addAll(List.of(operation, Integer.toString(size), Integer.toString(rounds), "2"));
        var result = ProcessHarness.run(temporary, command, Duration.ofSeconds(30));
        assertEquals(0, result.exitCode(), result.text());
        long expected = 0;
        if (operation.equals("prefix-sum")) {
            int[] values = new int[size];
            Arrays.setAll(values, i -> i + 1);
            for (int r = 0; r < rounds; r++) Arrays.parallelPrefix(values, Integer::sum);
            for (int i = 0; i < size; i++) expected += Integer.toUnsignedLong(values[i]) * (1 + i % 7);
        } else {
            long state = 42;
            for (int i = 0; i < size * rounds; i++) {
                state = (state * 1664525 + 1013904223) & 0xffffffffL;
                // The array contains all even keys starting at zero.
                long key = (state >> 16) % (2 * size + 1) - 1;
                expected += (key + 1) / 2;
            }
        }
        for (var checksum : BenchmarkScores.parseChecksums(result.text(), operation, size, rounds, 2))
            assertEquals(Long.toString(expected), checksum, command.toString());
    }

    @Test
    void optionalNativeListCandidatesCannotParticipateInOtherWorkloads() {
        var growingList = new BenchmarkScores.Case("general", "list-grow", 256, 1000);
        var arithmetic = new BenchmarkScores.Case("general", "arithmetic", 256, 1000);
        var map = new BenchmarkScores.Case("map-growth", "preboxed-grow", 256, 1000);
        for(String candidate : new String[]{"CppStack", "CppSmall", "CppSmall32"}) {
            assertTrue(BenchmarkScores.supportsListCandidate(growingList, candidate));
            assertFalse(BenchmarkScores.supportsListCandidate(arithmetic, candidate));
            assertFalse(BenchmarkScores.supportsListCandidate(map, candidate));
        }
        assertTrue(BenchmarkScores.supportsListCandidate(arithmetic, "Cpp"));
        assertTrue(BenchmarkScores.supportsListCandidate(map, "GraalVM"));
    }

    @Test
    void alteredReferenceBytecodeStopsBeforeNativeExecutionOrTiming() throws Exception {
        Path reference = compileReference(true);
        Path configuration = configuration(reference);
        var error = assertThrows(IOException.class,
                () -> BenchmarkScores.main(new String[]{configuration.toString(), temporary.resolve("results").toString()}));
        assertTrue(error.getMessage().contains("Fixture differs from competitor build input"), error.getMessage());
        assertFalse(Files.exists(temporary.resolve("results/validation/timings.csv")));
    }

    @Test
    void obsoleteComparatorDoesNotReplaceRequiredNativeImageAndDefaultUsesOnlyGeneralFixture() throws Exception {
        Path reference = compileReference(false);
        Path configuration = configuration(reference);
        var error = assertThrows(IllegalArgumentException.class,
                () -> BenchmarkScores.main(new String[]{configuration.toString(), temporary.resolve("results").toString()}));
        assertTrue(error.getMessage().contains("Missing comparison implementations for general"), error.getMessage());
        assertTrue(Files.isRegularFile(temporary.resolve("results/validation/classes/GeneralPerformanceBenchmark.class")));
        assertFalse(Files.exists(temporary.resolve("results/validation/classes/SpriteOptimizationKernels.class")));
        assertFalse(Files.exists(temporary.resolve("results/validation/classes/IdentityHashBenchmark.class")));
        assertFalse(Files.exists(temporary.resolve("results/validation/timings.csv")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sprite", "libfdx", "libgdx", "teavm"})
    void applicationAndExcludedComparatorNamesCannotSelectAProjectSuite(String suite) {
        Path output = temporary.resolve("comparison");
        var error = assertThrows(IllegalArgumentException.class,
                () -> ProjectComparison.main(new String[]{"unused-tools", output.toString(), "validation",
                        suite, "unused-cpp", ".*", "3", ""}));
        assertTrue(error.getMessage().contains("Unknown project comparison suite"), error.getMessage());
        assertFalse(Files.exists(output));
    }

    private Path compileReference(boolean altered) throws Exception {
        String source = Files.readString(ComparisonSuite.named("general").javaFile());
        if(altered) source = source.replace("return value + 17;", "return value + 18;");
        Path file = temporary.resolve("GeneralPerformanceBenchmark.java");
        Files.writeString(file, source);
        Path classes = temporary.resolve("reference");
        ProcessHarness.javac(file, classes, 17);
        return classes;
    }

    private Path configuration(Path reference) throws IOException {
        Path placeholder = Files.writeString(temporary.resolve("unexecuted.exe"), "Not an executable");
        var config = new Properties();
        config.setProperty("runName", "validation");
        config.setProperty("reference.classes", reference.toString());
        config.setProperty("general.jNative", placeholder.toString());
        config.setProperty("general.Cpp", placeholder.toString());
        config.setProperty("general.TeaVM", placeholder.toString());
        Path path = temporary.resolve("comparison.properties");
        try(var writer = Files.newBufferedWriter(path)) {
            config.store(writer, "No native process may execute in these failure-path tests");
        }
        return path;
    }
}
