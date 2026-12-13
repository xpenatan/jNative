package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.*;

import com.github.xpenatan.jnative.BuildType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class BoundedCallLoopPollingTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void boundedCallsPreserveChecksInitializationVolatileReadsAndCollection(BuildType buildType) throws Exception {
        Path source = temporary.resolve("BoundedCallLoopPolling.java");
        try (var input = getClass().getResourceAsStream("/fixtures/BoundedCallLoopPolling.java")) {
            assertNotNull(input);
            Files.copy(input, source, StandardCopyOption.REPLACE_EXISTING);
        }
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 25);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "BoundedCallLoopPolling"),
                Duration.ofSeconds(60));
        assertEquals(0, expected.exitCode(), expected.text());
        var builder = ProcessHarness.behavioralBuilder().classpath(classes)
                .mainClass("BoundedCallLoopPolling").buildRoot(temporary.resolve("out"))
                .buildType(buildType).cmakeBuildArgs("--parallel", "2").timeout(Duration.ofMinutes(5));
        var generated = builder.generate();
        var methods = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(),
                "BoundedCallLoopPolling");
        for(String name : List.of("staticLoop", "finalLoop", "virtualLoop", "aliasMutation", "finalMutation", "rowReplacement", "rowRead", "maskedIndex", "guardEffects")) {
            String body = methods.get(name);
            assertTrue(body.contains("++ & 63u"), body);
            assertTrue(body.contains("get_unchecked(") || body.contains("set_unchecked("), body);
            assertTrue(body.contains("chunk_end"), body);
        }
        for(String name : List.of("effectLoop", "dividingLoop", "volatileLoop", "mutableReplacement", "unknownIndex", "changedLimit")) {
            String body = methods.get(name);
            assertTrue(body.contains("++ & 63u"), body);
            assertFalse(body.contains("get_unchecked("), body);
            assertFalse(body.contains("chunk_end"), body);
        }
        assertFalse(methods.get("foreignLoop").contains("poll_budget"));
        String volatileLoop = methods.get("volatileLoop");
        // Lazy loop roots can lower the initial test separately and use do/while.
        // In either spelling, the first volatile load must remain inside the loop.
        int loopStart = volatileLoop.indexOf("do {");
        if (loopStart < 0) loopStart = volatileLoop.indexOf("while (");
        assertTrue(loopStart >= 0, volatileLoop);
        assertTrue(volatileLoop.indexOf("changing.get()") > loopStart, volatileLoop);
        String rows = methods.get("rowReplacement");
        assertTrue(rows.contains("rows_elements.get_unchecked("), rows);
        assertTrue(rows.contains("::jnative::array_get<"), rows);
        String mutate = methods.get("mutate");
        int checked = mutate.indexOf("input_elements.get(index)");
        assertTrue(checked >= 0 && mutate.indexOf("input_elements.set_unchecked(index,") > checked, mutate);
        assertFalse(mutate.contains("get_unchecked("), mutate);
        var compiled = builder.compile(generated);
        assertEquals(expected, ProcessHarness.run(temporary, List.of(compiled.executable().toString()),
                Duration.ofSeconds(120), Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
