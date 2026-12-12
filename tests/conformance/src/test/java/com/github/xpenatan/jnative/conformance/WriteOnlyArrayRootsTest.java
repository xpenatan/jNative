package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteOnlyArrayRootsTest {
    @Test
    void keepPublicationAndRejectReadableOrExportedAliases(@TempDir Path temporary) throws Exception {
        var bodies = ProcessHarness.compareLoopFixture(temporary, "WriteOnlyArrayRoots");
        String publish = bodies.get("publish");
        assertTrue(publish.contains("::jnative::new_confined_array<std::int32_t>"), publish);
        assertTrue(publish.contains("::sink.set("), publish);
        assertTrue(bodies.get("observe").contains("::jnative::new_array("), bodies.get("observe"));
        assertTrue(bodies.get("expose").contains("::jnative::new_array("), bodies.get("expose"));
    }
}
