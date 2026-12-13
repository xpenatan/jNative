package com.github.xpenatan.jnative.conformance;

import java.util.List;

/** Shared source and bytecode identities for the native builders and the JVM verifier. */
record ComparisonSuite(String id, String fixture, String referenceKey, String cppSource) {
    private static final List<ComparisonSuite> SUITES = List.of(
            new ComparisonSuite("general", "GeneralPerformanceBenchmark", "reference.classes", "general_performance.cpp"),
            new ComparisonSuite("lookup", "LookupIsolation", "reference.lookupClasses", "lookup_isolation.cpp"),
            new ComparisonSuite("map-probe", "MapProbeIsolation", "reference.mapProbeClasses", "map_probe_isolation.cpp"),
            new ComparisonSuite("allocation", "AllocationIsolation", "reference.allocationClasses", "allocation_isolation.cpp"),
            new ComparisonSuite("map-growth", "MapGrowthIsolation", "reference.mapGrowthClasses", "map_growth_isolation.cpp"),
            new ComparisonSuite("map-iteration", "MapIterationIsolation", "reference.mapIterationClasses", "map_iteration_isolation.cpp"),
            new ComparisonSuite("nested-array", "NestedArrayIsolation", "reference.nestedArrayClasses", "nested_array_isolation.cpp"),
            new ComparisonSuite("runtime-cost", "RuntimeCostIsolation", "reference.runtimeCostClasses", "runtime_cost_isolation.cpp"),
            new ComparisonSuite("numeric", "NumericPipelineIsolation", "reference.numericClasses", "numeric_pipeline_isolation.cpp"),
            new ComparisonSuite("transfer", "TransferIsolation", "reference.transferClasses", "transfer_isolation.cpp"),
            new ComparisonSuite("algorithms", "AlgorithmIsolation", "reference.algorithmClasses", "algorithm_isolation.cpp"),
            new ComparisonSuite("access", "AccessIsolation", "reference.accessClasses", "access_isolation.cpp"),
            new ComparisonSuite("lifecycle", "LifecycleIsolation", "reference.lifecycleClasses", "lifecycle_isolation.cpp"),
            new ComparisonSuite("game", "GameLoops", "reference.gameClasses", "game_loops.cpp"),
            new ComparisonSuite("simulation", "SimulationLoops", "reference.simulationClasses", "simulation_loops.cpp"));

    static List<String> ids() {
        return SUITES.stream().map(ComparisonSuite::id).toList();
    }

    static ComparisonSuite named(String id) {
        return SUITES.stream().filter(suite -> suite.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown project comparison suite: " + id));
    }

    static ComparisonSuite forReplay(String id) {
        // Old benchmarkScores configurations also support this Java-only fixture.
        if (id.equals("identity"))
            return new ComparisonSuite(id, "IdentityHashBenchmark", "reference.identityClasses", null);
        return named(id);
    }

    String cppTarget() {
        return id.replace('-', '_') + "_cpp";
    }
}
