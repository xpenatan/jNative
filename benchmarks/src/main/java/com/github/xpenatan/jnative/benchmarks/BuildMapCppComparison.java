package com.github.xpenatan.jnative.benchmarks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** Builds C++ counterparts separately without overwriting saved Java-tool baselines. */
public final class BuildMapCppComparison {
    public static void main(String[] args) throws Exception {
        if ((args.length != 4 && args.length != 5) || !args[3].matches("[a-zA-Z0-9_-]+"))
            throw new IllegalArgumentException("Expected source, build directory, generator, new run name and optional suite");
        ComparisonSuite suite = ComparisonSuite.named(args.length == 5 ? args[4] : "map-probe");
        build(Path.of(args[0]), Path.of(args[1]).resolve(args[3]), args[2], suite);
    }

    static Path build(Path source, Path directory, String generator, ComparisonSuite definition) throws Exception {
        String suite = definition.id();
        String target = definition.cppTarget();
        Path root = directory.toAbsolutePath().getParent();
        Files.createDirectories(root);
        Path output = Files.createDirectory(directory.toAbsolutePath());
        Files.copy(source, output.resolve("probe.cpp"));
        Files.writeString(output.resolve("CMakeLists.txt"), """
                cmake_minimum_required(VERSION 3.24)
                project(%1$s CXX)
                # Match Java and jn_project.cmake. A fused multiply-add can
                # change the bits of a matrix or vertex after one iteration.
                if(MSVC)
                    add_compile_options(/O2 /Ob3 /fp:strict)
                else()
                    add_compile_options(-O3 -fno-fast-math -ffp-contract=off)
                endif()
                add_executable(%1$s probe.cpp)
                target_compile_features(%1$s PRIVATE cxx_std_17)
                set_property(TARGET %1$s PROPERTY INTERPROCEDURAL_OPTIMIZATION TRUE)
                """.formatted(target));
        if(suite.equals("lifecycle")) Files.writeString(output.resolve("CMakeLists.txt"), """
                find_package(Threads REQUIRED)
                target_link_libraries(lifecycle_cpp PRIVATE Threads::Threads)
                """, StandardOpenOption.APPEND);
        if(suite.equals("runtime-cost")) Files.writeString(output.resolve("CMakeLists.txt"), """
                add_executable(runtime_cost_atomic_cpp probe.cpp)
                target_compile_features(runtime_cost_atomic_cpp PRIVATE cxx_std_17)
                target_compile_definitions(runtime_cost_atomic_cpp PRIVATE ATOMIC_PAYLOAD)
                set_property(TARGET runtime_cost_atomic_cpp PROPERTY INTERPROCEDURAL_OPTIMIZATION TRUE)
                """, StandardOpenOption.APPEND);
        boolean tunedLists = suite.equals("general") && Boolean.getBoolean("jnative.comparison.cppTuning");
        if(tunedLists) {
            appendCandidate(output, "general_stack_cpp", "JNATIVE_LIST_STACK");
            appendCandidate(output, "general_small_cpp", "JNATIVE_LIST_SMALL");
            appendCandidate(output, "general_small32_cpp", "JNATIVE_LIST_SMALL JNATIVE_LIST_INLINE_CAPACITY=32");
        }
        if(suite.equals("map-growth"))
            appendCandidate(output, "map_growth_value_cpp", "JNATIVE_MAP_VALUES");
        Path nativeOutput = output.resolve("native");
        BuildLookupComparisons.run(output, List.of("cmake", "-S", output.toString(), "-B", nativeOutput.toString(),
                "-G", generator, "-DCMAKE_BUILD_TYPE=Release"), 120);
        BuildLookupComparisons.run(output, List.of("cmake", "--build", nativeOutput.toString(), "--config", "Release",
                "--parallel", "2"), 120);
        if(tunedLists) {
            for (String candidate : List.of("general_stack_cpp", "general_small_cpp", "general_small32_cpp"))
                BuildLookupComparisons.run(output, List.of(executable(nativeOutput, candidate).toString(), "--verify-list"), 60);
            System.out.println("All native list candidates pass element, boundary and move-ownership verification.");
        }
        System.out.println("C++ probe build: " + nativeOutput);
        return executable(nativeOutput, target);
    }

    static Path executable(Path build, String target) {
        String name = System.getProperty("os.name").startsWith("Windows") ? target + ".exe" : target;
        for (Path directory : List.of(build.resolve("Release"), build)) {
            Path binary = directory.resolve(name);
            if (Files.isRegularFile(binary)) return binary;
        }
        throw new IllegalStateException("Missing C++ executable " + name + " in " + build);
    }

    private static void appendCandidate(Path output, String target, String definition) throws Exception {
        Files.writeString(output.resolve("CMakeLists.txt"), """
                add_executable(%1$s probe.cpp)
                target_compile_features(%1$s PRIVATE cxx_std_17)
                target_compile_definitions(%1$s PRIVATE %2$s)
                set_property(TARGET %1$s PROPERTY INTERPROCEDURAL_OPTIMIZATION TRUE)
                """.formatted(target, definition), StandardOpenOption.APPEND);
    }
}
