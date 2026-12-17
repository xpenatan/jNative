import com.github.xpenatan.jnative.gradle.ExamplePlatformsPlugin.useTool

plugins {
    java
    id("jnative.example-platforms")
}

dependencies {
    implementation(project(":jNative:core"))
    implementation(project(":examples:tools"))
}

val builderClass = "com.github.xpenatan.jnative.examples.diagnostics.BuildDemo"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

extra["webDefaultPort"] = "8080"
extra["webEntryName"] = "diagnostics-demo"

tasks.named<JavaExec>("build_web") {
    useTool(this, builderClass)
}

tasks.register<JavaExec>("verify_web") {
    group = "verification"
    description = "Run all examples in a browser and decode exported diagnostics reports."
    dependsOn("build_web")
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, "com.github.xpenatan.jnative.examples.VerifyWeb")
    val configuration = nativeBuildType.get().lowercase()
    args(layout.buildDirectory.dir("native").get().asFile,
        file("src/main/native/demo.cpp"),
        layout.buildDirectory.dir("verification/web/$configuration").get().asFile,
        configuration, providers.gradleProperty("webTestBrowser").orElse("chrome").get())

    fun example(name: String) {
        val exampleProject = project(":examples:$name")
        dependsOn("${exampleProject.path}:build_web")
        args(name, exampleProject.layout.buildDirectory.dir("native/web/$configuration").get().asFile,
            exampleProject.file("expected-output.txt"))
    }
    example("hello-world")
    example("buffers")
    example("native-interop")
    example("native-callbacks")
    example("reflection")
    example("portability")
    example("substitution")
}

tasks.register<JavaExec>("prepare_web_release") {
    group = "jnative"
    description = "Build the browser release and retain its private symbols."
    useTool(this, builderClass)
    classpath = sourceSets.main.get().runtimeClasspath
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.archiveStore", providers.gradleProperty("nativeArchiveStore").orElse("").get())
    args("web-release")
}

tasks.named<JavaExec>("run_jvm") {
    mainClass.set("com.github.xpenatan.jnative.examples.diagnostics.Demo")
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generate the native diagnostics example."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Compile the diagnostics example."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("build")
}

tasks.register<JavaExec>("prepare_release") {
    group = "jnative"
    description = "Build Release and verify its permanent private archive."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.archiveStore", providers.gradleProperty("nativeArchiveStore").orElse("").get())
    args("release")
}
