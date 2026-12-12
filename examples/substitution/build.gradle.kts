plugins {
    java
    id("jnative.example-platforms")
}

dependencies {
    implementation(project(":jNative:core"))
    implementation(project(":examples:substitution-fixtures:library"))
    runtimeOnly(project(":examples:tools"))
}

val providerJar = evaluationDependsOn(":examples:substitution-fixtures:provider").tasks.named<Jar>("jar")
val builderMainClass = "com.github.xpenatan.jnative.examples.substitution.BuildSubstitution"
val nativeBuildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG")

tasks.named("assemble") {
    dependsOn(providerJar)
}

tasks.register<JavaExec>("generate_native") {
    group = "jnative"
    description = "Generate the substitution example from the unchanged library and provider JARs."
    dependsOn(providerJar)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.provider", providerJar.get().archiveFile.get().asFile.absolutePath)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("generate")
}

tasks.register<JavaExec>("build_native") {
    group = "jnative"
    description = "Generate and compile the substitution example."
    dependsOn(providerJar)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(builderMainClass)
    workingDir(projectDir)
    systemProperty("jnative.provider", providerJar.get().archiveFile.get().asFile.absolutePath)
    systemProperty("jnative.buildRoot", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("jnative.buildType", nativeBuildType.get())
    args("build")
}

tasks.named<JavaExec>("build_web") {
    mainClass.set(builderMainClass)
    dependsOn(providerJar)
    systemProperty("jnative.provider", providerJar.get().archiveFile.get().asFile.absolutePath)
}

tasks.register<JavaExec>("run_jvm") {
    group = "jnative"
    description = "Run the unchanged dependency's JVM behavior."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.github.xpenatan.jnative.examples.substitution.SubstitutionExample")
    workingDir(projectDir)
}

tasks.register<Exec>("run_native") {
    group = "jnative"
    description = "Build and run the selected native substitutions."
    dependsOn("build_native")
    workingDir(projectDir)
    val suffix = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
    val configuration = nativeBuildType.get().lowercase()
    commandLine(layout.buildDirectory.file("native/$configuration/substitution$suffix").get().asFile)
}
