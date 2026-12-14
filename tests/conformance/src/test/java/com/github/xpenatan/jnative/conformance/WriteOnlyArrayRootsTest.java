package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteOnlyArrayRootsTest {
    @Test
    void reuseOnlyWhenEarlierArraysAreUnobservable(@TempDir Path temporary) throws Exception {
        var bodies = ProcessHarness.compareLoopFixture(temporary, "LocalArrayReuse");
        assertTrue(Files.readString(temporary.resolve("out/native/jnative-sources.cmake"))
                .contains("set(JNATIVE_OWNED_REFERENCE_ARRAYS ON)"));
        for(String name : List.of("numbers", "references", "local")) {
            assertTrue(bodies.get(name).contains("::jnative::LocalArray<"), bodies.get(name));
        }
        assertTrue(bodies.get("numbers").contains("::sink.set("));
        assertTrue(bodies.get("references").contains("::sink.set("));
        assertTrue(bodies.get("local").contains("LocalArray<-1>"));
        for(String name : List.of("alias", "observed", "published", "identity", "callback", "merged", "varying")) {
            assertFalse(bodies.get(name).contains("::jnative::LocalArray<"), bodies.get(name));
        }
    }

    @Test
    void keepPublicationAcrossInheritedReadsAndRejectEscapingAliases(@TempDir Path temporary) throws Exception {
        var bodies = ProcessHarness.compareLoopFixture(temporary, "WriteOnlyArrayRoots");
        String publish = bodies.get("publish");
        assertTrue(publish.contains("::jnative::new_confined_array<std::int32_t>"), publish);
        assertTrue(publish.contains("::sink.set("), publish);
        assertTrue(bodies.get("copied").contains("::jnative::new_confined_array<std::int32_t>"), bodies.get("copied"));
        assertTrue(bodies.get("transfer").contains("::sink.set("), bodies.get("transfer"));
        assertTrue(bodies.get("visible").contains("::jnative::new_array("), bodies.get("visible"));
        String inherited = bodies.get("observe");
        assertTrue(inherited.contains("::observed.get(") && inherited.contains("::observed.set("), inherited);
        assertTrue(inherited.contains("::jnative::new_confined_array<std::int32_t>"), inherited);
        assertTrue(bodies.get("expose").contains("::jnative::new_array("), bodies.get("expose"));
        String local = bodies.get("readElements");
        assertTrue(local.contains("::jnative::new_confined_array<std::int32_t>"), local);
        assertTrue(local.contains("::local.set(") && local.contains("::local.get("), local);
        assertTrue(bodies.get("escape").contains("::jnative::new_array("), bodies.get("escape"));
    }

    @Test
    void keepAtomicStorageForReadsFromWorkers(@TempDir Path temporary) throws Exception {
        var bodies = ProcessHarness.compareLoopFixture(temporary, "WorkerArrayRoot");
        assertTrue(Files.readString(temporary.resolve("out/native/jnative-sources.cmake"))
                .contains("set(JNATIVE_OWNED_REFERENCE_ARRAYS OFF)"));
        String body = bodies.get("publish");
        assertTrue(body.contains("::jnative::new_array("), body);
        assertTrue(body.contains("::shared.set("), body);
        assertFalse(body.contains("::jnative::prefix_sum_i32("), body);
    }
}
