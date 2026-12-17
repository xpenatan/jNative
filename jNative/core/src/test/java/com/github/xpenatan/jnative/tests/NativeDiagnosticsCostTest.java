package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.benchmarks.BuildKernelBenchmark;
import com.github.xpenatan.jnative.benchmarks.DiagnosticsBenchmark;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeDiagnosticsCostTest {
    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path temporary;

    @Test
    void diagnosticPresetsProduceWorkingExecutablesAndArchives() throws Exception {
        Path classes = BuildKernelBenchmark.compile(temporary, "DiagnosticsCost");
        for (String preset : DiagnosticsBenchmark.PRESETS) {
            var built = DiagnosticsBenchmark.build(classes, temporary, preset);
            var actual = ProcessHarness.run(temporary, List.of(built.executable().toString()), Duration.ofSeconds(30));
            assertEquals(new ProcessHarness.Output(0, "7\n"), actual, preset);
            assertTrue(Files.size(built.diagnostics().sources()) > 0, preset);
            assertTrue(Files.size(DiagnosticsBenchmark.symbols(built)) > 0, preset);
        }
    }
}
