import com.github.xpenatan.jnative.gradle.ExamplePlatformsPlugin.useTool

plugins {
    java
    id("jnative.example-platforms")
}

dependencies {
    implementation(project(":jNative:core"))
    implementation(project(":examples:tools"))
}

val builderClass = "com.github.xpenatan.jnative.examples.reflection.BuildReflection"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

tasks.named<JavaExec>("run_jvm") {
    mainClass.set("com.github.xpenatan.jnative.examples.reflection.ReflectionExample")
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generate the reflection example."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Generate and compile the reflection example."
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
    description = "Generate, compile and run reflection in a native executable."
    dependsOn("build_native")
    workingDir(projectDir)
    val suffix = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
    val configuration = nativeBuildType.get().lowercase()
    commandLine(layout.buildDirectory.file("native/$configuration/reflection$suffix").get().asFile)
}
