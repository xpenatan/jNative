import com.github.xpenatan.jnative.gradle.ExamplePlatformsPlugin.useTool

plugins {
    java
    id("jnative.example-platforms")
}

dependencies {
    implementation(project(":jNative:core"))
    implementation(project(":examples:tools"))
}

val builderClass = "com.github.xpenatan.jnative.examples.helloworld.BuildHelloWorld"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

tasks.named<JavaExec>("run_jvm") {
    mainClass.set("com.github.xpenatan.jnative.examples.helloworld.HelloWorld")
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generates C++ sources and a standalone CMake project."
    classpath = sourceSets.main.get().runtimeClasspath
    useTool(this, builderClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Generates and compiles the native hello-world executable."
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
    description = "Generate, compile and run the native Hello World executable."
    dependsOn("build_native")
    workingDir(projectDir)
    val suffix = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
    val configuration = nativeBuildType.get().lowercase()
    commandLine(layout.buildDirectory.file("native/$configuration/hello-world$suffix").get().asFile)
}

tasks.register("verify_web") {
    group = "verification"
    description = "Verify the packaged Hello World application in headless Chromium."
    dependsOn(":jNative:core:verifyHelloWorldWeb")
}
