package com.github.xpenatan.jnative.conformance;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class BenchmarkCalibrationTest {
    private final BenchmarkCalibration policy = new BenchmarkCalibration(
            true, 100_000_000, 2_000_000_000, 64L * 1024 * 1024, 6, 0);

    @Test
    void boundedSamplesUseTheSameBatchForEveryImplementation() {
        assertEquals(1, policy.batchSize(10_000, 16_000_000));
        var configuration = new Properties();
        configuration.setProperty("calibration.maxBatchMillis", "120000");
        var extended = BenchmarkCalibration.from(configuration);
        assertEquals(1, extended.batchSize(100_000_000, 500_000_000));
        assertEquals(5, extended.batchSize(25_000_000, 200_000_000));
        assertEquals(51, extended.batchSize(10_000, 2_000_000_000));
        assertEquals(5000, extended.batchSize(10_000, 16_000_000));
        assertEquals(646, extended.processTimeoutSeconds(5));
        assertArrayEquals(new double[]{6, 15}, BenchmarkScores.measurements(new double[]{1, 2, 3, 4, 5, 6}, 3));
        assertThrows(IllegalArgumentException.class, () -> BenchmarkScores.measurements(new double[]{1, 2, 3}, 2));
        // A slow comparator can need more than two minutes of matching
        // work before the fastest implementation reaches the 100 ms floor.
        configuration.setProperty("calibration.maxBatchMillis", "300000");
        var asymmetric = BenchmarkCalibration.from(configuration);
        assertEquals(148, asymmetric.batchSize(850_000, 1_700_000_000));
        assertEquals(1546, asymmetric.processTimeoutSeconds(5));
        configuration.setProperty("calibration.maxBatchMillis", "300001");
        assertThrows(IllegalArgumentException.class, () -> BenchmarkCalibration.from(configuration));
    }

    @Test
    void collectionRequestsAndWorkerMessagesHaveSeparateLimits() {
        assertEquals(1024, policy.limit("lifecycle", "gc-live", 64).rounds());
        assertEquals(1024, policy.limit("lifecycle", "gc-churn", 1024).rounds());
        var limit = policy.limit("lifecycle", "worker-handoff", 1024);
        assertTrue(1024L * limit.rounds() < Integer.MAX_VALUE);
        assertEquals(BenchmarkCalibration.MAXIMUM_ROUNDS, policy.limit("lifecycle", "worker-start", 64).rounds());
    }

    @Test
    void fastestImplementationDeterminesSharedWorkAndGrowthIsBounded() {
        var decision = policy.next(100, 1_000, 4_000,
                policy.limit("general", "search-prefix", 16));
        assertTrue(decision.repeat());
        assertEquals(1600, decision.rounds());
        assertEquals("duration-calibration", decision.reason());
    }

    @Test
    void allImplementationsMustReachTargetWithoutExceedingSlowestBudget() {
        var ready = policy.next(1000, 120_000_000, 1_900_000_000,
                policy.limit("general", "arithmetic", 256));
        assertFalse(ready.repeat());
        assertEquals(1000, ready.rounds());
        assertEquals("target-reached", ready.reason());
        var tooSlow = policy.next(1000, 120_000_000, 4_000_000_000L,
                policy.limit("general", "arithmetic", 256));
        assertTrue(tooSlow.repeat());
        assertEquals(425, tooSlow.rounds());
        assertEquals("slow-implementation-limit", tooSlow.reason());
    }

    @Test
    void coldHashInputBudgetCapsRoundsWithoutGrowingAllSetupIndefinitely() {
        var limit = policy.limit("general", "hash-cold", 4096);
        assertTrue(limit.rounds() < 10_000);
        var grow = policy.next(1000, 1_000_000, 2_000_000, limit);
        assertEquals(limit.rounds(), grow.rounds());
        assertEquals("setup-memory-limit", grow.reason());
        var stop = policy.next(limit.rounds(), 8_000_000, 16_000_000, limit);
        assertFalse(stop.repeat());
        assertEquals("setup-memory-limit", stop.reason());
    }

    @Test
    void extremeImplementationGapIsExplicitInsteadOfAssigningDifferentRounds() {
        var decision = policy.next(1000, 10_000_000, 2_000_000_000,
                policy.limit("general", "search-prefix", 4096));
        assertFalse(decision.repeat());
        assertEquals(1000, decision.rounds());
        assertEquals("slow-implementation-limit", decision.reason());
    }

    @Test
    void longRunsKeepTheTimingFloorAndAllowForWarmups() {
        var settings = new Properties();
        var defaults = BenchmarkCalibration.from(settings);
        assertEquals(2_000_000_000L, defaults.maximumNanos());
        assertEquals(120, defaults.processTimeoutSeconds(5));
        settings.setProperty("calibration.maxSampleMillis", "30000");
        var extended = BenchmarkCalibration.from(settings);
        assertEquals(defaults.targetNanos(), extended.targetNanos());
        assertEquals(280, extended.processTimeoutSeconds(5));
        var limit = extended.limit("allocation", "reference-array", 4096);
        var increase = extended.next(1_000_000, 10_000_000, 1_600_000_000, limit);
        assertEquals(12_000_000, increase.rounds());
        assertFalse(extended.next(increase.rounds(), 120_000_000, 19_200_000_000L, limit).repeat());
        settings.setProperty("calibration.maxSampleMillis", "30001");
        assertThrows(IllegalArgumentException.class, () -> BenchmarkCalibration.from(settings));
    }

    @Test
    void invalidDurationsAndSettingsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> policy.next(1, 0, 1, new BenchmarkCalibration.Limit(1, "test")));
        assertThrows(IllegalArgumentException.class, () -> policy.next(1, Double.NaN, 1, new BenchmarkCalibration.Limit(1, "test")));
        assertThrows(IllegalArgumentException.class,
                () -> new BenchmarkCalibration(true, 100_000_000, 1_000_000, 1024 * 1024, 6, 0));
        var invalid = new Properties();
        invalid.setProperty("calibration.enabled", "yes");
        assertThrows(IllegalArgumentException.class, () -> BenchmarkCalibration.from(invalid));
    }

    @Test
    void legacyConfigurationsKeepTheirRoundCountsUnlessCalibrationIsEnabled() {
        var defaults = BenchmarkCalibration.from(new Properties());
        assertFalse(defaults.enabled());
        assertEquals(100_000_000, defaults.targetNanos());
        assertEquals(6, defaults.maximumAttempts());
    }

    @Test
    void pilotAndMeasurementProtocolRejectDifferentWorkCountsAndMissingSamples() throws Exception {
        String valid = "BENCH,arithmetic,256,1000,120000000,42\n";
        var sample = BenchmarkScores.parseOutput(valid, "arithmetic", 256, 1000, 1).getFirst();
        assertEquals(120_000_000, sample.nanos());
        assertEquals("42", sample.checksum());
        assertThrows(IOException.class, () -> BenchmarkScores.parseOutput(valid, "arithmetic", 256, 2000, 1));
        assertThrows(IOException.class, () -> BenchmarkScores.parseOutput(valid, "arithmetic", 16, 1000, 1));
        assertThrows(IOException.class, () -> BenchmarkScores.parseOutput(valid, "arithmetic", 256, 1000, 3));
        assertThrows(IOException.class, () -> BenchmarkScores.parseOutput(valid + valid, "arithmetic", 256, 1000, 1));
    }

    @Test
    void onlyCorrectnessChecksCanUseSamplesShorterThanAClockTick() throws IOException {
        assertEquals("42", BenchmarkScores.parseChecksums("BENCH,arithmetic,256,1000,0,42\n",
                "arithmetic", 256, 1000, 1).getFirst());
        assertThrows(IOException.class, () -> BenchmarkScores.parseChecksums("BENCH,arithmetic,256,1000,-1,42\n",
                "arithmetic", 256, 1000, 1));
    }

    @Test
    void nonpositiveAndMalformedPilotTimesCannotChooseRoundCounts() {
        assertThrows(IOException.class,
                () -> BenchmarkScores.parseOutput("BENCH,arithmetic,256,1000,0,42\n", "arithmetic", 256, 1000, 1));
        assertThrows(IOException.class,
                () -> BenchmarkScores.parseOutput("BENCH,arithmetic,256,1000,invalid,42\n", "arithmetic", 256, 1000, 1));
    }
}
