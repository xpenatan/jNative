package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.benchmarks.BuildKernelBenchmark;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FloatConversionKernelsTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @EnumSource(value = BuildType.class, names = {"DEBUG", "RELEASE"})
    void verificationMatchesJvm(BuildType buildType) throws Exception {
        Path classes = BuildKernelBenchmark.compile(temporary, "FloatConversionKernels");
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "FloatConversionKernels", "verify"),
                Duration.ofSeconds(60));
        assertEquals(0, expected.exitCode(), expected.text());
        var result = ProcessHarness.behavioralBuilder()
                .classpath(classes)
                .mainClass("FloatConversionKernels")
                .buildRoot(temporary.resolve("out"))
                .buildType(buildType)
                .cmakeBuildArgs("--parallel", "2")
                .timeout(Duration.ofMinutes(5))
                .build();
        assertEquals(expected, ProcessHarness.run(temporary,
                List.of(result.executable().toString(), "verify"), Duration.ofSeconds(90)));
    }
}
