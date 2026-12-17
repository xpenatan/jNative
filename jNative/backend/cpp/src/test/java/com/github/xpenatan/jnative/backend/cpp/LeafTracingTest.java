package com.github.xpenatan.jnative.backend.cpp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.NativeBuildRequest;
import com.github.xpenatan.jnative.compiler.BytecodeCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LeafTracingTest {
    @Test
    void onlyFinalObjectsWithoutOutgoingEdgesSkipTheTraceQueue(@TempDir Path directory) throws Exception {
        Path source = directory.resolve("Graph.java");
        Files.writeString(source, """
                final class Point { static Object shared; int x; long y; }
                class Parent { Object value; }
                final class Child extends Parent { int x; }
                final class Container { int[] values; }
                final class Score extends Number {
                    int points;
                    public int intValue() { return points; }
                    public long longValue() { return points; }
                    public double doubleValue() { return points; }
                    public float floatValue() { return points; }
                }
                class Open { int id; }
                public class Graph {
                    public static void main(String[] args) {
                        Point.shared = new Object[] {new Point(), new Parent(), new Child(), new Container(), new Open(), new Score()};
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-g", "-d", directory.toString(), source.toString()));
        var request = new NativeBuildRequest(List.of(directory), "Graph", directory.resolve("out"),
                null, null, "leaf-tracing", BuildType.DEBUG, false);
        var classes = new CppEmitter().emit(new BytecodeCompiler().compile(request), request);
        String leaf = "Object::set_plain_leaf_type_id(class_id)";
        assertTrue(classes.get("classes/Point.hpp").contains(leaf));
        String main = classes.get("classes/Graph.cpp");
        assertTrue(classes.get("classes/Point.hpp").contains("Point() noexcept"));
        assertTrue(main.contains("allocate_shell<::generated::Point>()"), main);
        assertTrue(classes.get("classes/Score.hpp").contains(leaf));
        assertTrue(main.contains("allocate_shell<::generated::Score>()"), main);
        assertTrue(main.contains("allocate<::generated::Child>()"), main);
        assertFalse(main.contains("allocate_shell<::generated::Child>"), main);
        assertTrue(classes.get("classes/Container.hpp").contains("Object::set_plain_type_id(class_id)"));
        for(String name : List.of("Parent", "Child", "Open")) {
            assertTrue(classes.get("classes/" + name + ".hpp").contains("Object::set_type_id(class_id)"), name);
        }
        for(String name : List.of("Parent", "Child", "Container", "Open")) {
            assertFalse(classes.get("classes/" + name + ".hpp").contains(leaf), name);
        }
    }
}
