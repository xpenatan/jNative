package com.github.xpenatan.jnative.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.github.xpenatan.jnative.BuildType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ArrayListAppendTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void appendPreservesGrowthIterationAndSubclassDispatch(BuildType buildType) throws Exception {
        Path source = temporary.resolve("Append.java");
        Files.writeString(source, """
                import java.util.ArrayList;
                import java.util.ConcurrentModificationException;
                import java.util.List;
                public class Append {
                    static class Indexed extends ArrayList<String> {
                        int indexed;
                        int appended;
                        @Override public boolean add(String value) {
                            appended++;
                            return super.add(value);
                        }
                        @Override public void add(int index, String value) {
                            indexed++;
                            super.add(index, value);
                        }
                    }
                    static void repeat(ArrayList<String> list, int count) {
                        for(int i = 0; i < count; i++) list.add("same");
                    }
                    static void check(ArrayList<String> list) {
                        List<String> view = list;
                        for (int i = 0; i < 80; i++) {
                            if (!view.add(i % 7 == 0 ? null : "value" + i)) throw new AssertionError();
                            if (i % 13 == 0) System.gc();
                        }
                        long sum = 0;
                        for (String value : view) sum += value == null ? 1 : value.length();
                        var iterator = view.iterator();
                        view.add("last");
                        try { iterator.next(); throw new AssertionError(); }
                        catch (ConcurrentModificationException expected) { sum++; }
                        list.trimToSize();
                        list.ensureCapacity(150);
                        view.add(null);
                        view.add(0, "first");
                        System.gc();
                        System.out.println(sum + ":" + view.size() + ":" + view.get(0) + ":" + view.get(81));
                        view.clear();
                        view.add("again");
                        System.gc();
                        System.out.println(view.get(0));
                    }
                    static void growth() {
                        var list = new ArrayList<Object>(17);
                        Object marker = new Object();
                        for (int i = 0; i < 4100; ++i) list.add(i % 5 == 0 ? null : marker);
                        list.ensureCapacity(9000);
                        list.add(4096, marker);
                        list.remove(4096);
                        System.gc();
                        for (int i = 0; i < list.size(); ++i) {
                            if (list.get(i) != (i % 5 == 0 ? null : marker)) throw new AssertionError();
                        }
                        System.out.println(list.size());
                    }
                    public static void main(String[] args) {
                        var empty = new ArrayList<String>();
                        var zero = new ArrayList<String>(0);
                        var untouched = empty.iterator();
                        empty.ensureCapacity(10);
                        zero.add("first");
                        System.gc();
                        if(untouched.hasNext() || !empty.isEmpty()) throw new AssertionError();
                        empty.add("other");
                        if(!"first".equals(zero.get(0))) throw new AssertionError();
                        var explicit = new ArrayList<String>(0);
                        var invalidated = explicit.iterator();
                        explicit.ensureCapacity(1);
                        try { invalidated.next(); throw new AssertionError(); }
                        catch (ConcurrentModificationException expected) {}
                        check(new ArrayList<>());
                        check(new ArrayList<>(0));
                        check(new ArrayList<>(1));
                        growth();
                        Indexed list = new Indexed();
                        check(list);
                        int before = list.appended;
                        repeat(list, 129);
                        if(list.appended != before + 129) throw new AssertionError();
                        System.out.println(list.indexed);
                    }
                }
                """);
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 25);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "Append"), Duration.ofSeconds(30));
        assertEquals(0, expected.exitCode(), expected.text());
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass("Append")
                .buildRoot(temporary.resolve("out")).buildType(buildType);
        var generated = builder.generate();
        Path directory = generated.request().generatedSourcesDirectory();
        var bodies = ProcessHarness.generatedMethodBodies(directory, "Append");
        assertTrue(bodies.containsKey("repeat"));
        assertFalse(bodies.values().stream().anyMatch(body -> body.contains("repeat_list_append(")),
                "The subclass can observe every add");
        var result = builder.compile(generated);
        assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                Duration.ofSeconds(60), Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
