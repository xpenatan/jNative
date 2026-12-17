package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.benchmarks.BuildKernelBenchmark;
import com.github.xpenatan.jnative.compiler.PlatformBindings;
import com.github.xpenatan.jnative.compiler.Program;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class NativeArrayKernelsTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void kernelsAndCollectionsMatchJvmUnderCollection(BuildType buildType) throws Exception {
        Path classes = BuildKernelBenchmark.compile(temporary, "NativeArrayKernels");
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "NativeArrayKernels"),
                Duration.ofSeconds(60));
        assertEquals(0, expected.exitCode(), expected.text());
        var builder = ProcessHarness.behavioralBuilder()
                .classpath(classes)
                .mainClass("NativeArrayKernels")
                .buildRoot(temporary.resolve("out"))
                .buildType(buildType)
                .timeout(Duration.ofMinutes(5));
        var generation = builder.generate();
        Path generated = generation.request().generatedSourcesDirectory();
        String fixture = Files.readString(generated.resolve("classes/NativeArrayKernels.cpp"))
                + Files.readString(generated.resolve("classes/java.util.Arrays.cpp"));
        for (String helper : List.of("arrays_fill_z", "arrays_fill_b", "arrays_fill_c",
                "arrays_fill_s", "arrays_fill_i", "arrays_fill_j", "arrays_fill_f",
                "arrays_fill_d", "arrays_fill_reference", "arrays_equals_i", "arrays_hash_i")) {
            assertTrue(fixture.contains("::jnative::" + helper + "("), helper);
        }
        String arrayList = Files.readString(generated.resolve("classes/java.util.ArrayList.cpp"));
        var copy = PlatformBindings.find(new Program.MethodId("java/lang/System", "arraycopy",
                "(Ljava/lang/Object;ILjava/lang/Object;II)V"));
        assertNotNull(copy);
        assertTrue(arrayList.contains(copy.helper().name()), "ArrayList uses the annotated copy helper");
        String platform = ProcessHarness.generatedClassSource(generated, copy.helper().owner());
        assertTrue(platform.contains("::" + copy.binding().symbol() + "("), "Copy helper calls its bound native entry");
        assertTrue(fixture.contains("::jnative::arrays_fill_reference("), "ArrayList uses bound reference fill");
        var result = builder.compile(generation);
        assertEquals(expected, ProcessHarness.run(temporary,
                List.of(result.executable().toString()), Duration.ofSeconds(90),
                Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
