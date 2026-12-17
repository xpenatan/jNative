package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.benchmarks.BuildKernelBenchmark;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class SpriteOptimizationKernelsTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void verificationMatchesJvmUnderCollection(BuildType buildType) throws Exception {
        Path classes = BuildKernelBenchmark.compile(temporary, "SpriteOptimizationKernels");
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "SpriteOptimizationKernels", "verify"),
                Duration.ofSeconds(60));
        assertEquals(0, expected.exitCode(), expected.text());
        var result = ProcessHarness.behavioralBuilder()
                .classpath(classes)
                .mainClass("SpriteOptimizationKernels")
                .buildRoot(temporary.resolve("out"))
                .buildType(buildType)
                .cmakeBuildArgs("--parallel", "2")
                .timeout(Duration.ofMinutes(5))
                .build();
        assertEquals(expected, ProcessHarness.run(temporary,
                List.of(result.executable().toString(), "verify"), Duration.ofSeconds(90),
                Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
