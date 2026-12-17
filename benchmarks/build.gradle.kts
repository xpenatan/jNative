plugins {
    java
}

dependencies {
    implementation(project(":jNative:core"))
}

// Compile standalone comparison inputs with the same Java 17 target used by the paired builders.
val hostPrograms = listOf(
    "NativeArrayKernels.java",
    "FloatConversionKernels.java",
    "SpriteOptimizationKernels.java",
    "DiagnosticsCost.java"
)

val compileWorkloads = tasks.register<JavaCompile>("compileWorkloads") {
    description = "Compile standalone comparison inputs for Java 17."
    source(fileTree("src/main/java") {
        include("*.java")
        exclude(hostPrograms)
    })
    classpath = files()
    options.release.set(17)
    destinationDirectory.set(layout.buildDirectory.dir("classes/java/workloads"))
}

tasks.compileJava {
    include("com/**")
    include(hostPrograms)
}

sourceSets.main {
    output.dir(mapOf("builtBy" to compileWorkloads), compileWorkloads.flatMap { it.destinationDirectory })
}

val benchmarkCpp = layout.projectDirectory.dir("src/main/cpp")
val benchmarkGenerator = providers.gradleProperty("benchmarkGenerator").orElse(
    if (System.getProperty("os.name").startsWith("Windows")) "Visual Studio 18 2026" else "Unix Makefiles"
)

tasks.withType<JavaExec>().configureEach {
    group = "benchmark"
    classpath = sourceSets.main.get().runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    systemProperty("jnative.root", rootProject.projectDir.absolutePath)
}

fun JavaExec.configureComparison(suite: String, defaultCases: String, cppTuning: String) {
    mainClass.set("com.github.xpenatan.jnative.benchmarks.ProjectComparison")
    systemProperty("jnative.comparison.platform", providers.gradleProperty("comparisonPlatform").orElse("host").get())
    systemProperty("jnative.androidAbi", providers.gradleProperty("androidAbi").orElse("").get())
    systemProperty("jnative.webBrowser", providers.gradleProperty("webBrowser").orElse("").get())
    systemProperty("jnative.comparison.calibrate", providers.gradleProperty("comparisonCalibrate").orElse("true").get())
    systemProperty("jnative.comparison.targetMillis", providers.gradleProperty("comparisonMinSampleMillis").orElse("100").get())
    systemProperty("jnative.comparison.maxSampleMillis", providers.gradleProperty("comparisonMaxSampleMillis").orElse("2000").get())
    systemProperty("jnative.comparison.maxBatchMillis", providers.gradleProperty("comparisonMaxBatchMillis").orElse("0").get())
    systemProperty("jnative.comparison.maxSetupMiB", providers.gradleProperty("comparisonMaxSetupMiB").orElse("64").get())
    systemProperty("jnative.comparison.cppTuning", cppTuning)
    args(
        providers.gradleProperty("comparisonTools").orElse("").get(),
        layout.buildDirectory.dir("compare").get().asFile.absolutePath,
        providers.gradleProperty("comparisonRun").orElse("").get(),
        suite,
        benchmarkCpp.asFile.absolutePath,
        providers.gradleProperty("comparisonCases").orElse(defaultCases).get(),
        providers.gradleProperty("comparisonProcesses").orElse("3").get(),
        providers.gradleProperty("comparisonBaseline").orElse("").get()
    )
}

tasks.register<JavaExec>("compareImplementations") {
    description = "Compare jNative and standalone C++ on the selected platform, including GraalVM on desktop."
    configureComparison(
        providers.gradleProperty("comparisonSuite").orElse("all").get(),
        ".*",
        providers.gradleProperty("comparisonCppTuning").orElse("true").get()
    )
}

tasks.register<JavaExec>("compareListGrowth") {
    description = "Compare list growth on the selected platform, including tuned C++ and GraalVM on desktop."
    configureComparison("general", "list-grow:.*", "true")
}

tasks.register<JavaExec>("listComparisonCases") {
    description = "List every project-owned benchmark operation, input size and default round count without native builds."
    mainClass.set("com.github.xpenatan.jnative.benchmarks.ProjectComparison")
    args("--list")
}

tasks.register<JavaExec>("reportComparison") {
    description = "Show every selected case from a completed full benchmark in searchable HTML and combined CSV."
    mainClass.set("com.github.xpenatan.jnative.benchmarks.ComparisonReport")
    args(
        layout.buildDirectory.dir("compare").get().asFile.absolutePath,
        providers.gradleProperty("comparisonRun").orElse("").get()
    )
}

