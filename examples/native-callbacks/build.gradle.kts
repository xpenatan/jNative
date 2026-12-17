import com.github.xpenatan.jnative.gradle.ExamplePlatformsPlugin.useTool

plugins {
    java
    id("jnative.example-platforms")
}

dependencies {
    implementation(project(":jNative:core"))
    implementation(project(":examples:tools"))
}

val builderClass = "com.github.xpenatan.jnative.examples.nativecallbacks.BuildNativeCallbacks"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

tasks.named<JavaExec>("run_jvm") {
    mainClass.set("com.github.xpenatan.jnative.examples.nativecallbacks.NativeCallbacks")
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generate the native callback example."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Generate and compile the native callback example."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("build")
}

tasks.named<JavaExec>("build_web") {
    useTool(this, builderClass)
}

tasks.register<Exec>("run_native") {
    group = "jnative"
    description = "Build and run the native callback executable."
    dependsOn("build_native")
    workingDir(projectDir)
    val suffix = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
    val configuration = nativeBuildType.get().lowercase()
    commandLine(layout.buildDirectory.file("native/$configuration/native-callbacks$suffix").get().asFile)
}
