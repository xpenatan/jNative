package com.github.xpenatan.jnative.conformance;

import com.github.xpenatan.jnative.BuildType;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

class NativeMapsTest {
    @TempDir Path temporary;

    @Test
    void mapGrowthAcrossAllocationAndCollectionBoundaries() throws Exception {
        Path source = temporary.resolve("MapGrowth.java");
        try(var input = getClass().getResourceAsStream("/fixtures/MapGrowth.java")) {
            assertNotNull(input);
            Files.copy(input, source);
        }
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 17);
        var expected = ProcessHarness.run(temporary,
                List.of(ProcessHarness.java(), "-cp", classes.toString(), "MapGrowth"), Duration.ofSeconds(30));
        assertEquals(0, expected.exitCode(), expected.text());
        var builder = ProcessHarness.behavioralBuilder().classpath(classes).mainClass("MapGrowth")
                .buildRoot(temporary.resolve("out")).buildType(BuildType.RELEASE).timeout(Duration.ofMinutes(5));
        var generation = builder.generate();
        String hash = ProcessHarness.generatedClassSource(generation.request().generatedSourcesDirectory(), "java/util/HashMap");
        assertTrue(hash.contains("::jnative::try_allocate_shell<"));
        var result = builder.compile(generation);
        assertTrue(Files.readString(temporary.resolve("out/native/jnative-sources.cmake"))
                .contains("set(JNATIVE_SINGLE_MUTATOR ON)"));
        for(String interval : List.of("1", "37", "100000")) {
            assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                    Duration.ofSeconds(90), Map.of("JNATIVE_GC_INTERVAL", interval)), interval);
        }
    }

    @ParameterizedTest
    @EnumSource(BuildType.class)
    void mapsPreserveManagedEntriesCallbacksAndCollection(BuildType buildType) throws Exception {
        Path source = temporary.resolve("NativeMaps.java");
        try(var input = getClass().getResourceAsStream("/fixtures/NativeMaps.java")) {
            assertNotNull(input);
            Files.copy(input, source);
        }
        Path classes = temporary.resolve("classes");
        ProcessHarness.javac(source, classes, 25);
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
        assertTrue(hash.contains("HashMap::lookup("), hash);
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
        var result = builder.compile(generation);
        assertEquals(expected, ProcessHarness.run(temporary, List.of(result.executable().toString()),
                Duration.ofSeconds(120), Map.of("JNATIVE_GC_INTERVAL", "1")));
        assertEquals(new ProcessHarness.Output(0, "map-hooks-ok\n"),
                ProcessHarness.run(temporary, List.of(result.executable().toString(), "hooks"),
                        Duration.ofSeconds(90), Map.of("JNATIVE_GC_INTERVAL", "1")));
    }
}