tasks.register<JavaExec>("benchmarkScores") {
    description = "Replay a saved benchmark configuration on its original platform."
    mainClass.set("com.github.xpenatan.jnative.benchmarks.BenchmarkScores")
    systemProperty("jnative.webBrowser", providers.gradleProperty("webBrowser").orElse("").get())
    systemProperty("jnative.benchmark.run", providers.gradleProperty("benchmarkRun").orElse("").get())
    args(
        providers.gradleProperty("benchmarkConfig").orElse("").get(),
        layout.buildDirectory.dir("benchmark-scores").get().asFile.absolutePath
    )
}

fun JavaExec.configureJavaProbe(
    suite: String,
    runProperty: String,
    defaultRun: String = "baseline",
    output: String = "$suite-comparison"
) {
    mainClass.set("com.github.xpenatan.jnative.benchmarks.BuildLookupComparisons")
    args(
        providers.gradleProperty("lookupTools").orElse("").get(),
        layout.buildDirectory.dir(output).get().asFile.absolutePath,
        providers.gradleProperty(runProperty).orElse(defaultRun).get(),
        suite
    )
}

fun JavaExec.configureCppProbe(
    suite: String,
    source: String,
    runProperty: String = "cppProbeRun",
    output: String = "$suite-cpp-comparison"
) {
    mainClass.set("com.github.xpenatan.jnative.benchmarks.BuildMapCppComparison")
    args(
        benchmarkCpp.file(source).asFile.absolutePath,
        layout.buildDirectory.dir(output).get().asFile.absolutePath,
        benchmarkGenerator.get(),
        providers.gradleProperty(runProperty).orElse("baseline").get(),
        suite
    )
}

tasks.register<JavaExec>("prepareLookupComparison") {
    description = "Build identical isolated lookup inputs with jNative and GraalVM Native Image."
    configureJavaProbe("lookup", "lookupRun")
}

tasks.register<JavaExec>("prepareNestedArrayComparison") {
    description = "Build ordinary Java array probes with jNative and GraalVM Native Image."
    configureJavaProbe("nested-array", "arrayRun")
}

tasks.register<JavaExec>("prepareRuntimeCostComparison") {
    description = "Build reference-store and NIO probes with jNative and GraalVM Native Image."
    configureJavaProbe("runtime-cost", "runtimeCostRun")
}

tasks.register<JavaExec>("prepareNumericComparison") {
    description = "Build library-independent field, lookup and packing probes with jNative and GraalVM Native Image."
    configureJavaProbe("numeric", "numericRun")
}

tasks.register<JavaExec>("prepareTransferComparison") {
    description = "Build matching array and typed-buffer transfer controls with jNative and GraalVM Native Image."
    configureJavaProbe("transfer", "transferRun")
}

tasks.register<JavaExec>("prepareTransferCppComparison") {
    description = "Build the equivalent C++ array and typed-buffer payload controls."
    configureCppProbe("transfer", "transfer_isolation.cpp", "transferRun")
}

tasks.register<JavaExec>("prepareNumericCppComparison") {
    description = "Build the equivalent C++ numeric payload without managed-runtime checks."
    configureCppProbe("numeric", "numeric_pipeline_isolation.cpp", "numericRun")
}

tasks.register<JavaExec>("prepareRuntimeCostCppComparison") {
    description = "Build ordinary and atomic C++ storage controls for runtime-cost probes."
    configureCppProbe("runtime-cost", "runtime_cost_isolation.cpp", "runtimeCostRun")
}

tasks.register<JavaExec>("prepareNestedArrayCppComparison") {
    description = "Build the C++ counterpart of the nested array copy probes."
    configureCppProbe("nested-array", "nested_array_isolation.cpp")
}

tasks.register<JavaExec>("prepareMapProbeComparison") {
    description = "Build matching hashing and collision probes with jNative and GraalVM Native Image."
    configureJavaProbe("map-probe", "lookupRun", "map-probes-baseline", output = "lookup-comparison")
}

tasks.register<JavaExec>("prepareAllocationComparison") {
    description = "Build matching allocation and object-lifetime probes with jNative and GraalVM Native Image."
    configureJavaProbe("allocation", "allocationRun")
}

