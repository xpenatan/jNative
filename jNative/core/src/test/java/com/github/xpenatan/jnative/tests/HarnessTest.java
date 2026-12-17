package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.benchmarks.BuildKernelBenchmark;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessTest {
    @TempDir
    Path temporary;

    @Test
    void retainedBuildKeepsTheSelectedSourceAndIsolatedClasses() throws Exception {
        Path source = Path.of(System.getProperty("jnative.root"), "benchmarks/src/main/java/NativeArrayKernels.java");
        Path saved = temporary.resolve("NativeArrayKernels.java");
        Files.writeString(saved, "stale source");

        Path classes = BuildKernelBenchmark.compile(temporary, "NativeArrayKernels");

        assertEquals(-1L, Files.mismatch(source, saved));
        assertTrue(Files.isRegularFile(classes.resolve("NativeArrayKernels.class")));
        assertFalse(Files.exists(classes.resolve("NativeMaps.class")));
    }

    @ParameterizedTest
    @ValueSource(ints = {17, 25})
    void javaReferenceIsCompiledAndExecuted(int release) throws Exception {
        Path source = temporary.resolve("Reference.java");
        Files.writeString(
                source,
                """
                        public class Reference {
                            public static void main(String[] args) {
                                int value = Integer.MAX_VALUE;
                                System.out.println(value + 1);
                            }
                        }
                        """);
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, release);
        var output =
                ProcessHarness.run(
                        temporary,
                        List.of(ProcessHarness.java(), "-cp", classes.toString(), "Reference"),
                        Duration.ofSeconds(15));
        assertEquals(0, output.exitCode());
        assertEquals("-2147483648\n", output.text());
    }
}
