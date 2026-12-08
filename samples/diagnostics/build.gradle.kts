plugins {
    java
}

dependencies {
    implementation(project(":jNative:core"))
    testImplementation(project(":jNative:cli"))
}

val builderMainClass = "com.github.xpenatan.jnative.samples.diagnostics.BuildDemo"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

extra["webDefaultPort"] = "8080"
extra["webEntryName"] = "diagnostics-demo"
apply(from = project(":samples:tools").file("web.gradle.kts"))
apply(from = project(":samples:tools").file("platforms.gradle.kts"))

tasks.named<JavaExec>("build_web") {
    mainClass.set(builderMainClass)
}

tasks.register<JavaExec>("verify_web") {
    group = "verification"
    description = "Run all seven examples in a browser and decode exported diagnostics reports."
    dependsOn("build_web")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.github.xpenatan.jnative.samples.diagnostics.VerifyWeb")
    val configuration = nativeBuildType.get().lowercase()
    args(layout.buildDirectory.dir("native").get().asFile,
        file("src/main/native/demo.cpp"),
        layout.buildDirectory.dir("verification/web/$configuration").get().asFile,
        configuration, providers.gradleProperty("webTestBrowser").orElse("chrome").get())

    fun example(name: String) {
        val sample = project(":samples:$name")
        dependsOn("${sample.path}:build_web")
        args(name, sample.layout.buildDirectory.dir("native/web/$configuration").get().asFile,
            sample.file("expected-output.txt"))
    }
    example("hello-world")
    example("native-interop")
    example("native-callbacks")
    example("reflection")
    example("portability")
    example("substitution")
}

tasks.register<JavaExec>("prepare_web_release") {
    group = "jnative"
    description = "Build the browser release and retain its private symbols."
    mainClass.set(builderMainClass)
    classpath = sourceSets.main.get().runtimeClasspath
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.archiveStore", providers.gradleProperty("nativeArchiveStore").orElse("").get())
    args("web-release")
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generate the native diagnostics example."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Compile the diagnostics example."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("build")
}

tasks.register<JavaExec>("prepare_release") {
    group = "jnative"
    description = "Build Release and verify its permanent private archive."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.archiveStore", providers.gradleProperty("nativeArchiveStore").orElse("").get())
    args("release")
}
