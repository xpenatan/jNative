package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PrefixSumLoopsTest {
    @Test
    void scanPreservesOverflowTailsAndLiveLocals(@TempDir Path temporary) throws Exception {
        var bodies = ProcessHarness.compareLoopFixture(temporary, "PrefixSumLoops");
        String scan = bodies.get("scan");
        assertTrue(scan.contains("::jnative::prefix_sum_i32("), scan);
        assertTrue(scan.contains("loop_safepoints.poll()"), scan);
        String observed = bodies.get("observed");
        assertTrue(observed.contains("::external.set(") && observed.contains("::external.get("), observed);
        assertTrue(observed.contains("::jnative::prefix_sum_i32("), observed);
        assertTrue(observed.contains("loop_safepoints.poll()"), observed);
        for (String name : List.of("subtract", "withSideEffect")) {
            String body = bodies.get(name);
            assertFalse(body.contains("prefix_sum_i32("), body);
        }
    }
}
