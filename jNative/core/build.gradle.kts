import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    `java-library`
    `maven-publish`
}

base {
    archivesName.set("jnative-core")
}

java {
    withSourcesJar()
    withJavadocJar()
}

dependencies {
    api(project(":jNative:api"))
    api(project(":jNative:interop"))
    implementation(project(":jNative:compiler"))
    implementation(project(":jNative:backend:cpp"))
    implementation(project(":jNative:toolchain:cmake"))
    implementation(project(":jNative:runtime"))
    testImplementation(project(":jNative:substitution"))
    // These consumers depend on core. Resolve them after the publishing plugin evaluates core.
    testImplementation(provider { project(":jNative:cli") })
    testImplementation(provider { project(":examples:tools") })
    testImplementation(provider { project(":examples:native-interop") })
    testImplementation(provider { project(":examples:native-callbacks") })
    testImplementation(provider { project(":benchmarks") })
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "jnative-core"
            from(components["java"])
        }
    }
}

val benchmarkSources = project(":benchmarks").layout.projectDirectory.dir("src/main")

// checkLibrary runs the fast subset. The standard test task also exercises native builds.
tasks.register<Test>("fastTest") {
    group = "verification"
    description = "Run the fast core library unit tests without building native applications."
    exclude("**/jnative/tests/**", "**/jnative/benchmarks/**")
}

tasks.test {
    useJUnitPlatform {
        excludeTags("web")
    }
}

fun Test.configureWebTest(method: String) {
    group = "verification"
    useJUnitPlatform {
        includeTags("web")
    }
    filter {
        includeTestsMatching("*WebBuildTest.$method")
    }
    systemProperty("jnative.webBrowser", providers.gradleProperty("webBrowser").orElse("chrome").get())
    outputs.upToDateWhen { false }
}

tasks.register<Test>("verifyHelloWorldWeb") {
    description = "Verify the Hello World example's own WebAssembly package in a browser."
    configureWebTest("runsHelloWorldPackage")
    val example = project(":examples:hello-world")
    dependsOn(":examples:hello-world:build_web")
    val configuration = providers.gradleProperty("nativeBuildType").orElse("DEBUG").get().lowercase()
    val page = example.layout.buildDirectory.file("native/web/$configuration/hello-world.html")
    systemProperty("jnative.helloWorldPage", page.get().asFile.absolutePath)
    systemProperty("jnative.helloWorldOutput", example.file("expected-output.txt").absolutePath)
}

tasks.register<Test>("verifyWebWorker") {
    description = "Compile and run the Java worker and exception fixture in a browser."
    configureWebTest("runsPackagedWorkerInBrowser")
    systemProperty("jnative.webBuildRoot", layout.buildDirectory.dir("web-test").get().asFile.absolutePath)
    systemProperty("jnative.buildType", providers.gradleProperty("nativeBuildType").orElse("DEBUG").get())
}

tasks.register<Test>("platformTest") {
    group = "verification"
    description = "Exercise generated C++ and the comparison harness on the host platform."
    val groupName = providers.gradleProperty("platformTestGroup").orElse("all").get()
    require(groupName in setOf("all", "runtime", "compiler")) { "Unknown platformTestGroup: $groupName" }
    filter {
        if (groupName != "compiler") {
            includeTestsMatching("*ReflectionTest")
            includeTestsMatching("*ConcurrencyTest")
            includeTestsMatching("*MemoryOrderingTest")
            includeTestsMatching("*NativeMigrationTest")
            includeTestsMatching("*NativePortabilityTest.portableDecimalFormattingMatchesTheJvm")
            includeTestsMatching("*HeapGrowthTest")
            includeTestsMatching("*ScalarBuffersTest")
            includeTestsMatching("*BufferTransfersTest")
            includeTestsMatching("*ArrayLengthViewsTest")
            includeTestsMatching("*BenchmarkComparisonTest")
            includeTestsMatching("*StringSearchKernelsTest")
        }
        if (groupName != "runtime") {
            includeTestsMatching("*IndexedBufferLoopsTest")
            includeTestsMatching("*GuardedArrayLoopsTest")
            includeTestsMatching("*GuardedConstantCopyTest")
            includeTestsMatching("*ConfinedArraysTest")
            includeTestsMatching("*ArrayListAppendTest")
            includeTestsMatching("*LocalCollectionLoopsTest")
            includeTestsMatching("*LiteralCacheTest")
            includeTestsMatching("*WriteOnlyArrayRootsTest")
            includeTestsMatching("*DispatchHandoffRootsTest")
            includeTestsMatching("*NullCheckRootsTest")
            includeTestsMatching("*NativeMapsTest")
            includeTestsMatching("*NestedReferenceStoreProofTest")
            includeTestsMatching("*TypeChecksTest")
            includeTestsMatching("*PrefixSumLoopsTest")
            includeTestsMatching("*BenchmarkCalibrationTest")
            includeTestsMatching("*ComparisonReportTest")
        }
    }
}

tasks.withType<Test>().configureEach {
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    inputs.files(layout.projectDirectory.dir("src/test/java").asFileTree.matching {
        include("*.java")
    })
    inputs.dir(benchmarkSources)
    inputs.dir(layout.projectDirectory.dir("src/test/cpp"))
    val temporaryDirectory = layout.buildDirectory.dir("tmp")
    systemProperty("java.io.tmpdir", temporaryDirectory.get().asFile.absolutePath)
    systemProperty(
        "junit.jupiter.tempdir.factory.default",
        "com.github.xpenatan.jnative.tests.NativeTempDirectoryFactory"
    )
    doFirst {
        temporaryDirectory.get().asFile.mkdirs()
    }
    testLogging.exceptionFormat = TestExceptionFormat.FULL
    maxParallelForks = providers.gradleProperty("nativeTestForks").orElse("1").get().toInt()
    systemProperty("jnative.root", rootProject.projectDir.absolutePath)
    systemProperty(
        "jnative.test.generator",
        providers.gradleProperty("nativeTestGenerator").orElse("").get()
    )
    systemProperty(
        "jnative.test.releaseFlags",
        providers.gradleProperty("nativeTestReleaseFlags").orElse("").get()
    )
    systemProperty("jnative.linux", providers.gradleProperty("nativeLinux").orElse("false").get())
    systemProperty(
        "jnative.comparison.sourceBaseline",
        providers.gradleProperty("comparisonSourceBaseline").orElse("").get()
    )
}
