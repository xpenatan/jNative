val platformRunner = evaluationDependsOn(":samples:tools").extensions.getByType<SourceSetContainer>().named("main")

fun registerPlatformTask(task: String, target: String, operation: String) {
    tasks.register<JavaExec>(task) {
        group = if (operation == "verify") "verification" else "jnative"
        description = "${operation.replaceFirstChar { it.uppercase() }} ${project.name} for $target."
        dependsOn("generate_native")
        classpath = platformRunner.get().runtimeClasspath
        mainClass.set("com.github.xpenatan.jnative.samples.PlatformSample")
        workingDir(projectDir)
        args(target, operation, layout.buildDirectory.get().asFile.absolutePath,
            providers.gradleProperty("nativeBuildType").orElse("DEBUG").get(),
            providers.gradleProperty("androidAbi").orElse("").get(),
            providers.gradleProperty("sampleCommand").orElse("").get())
    }
}

registerPlatformTask("verify_host", "host", "verify")
registerPlatformTask("build_macos", "macos", "build")
registerPlatformTask("run_macos", "macos", "run")
registerPlatformTask("verify_macos", "macos", "verify")
registerPlatformTask("build_ios", "ios", "build")
registerPlatformTask("build_ios_simulator", "ios-simulator", "build")
registerPlatformTask("run_ios_simulator", "ios-simulator", "run")
registerPlatformTask("verify_ios_simulator", "ios-simulator", "verify")
registerPlatformTask("build_android", "android", "build")
registerPlatformTask("run_android", "android", "run")
registerPlatformTask("verify_android", "android", "verify")
