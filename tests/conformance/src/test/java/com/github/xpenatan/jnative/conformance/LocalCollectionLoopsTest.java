package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.*;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.StackTraceMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class LocalCollectionLoopsTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void localLoopsKeepJavaOrderingAndIdentity(BuildType buildType) throws Exception {
        Path source = temporary.resolve("LocalCollectionLoops.java");
        try(var input = getClass().getResourceAsStream("/fixtures/LocalCollectionLoops.java")) {
            assertNotNull(input);
            Files.copy(input, source);
        }
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 17);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "LocalCollectionLoops"), Duration.ofSeconds(45));
        assertEquals(new ProcessHarness.Output(0, "collections-ok\n"), expected);
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass("LocalCollectionLoops")
                .stackTraces(StackTraceMode.NONE).buildRoot(temporary.resolve("out")).buildType(buildType);
        var generated = builder.generate();
        Path directory = generated.request().generatedSourcesDirectory();
        String cpp = Files.readString(directory.resolve("java_inline.hpp"))
                + Files.readString(directory.resolve("classes/LocalCollectionLoops.cpp"));
        assertTrue(body(cpp, "read").contains("ReadOnlyEntryCursor<"), body(cpp, "read"));
        assertTrue(body(cpp, "walk").contains("LocalEntryCursor<"), body(cpp, "walk"));
        assertTrue(body(cpp, "walk").contains(".advance("));
        assertFalse(body(cpp, "walk").contains("entrySet("), body(cpp, "walk"));
        assertTrue(body(cpp, "first").contains("HashMap_Entries"), body(cpp, "first"));
        assertTrue(body(cpp, "first").contains("LocalEntryCursor<"), body(cpp, "first"));
        for(String name : List.of("escape", "alias", "removeFirst")) {
            assertFalse(body(cpp, name).contains("LocalEntryCursor<"), name);
        }
        assertTrue(body(cpp, "append").contains("repeat_list_append("), body(cpp, "append"));
        assertTrue(body(cpp, "fresh").contains("repeated_append_capacity("), body(cpp, "fresh"));
        assertFalse(body(cpp, "append").contains("repeated_append_capacity("));
        assertTrue(body(cpp, "literals").contains("repeat_list_append("), body(cpp, "literals"));
        assertFalse(body(cpp, "different").contains("repeat_list_append("));
        var result = builder.compile(generated);
        assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                Duration.ofSeconds(60), Map.of("JNATIVE_GC_INTERVAL", "1")));
    }

    private static String body(String cpp, String name) {
        var definition = Pattern.compile("(?m)^\\S[^\\n]* LocalCollectionLoops::(?:inline_)?" + Pattern.quote(name)
                + "\\(").matcher(cpp);
        assertTrue(definition.find(), name);
        return cpp.substring(definition.start(), cpp.indexOf("\n}", definition.end()));
    }
}
