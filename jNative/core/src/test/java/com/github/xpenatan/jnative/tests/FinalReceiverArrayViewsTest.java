package com.github.xpenatan.jnative.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.github.xpenatan.jnative.BuildType;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class FinalReceiverArrayViewsTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void guardedReferencesPreserveChecksMutationAndCollection(BuildType buildType) throws Exception {
        Path classes = ProcessHarness.compileProgram(temporary, "FinalReceiverArrayViews", 25);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "FinalReceiverArrayViews"),
                Duration.ofSeconds(60));
        assertEquals(0, expected.exitCode(), expected.text());
        var builder = ProcessHarness.behavioralBuilder().classpath(classes)
                .mainClass("FinalReceiverArrayViews").buildRoot(temporary.resolve("out"))
                .buildType(buildType).cmakeBuildArgs("--parallel", "2").timeout(Duration.ofMinutes(5));
        var generated = builder.generate();
        var methods = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(),
                "FinalReceiverArrayViews");
        String cpp = String.join("\n", methods.values());
        assertTrue(cpp.contains("ReferenceArrayView rows_elements"), cpp);
        assertTrue(cpp.contains("input_elements.get_unchecked("), cpp);
        assertTrue(cpp.contains("rows_elements.get_unchecked("), cpp);
        assertTrue(cpp.contains("TABLE_elements.get_unchecked("), cpp);
        assertTrue(cpp.contains("chunk_end"), cpp);
        var result = builder.compile(generated);
        assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                Duration.ofSeconds(120), Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
