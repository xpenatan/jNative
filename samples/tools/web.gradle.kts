val webBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG").map { it.uppercase() }
val sampleSources = extensions.getByType<SourceSetContainer>().named("main")
val windowsHost = System.getProperty("os.name").startsWith("Windows")
val sdkRoot = providers.environmentVariable("EMSDK").orNull?.let { file(it) }
val emscriptenRoot = sdkRoot?.resolve("upstream/emscripten")?.takeIf { it.isDirectory }
    ?: providers.environmentVariable("EMSCRIPTEN").orNull?.let { file(it) }

// A Windows IDE can inherit EMSDK without the interpreter selected by emsdk_env.
val sdkPython by lazy {
    if (windowsHost && sdkRoot != null && providers.environmentVariable("EMSDK_PYTHON").orNull.isNullOrBlank()) {
        fileTree(sdkRoot.resolve("python")) {
            include("*/python.exe")
        }.files.singleOrNull()
    } else {
        null
    }
}

tasks.withType<JavaExec>().matching { it.name == "build_web" || it.name == "prepare_web_release" }.configureEach {
    sdkPython?.let { environment("EMSDK_PYTHON", it.absolutePath) }
}

tasks.register<JavaExec>("build_web") {
    group = "jnative"
    description = "Build the ${project.name} browser application with Emscripten."
    classpath = sampleSources.get().runtimeClasspath
    workingDir(projectDir)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", webBuildType.get())
    args("web")
}

tasks.register<Exec>("run_web") {
    group = "jnative"
    description = "Build and open ${project.name} in a browser using a local web server."
    dependsOn("build_web")
    val emrun = emscriptenRoot?.resolve(if (windowsHost) "emrun.exe" else "emrun")
    executable = emrun?.takeIf { it.isFile }?.absolutePath ?: "emrun"
    sdkPython?.let { environment("EMSDK_PYTHON", it.absolutePath) }
    val defaultPort = project.findProperty("webDefaultPort")?.toString() ?: "0"
    args("--hostname", "127.0.0.1", "--port", providers.gradleProperty("webPort").orElse(defaultPort).get(),
        "--serve-after-close", "--no-emrun-detect")
    providers.gradleProperty("webBrowser").orNull?.let { args("--browser", it) }
    val output = layout.buildDirectory.dir("native/web/${webBuildType.get().lowercase()}").get().asFile
    workingDir(output)
    args((project.findProperty("webEntryName") ?: project.name).toString() + ".html")
}
