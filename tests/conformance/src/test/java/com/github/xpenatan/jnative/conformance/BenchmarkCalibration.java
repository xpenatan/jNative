package com.github.xpenatan.jnative.conformance;

import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** Chooses identical repeated work for every implementation, with explicit limits. */
record BenchmarkCalibration(boolean enabled, long targetNanos, long maximumNanos,
                            long setupBytes, int maximumAttempts, long batchBudgetNanos) {
    static final int MAXIMUM_ROUNDS = 1_000_000_000;
    static final int MAXIMUM_BATCH = 5000;

    record Limit(int rounds, String reason) {
    }

    record Decision(int rounds, boolean repeat, String reason) {
    }

    BenchmarkCalibration {
        if(targetNanos < 1_000_000 || maximumNanos < targetNanos || maximumNanos > 30_000_000_000L)
            throw new IllegalArgumentException("Calibration requires 1 <= targetMillis <= maxSampleMillis <= 30000");
        if(setupBytes < 1024 * 1024 || setupBytes > 4096L * 1024 * 1024)
            throw new IllegalArgumentException("Calibration maxSetupMiB must be between 1 and 4096");
        if(maximumAttempts < 1 || maximumAttempts > 12)
            throw new IllegalArgumentException("Calibration maxAttempts must be between 1 and 12");
        if(batchBudgetNanos != 0 && (batchBudgetNanos < maximumNanos || batchBudgetNanos > 120_000_000_000L))
            throw new IllegalArgumentException("maxBatchMillis must be zero or between maxSampleMillis and 120000");
    }

    static BenchmarkCalibration from(Properties configuration) {
        String enabled = configuration.getProperty("calibration.enabled", "false");
        if(!enabled.equals("true") && !enabled.equals("false"))
            throw new IllegalArgumentException("calibration.enabled must be true or false");
        return new BenchmarkCalibration(Boolean.parseBoolean(enabled),
                Math.multiplyExact(Long.parseLong(configuration.getProperty("calibration.targetMillis", "100")), 1_000_000),
                Math.multiplyExact(Long.parseLong(configuration.getProperty("calibration.maxSampleMillis", "2000")), 1_000_000),
                Math.multiplyExact(Long.parseLong(configuration.getProperty("calibration.maxSetupMiB", "64")), 1024 * 1024),
                Integer.parseInt(configuration.getProperty("calibration.maxAttempts", "6")),
                Math.multiplyExact(Long.parseLong(configuration.getProperty("calibration.maxBatchMillis", "0")), 1_000_000));
    }

    // A batch repeats complete, independently timed samples. Do not enlarge a
    // cold input, the sequence domain or the number of GC requests per sample.
    int batchSize(double fastestNanos, double slowestNanos) {
        if(batchBudgetNanos == 0 || fastestNanos >= targetNanos) return 1;
        int desired = (int)Math.ceil(1.25 * targetNanos / fastestNanos);
        int affordable = (int)Math.floor(0.85 * batchBudgetNanos / slowestNanos);
        return Math.max(1, Math.min(MAXIMUM_BATCH, Math.min(desired, affordable)));
    }

    long processTimeoutSeconds(int samples) {
        // Every executable runs three warmups before the requested samples.
        // Preserve the normal two-minute timeout and allow for process setup.
        long measured = Math.max(maximumNanos, batchBudgetNanos) * samples;
        return Math.max(120, 40 + TimeUnit.NANOSECONDS.toSeconds(maximumNanos * 3 + measured));
    }

    Limit limit(String suite, String operation, int size) {
        if(size < 1) throw new IllegalArgumentException("Calibration size must be positive");
        // The JVM oracle executes three warm-ups and a check at every pilot size.
        // A C++ traversal has no collector, so its time cannot bound explicit GC requests.
        if(suite.equals("lifecycle") && operation.startsWith("gc-"))
            return new Limit(1024, "collection-request-limit");
        if(suite.equals("lifecycle") && operation.equals("worker-handoff"))
            return new Limit(Math.min(MAXIMUM_ROUNDS, (Integer.MAX_VALUE - 1) / size), "sequence-limit");
        if(suite.equals("general") && operation.equals("hash-cold")) {
            // Round-scaled setup retains distinct strings and their storage. This
            // conservative estimate includes references, headers and UTF-16 data;
            // it is not a bound on the entire JVM/native process or GC heap.
            long bytesPerRound = 160L + 2L * size;
            return new Limit((int)Math.min(MAXIMUM_ROUNDS, Math.max(1, setupBytes / bytesPerRound)),
                    "setup-memory-limit");
        }
        return new Limit(MAXIMUM_ROUNDS, "round-limit");
    }

    Decision next(int rounds, double fastestNanos, double slowestNanos, Limit limit) {
        if(rounds < 1 || limit.rounds() < 1 || !Double.isFinite(fastestNanos)
                || !Double.isFinite(slowestNanos) || fastestNanos <= 0 || slowestNanos < fastestNanos)
            throw new IllegalArgumentException("Invalid calibration pilot measurements");
        if(fastestNanos >= targetNanos && slowestNanos <= maximumNanos)
            return new Decision(rounds, false, "target-reached");

        // Headroom reduces the chance that ordinary measurement variation puts
        // the final process medians just below the requested target.
        long desired = Math.max(1, (long)Math.ceil(rounds * (targetNanos * 1.2 / fastestNanos)));
        long timeLimit = Math.max(1, (long)Math.floor(rounds * (maximumNanos * 0.85 / slowestNanos)));
        long growthLimit = Math.min(MAXIMUM_ROUNDS, (long)rounds * 16);
        long chosen = Math.min(Math.min(desired, timeLimit), Math.min(growthLimit, limit.rounds()));
        String reason = timeLimit < desired && timeLimit <= limit.rounds() ? "slow-implementation-limit"
                : limit.rounds() < desired ? limit.reason() : "duration-calibration";
        int next = (int)Math.max(1, chosen);
        if(next == rounds || slowestNanos <= maximumNanos && next < rounds)
            return new Decision(rounds, false, reason);
        return new Decision(next, true, reason);
    }
}