tasks.register<JavaExec>("prepareMapGrowthComparison") {
    description = "Build isolated boxing, insertion and resize probes with jNative and GraalVM Native Image."
    configureJavaProbe("map-growth", "mapGrowthRun")
}

tasks.register<JavaExec>("prepareMapGrowthCppComparison") {
    description = "Build the C++ boxing, insertion and resize probe reference."
    configureCppProbe("map-growth", "map_growth_isolation.cpp")
}

tasks.register<JavaExec>("prepareMapIterationComparison") {
    description = "Build retained Java-tool comparators for dense and sparse map iteration."
    configureJavaProbe("map-iteration", "lookupRun")
}

tasks.register<JavaExec>("prepareMapIterationCppComparison") {
    description = "Build the C++ dense and sparse map iteration counterpart."
    configureCppProbe("map-iteration", "map_iteration_isolation.cpp", "cppRun")
}

tasks.register<JavaExec>("prepareAllocationCppComparison") {
    description = "Build the C++ allocation and lifetime probe reference."
    configureCppProbe("allocation", "allocation_isolation.cpp")
}

tasks.register<JavaExec>("prepareMapCppComparison") {
    description = "Build the C++ hashing and collision probe reference."
    configureCppProbe("map-probe", "map_probe_isolation.cpp", output = "map-cpp-comparison")
}

tasks.register<JavaExec>("prepareGeneralCppComparison") {
    description = "Build C++ allocation, collection-growth, compute and string controls."
    configureCppProbe("general", "general_performance.cpp")
}

tasks.register<JavaExec>("prepareLookupCppComparison") {
    description = "Build the C++ counterpart of the original lookup and reference-scan probes."
    configureCppProbe("lookup", "lookup_isolation.cpp")
}

tasks.register<JavaExec>("benchmarkDiagnostics") {
    description = "Measure diagnostic modes, exception capture and debug archive sizes."
    mainClass.set("com.github.xpenatan.jnative.benchmarks.DiagnosticsBenchmark")
    args(
        layout.buildDirectory.dir("diagnostics").get().asFile.absolutePath,
        providers.gradleProperty("benchmarkRun").orElse("").get()
    )
}

tasks.register<JavaExec>("benchmarkIsolation") {
    description = "Measure one runtime layer at a time, retaining raw timing samples."
    mainClass.set("com.github.xpenatan.jnative.benchmarks.RuntimeIsolationBenchmark")
    args(
        benchmarkCpp.asFile.absolutePath,
        layout.buildDirectory.dir("isolation").get().asFile.absolutePath,
        providers.gradleProperty("isolationRun").orElse("baseline").get(),
        providers.gradleProperty("isolationCases").orElse(".*").get(),
        providers.gradleProperty("isolationBaseline").orElse("").get(),
        providers.gradleProperty("isolationGenerator").orElse(benchmarkGenerator).get(),
        project(":jNative:runtime").projectDir.absolutePath
    )
}

fun JavaExec.configureKernel(main: String, output: String, labelVariable: String) {
    mainClass.set("com.github.xpenatan.jnative.benchmarks.BuildKernelBenchmark")
    systemProperty(
        "jnative.benchmark.generator",
        providers.gradleProperty("benchmarkGenerator").orElse(providers.environmentVariable("CMAKE_GENERATOR")).orElse("").get()
    )
    systemProperty("jnative.benchmark.releaseFlags", providers.gradleProperty("benchmarkReleaseFlags").orElse("").get())
    args(
        main,
        layout.buildDirectory.dir(output).get().asFile.absolutePath,
        providers.gradleProperty("benchmarkRun").orElse(providers.environmentVariable(labelVariable)).orElse("").get()
    )
}

tasks.register<JavaExec>("prepareArrayBenchmark") {
    description = "Build the native array kernels for a retained comparison."
    configureKernel("NativeArrayKernels", "native-array-benchmark", "JNATIVE_ARRAY_BENCHMARK")
}

tasks.register<JavaExec>("prepareFloatBenchmark") {
    description = "Build the floating-point conversion kernels for a retained comparison."
    configureKernel("FloatConversionKernels", "float-conversion-benchmark", "JNATIVE_FLOAT_BENCHMARK")
}

tasks.register<JavaExec>("prepareSpriteBenchmark") {
    description = "Build the sprite kernels for a retained comparison."
    configureKernel("SpriteOptimizationKernels", "sprite-optimization-benchmark", "JNATIVE_SPRITE_BENCHMARK")
}
