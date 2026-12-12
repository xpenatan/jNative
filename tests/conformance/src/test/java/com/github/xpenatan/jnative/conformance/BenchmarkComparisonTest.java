package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.xpenatan.jnative.BuildType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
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
    void fullSelectionContainsAllOwnedSuitesAndCases() {
        var suites = ProjectComparison.selectedSuites("all");
        assertEquals(13, suites.size());
        assertEquals(suites.size(), suites.stream().distinct().count());
        int cases = 0;
        int operations = 0;
        for(String suite : suites) {
            var selection = new Properties();
            selection.setProperty("cases", suite + ":.*");
            var workloads = BenchmarkScores.cases(selection);
            assertFalse(workloads.isEmpty(), suite);
            cases += workloads.size();
            operations += (int)workloads.stream().map(BenchmarkScores.Case::operation).distinct().count();
            assertTrue(workloads.stream().allMatch(work -> work.suite().equals(suite)));
        }
        assertEquals(73, operations);
        assertEquals(196, cases);
        assertEquals(1, ProjectComparison.selectedSuites("general").size());
    }

    private Path compileFixture(ComparisonSuite suite) throws Exception {
        Path source = temporary.resolve(suite.fixture() + ".java");
        try (var input = getClass().getResourceAsStream("/fixtures/" + source.getFileName())) {
            Files.copy(input, source);
        }
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 17);
        return classes;
    }

    @ParameterizedTest
    @ValueSource(strings = {"prefix-sum", "lower-bound"})
    void algorithmChecksumsMatchIndependentResultsAcrossSamples(String operation) throws Exception {
        var suite = ComparisonSuite.named("algorithms");
        checkAlgorithm(List.of(ProcessHarness.java(), "-cp", compileFixture(suite).toString(), suite.fixture()), operation);
    }

    @Test
    void generatedAndStandaloneAlgorithmsMatchIndependentResults() throws Exception {
        var suite = ComparisonSuite.named("algorithms");
        var app = ProcessHarness.behavioralBuilder().classpath(compileFixture(suite)).mainClass(suite.fixture())
                .buildRoot(temporary.resolve("generated")).buildType(BuildType.RELEASE)
                .timeout(Duration.ofMinutes(5)).build();
        Path cpp = buildStandalone(suite);
        for (String operation : List.of("prefix-sum", "lower-bound")) {
            checkAlgorithm(List.of(app.executable().toString()), operation);
            checkAlgorithm(List.of(cpp.toString()), operation);
        }
    }

    private Path buildStandalone(ComparisonSuite suite) throws Exception {
        Path source = Path.of(System.getProperty("jnative.root"), "tests/conformance/src/test/cpp", suite.cppSource());
        String generator = System.getProperty("jnative.test.generator", "");
        if (generator.isBlank())
            generator = System.getProperty("os.name").startsWith("Windows") ? "MinGW Makefiles" : "Unix Makefiles";
        return BuildMapCppComparison.build(source, temporary.resolve("standalone"), generator, suite);
    }

    @ParameterizedTest
    @ValueSource(strings = {"access", "lifecycle"})
    void runtimeWorkloadsMatchJvmAcrossSamples(String id) throws Exception {
        var suite = ComparisonSuite.named(id);
        Path classes = compileFixture(suite);
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass(suite.fixture())
                .buildRoot(temporary.resolve("generated")).buildType(BuildType.RELEASE)
                .timeout(Duration.ofMinutes(5));
        var generated = builder.generate();
        if (id.equals("access")) {
            var bodies = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(), suite.fixture());
            for (String name : List.of("getBytes", "putBytes", "getFloats", "sumFloats")) {
                String body = bodies.get(name);
                assertTrue(body.contains("buffer_detail::indexed_data<"), body);
                assertTrue(body.contains("loop_safepoints.poll()"), body);
            }
            for (String name : List.of("getFloats", "castArray"))
                assertTrue(bodies.get(name).contains("sum_float_as_int("), bodies.get(name));
            assertFalse(bodies.get("sumFloats").contains("sum_float_as_int("), bodies.get("sumFloats"));
            assertTrue(bodies.get("copyObserved").contains("::jnative::new_array("));
            assertFalse(bodies.get("copyPrivate").contains("::jnative::new_array("));
        }
        Path nativeApp = builder.compile(generated).executable();
        Path cpp = buildStandalone(suite);
        var selection = new Properties();
        selection.setProperty("cases", id + ":.*");
        var operations = BenchmarkScores.cases(selection).stream().map(BenchmarkScores.Case::operation).distinct().toList();
        int size = 65, rounds = 7;
        String floatChecksum = null;
        for (String operation : operations) {
            // Check thread teardown across repeated joins and fresh processes.
            boolean handoff = operation.equals("worker-handoff");
            int samples = handoff ? 32 : 2;
            var command = new ArrayList<>(List.of(ProcessHarness.java(), "-cp", classes.toString(), suite.fixture()));
            var arguments = List.of(operation, Integer.toString(size), Integer.toString(rounds), Integer.toString(samples));
            command.addAll(arguments);
            var reference = ProcessHarness.run(temporary, command, Duration.ofSeconds(30));
            assertEquals(0, reference.exitCode(), reference.text());
            var expected = BenchmarkScores.parseChecksums(reference.text(), operation, size, rounds, samples);
            assertEquals(1, expected.stream().distinct().count(), operation);
            if (operation.startsWith("float-")) {
                if (floatChecksum == null) floatChecksum = expected.getFirst();
                assertEquals(floatChecksum, expected.getFirst(), operation);
            }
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
        String source;
        try(var input = getClass().getResourceAsStream("/fixtures/GeneralPerformanceBenchmark.java")) {
            if(input == null) throw new IOException("Missing standalone fixture");
            source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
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
