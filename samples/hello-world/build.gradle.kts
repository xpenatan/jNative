plugins {
    java
}

dependencies {
    implementation(project(":jNative:core"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val builderMainClass = "com.github.xpenatan.jnative.samples.helloworld.BuildHelloWorld"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

tasks.register<JavaExec>("run") {
    group = "application"
    description = "Run the hello-world sample builder."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generates C++ sources and a standalone CMake project."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Generates and compiles the native hello-world executable."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("build")
}

apply(from = project(":samples:tools").file("web.gradle.kts"))
apply(from = project(":samples:tools").file("platforms.gradle.kts"))

tasks.named<JavaExec>("build_web") {
    mainClass.set(builderMainClass)
}

tasks.test {
    useJUnitPlatform {
        excludeTags("web")
    }
}

tasks.register<Test>("verify_web") {
    group = "verification"
    description = "Compiles a Java threading and exception fixture to Wasm and runs it in headless Chromium."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("web")
    }
    systemProperty("jnative.webBuildRoot", layout.buildDirectory.dir("web-test").get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    systemProperty("jnative.webBrowser", providers.gradleProperty("webBrowser").orElse("chrome").get())
    outputs.upToDateWhen { false }
}
