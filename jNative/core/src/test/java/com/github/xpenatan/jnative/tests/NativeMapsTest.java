package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.BuildType;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

class NativeMapsTest {
    @TempDir Path temporary;

    @Test
    void mapGrowthAcrossAllocationAndCollectionBoundaries() throws Exception {
        Path classes = ProcessHarness.compileProgram(temporary, "MapGrowth", 17);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "MapGrowth"), Duration.ofSeconds(30));
        assertEquals(0, expected.exitCode(), expected.text());
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass("MapGrowth")
                .buildRoot(temporary.resolve("out")).buildType(BuildType.RELEASE).timeout(Duration.ofMinutes(5));
        var generation = builder.generate();
        String hash = ProcessHarness.generatedClassSource(generation.request().generatedSourcesDirectory(), "java/util/HashMap");
        assertEquals(4, hash.lines().filter(line -> line.contains("make_declared_callback(")).count(), hash);
        assertTrue(hash.contains("::jnative::make_factory_callback<"));
        assertTrue(hash.contains("instance->initialize("));
        var result = builder.compile(generation);
        assertTrue(Files.readString(temporary.resolve("out/native/jnative-sources.cmake"))
                .contains("set(JNATIVE_SINGLE_MUTATOR ON)"));
        for(String interval : List.of("1", "37", "100000")) {
            assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                    Duration.ofSeconds(90), Map.of("JNATIVE_GC_INTERVAL", interval)), interval);
        }
        // Only the detached entry and its own key/value should survive.
        // Allow for the argument strings and cached integer differences.
        long singleton = survivors(result.executable(), 1, 0);
        for(int index : List.of(0, 1024, 2047))
            assertTrue(survivors(result.executable(), 2048, index) <= singleton + 8,
                    "Detached entry retained the order chain at " + index);
    }

    private long survivors(Path executable, int size, int index) throws Exception {
        var output = ProcessHarness.run(temporary,
                List.of(executable.toString(), Integer.toString(size), Integer.toString(index)),
                Duration.ofSeconds(30), Map.of("JNATIVE_STATS", "1"));
        assertEquals(0, output.exitCode(), output.text());
        var match = Pattern.compile(" live_objects=(\\d+)").matcher(output.text());
        assertTrue(match.find(), output.text());
        return Long.parseLong(match.group(1));
    }

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void mapsPreserveManagedEntriesCallbacksAndCollection(BuildType buildType) throws Exception {
        Path classes = ProcessHarness.compileProgram(temporary, "NativeMaps", 25);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "NativeMaps"), Duration.ofSeconds(90));
        assertEquals(new ProcessHarness.Output(0, "maps-ok\n"), expected);
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass("NativeMaps")
                .buildRoot(temporary.resolve("out")).buildType(buildType)
                .cmakeDefine("CMAKE_CXX_STANDARD", buildType == BuildType.DEBUG ? "11" : "17")
                .cmakeDefine("CMAKE_CXX_STANDARD_REQUIRED", "ON")
                .cmakeDefine("CMAKE_CXX_EXTENSIONS", "OFF")
                .cmakeDefine("JNATIVE_FEATURES", buildType == BuildType.DEBUG ? "PORTABLE" : "AUTO").timeout(Duration.ofMinutes(5));
        var generation = builder.generate();
        Path generated = generation.request().generatedSourcesDirectory();
        String hash = Files.readString(generated.resolve("classes/java.util.HashMap.cpp"));
        String tree = Files.readString(generated.resolve("classes/java.util.TreeMap.cpp"));
        for(String helper : List.of("hashmap_capacity", "hashmap_lookup", "hashmap_put", "hashmap_remove", "hashmap_clear"))
            assertTrue(hash.contains("::jnative::" + helper + "("), helper);
        for(String helper : List.of("treemap_find", "treemap_put", "treemap_remove", "treemap_higher", "treemap_extreme", "treemap_clear"))
            assertTrue(tree.contains("::jnative::" + helper + "("), helper);
        assertTrue(hash.contains("BoundNativeFieldAccess<"));
        assertTrue(hash.contains("using HashMapFields = ::generated::java::util::HashMap;"), hash);
        assertTrue(hash.contains("BoundNativeFieldAccess<HashMapFields, decltype(HashMapFields::buckets)"), hash);
        assertTrue(hash.contains("::jnative::hashmap_remove(\n"), hash);
        assertFalse(hash.replaceAll("\\s+", " ").contains("switch (receiver->type_id()) { default: return false; }"), hash);
        assertTrue(hash.contains("HashMap::lookup("), hash);
        assertFalse(hash.contains("make_declared_callback("), hash);
        assertTrue(hash.contains("make_runtime_callback("), hash);
        assertTrue(hash.contains("case ::generated::NativeMaps_FlatKey::class_id:"), hash);
        assertTrue(hash.contains("case ::generated::NativeMaps_CollectingEquality::class_id:"), hash);
        assertTrue(hash.contains("case ::generated::NativeMaps_9::class_id:"), hash);
        assertFalse(hash.contains("case ::generated::NativeMaps_HashProbe::class_id:"), hash);
        int inherited = hash.indexOf("case ::generated::NativeMaps_InheritedIdentity::class_id:");
        assertTrue(inherited >= 0, hash);
        assertTrue(hash.startsWith("return ::jnative::try_object_hash", hash.indexOf("return ", inherited)), hash);
        assertTrue(hash.contains("default: return receiver->type_id() == 0 && ::jnative::try_object_hash"), hash);
        assertFalse(hash.contains("::jnative::hashmap_find("), hash);
        assertTrue(tree.contains("BoundNativeFieldAccess<"));
        assertFalse(hash.contains("+[]"), hash);
        assertFalse(tree.contains("+[]"), tree);
        assertFalse(hash.contains("advanceBucket"));
        assertTrue(Files.readString(temporary.resolve("out/native/jnative-sources.cmake"))
                .contains("set(JNATIVE_SINGLE_MUTATOR OFF)"));
        var result = builder.compile(generation);
        assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                Duration.ofSeconds(120), Map.of("JNATIVE_GC_INTERVAL", "1")));
        assertEquals(new ProcessHarness.Output(0, "map-hooks-ok\n"),
                ProcessHarness.run(temporary, List.of(result.executable().toString(), "hooks"),
                        Duration.ofSeconds(90), Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
