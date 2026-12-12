package com.github.xpenatan.jnative.conformance;

import com.github.xpenatan.jnative.BuildType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class IndexedBufferLoopsTest {
    @TempDir Path temporary;

    @Test
    void rangesAndFallbacksMatchJavaIncludingPartialWrites() throws Exception {
        var bodies = ProcessHarness.compareLoopFixture(temporary, "IndexedBufferLoops");
        for (String name : List.of("write", "fill", "sum")) {
            String body = bodies.get(name);
            assertTrue(body.contains("buffer_detail::indexed_data<"), body);
            assertTrue(body.contains("loop_safepoints.poll()"), body);
            assertTrue(body.contains("platform_"), body);
        }
        assertFalse(bodies.get("changing").contains("indexed_data<"));
        for (String name : List.of("sumInts", "sumWrapped")) {
            String body = bodies.get(name);
            assertTrue(body.contains("::jnative::sum_float_as_int("), body);
            assertTrue(body.contains("loop_safepoints.poll()"), body);
            assertTrue(body.contains("platform_FloatBuffer_get_"), body);
        }
        for (String name : List.of("sumLongs", "withSideEffect"))
            assertFalse(bodies.get(name).contains("sum_float_as_int("), bodies.get(name));
    }

    @Test
    void aConcurrentLimitChangeRetainsScalarChecks() throws Exception {
        Path source = temporary.resolve("ConcurrentBuffer.java");
        Files.writeString(source, """
                import java.nio.ByteBuffer;
                public class ConcurrentBuffer {
                    static void fill(ByteBuffer target, int length) {
                        for (int i = 0; i < length; ++i) target.put(i, (byte) i);
                    }
                    public static void main(String[] args) throws InterruptedException {
                        ByteBuffer target = ByteBuffer.allocateDirect(128);
                        Thread worker = new Thread(() -> target.limit(1));
                        worker.start();
                        fill(target, 128);
                        worker.join();
                    }
                }
                """);
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 17);
        var generated = ProcessHarness.behavioralBuilder().classpath(classes).mainClass("ConcurrentBuffer")
                .buildRoot(temporary.resolve("out")).buildType(BuildType.RELEASE).generate();
        var body = ProcessHarness.generatedMethodBodies(generated.request().generatedSourcesDirectory(),
                "ConcurrentBuffer").get("fill");
        assertFalse(body.contains("indexed_data<"), body);
        assertTrue(body.contains("platform_ByteBuffer_put_"), body);
    }
}
