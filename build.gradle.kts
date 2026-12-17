import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.javadoc.Javadoc
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import org.gradle.external.javadoc.StandardJavadocDocletOptions

plugins {
    base
    alias(libs.plugins.easyPublishing)
}

val compilerGroup = libs.versions.jNativeGroup.get()
val compilerRelease = libs.versions.jNativeRelease.get()
val checkoutSnapshot = providers.exec {
    workingDir(rootDir)
    commandLine("git", "rev-parse", "--verify", "HEAD")
}.standardOutput.asText.map { "${it.trim().take(7)}-SNAPSHOT" }
val compilerSnapshot = providers.gradleProperty("jNativeSnapshot").orElse(checkoutSnapshot).get()
require(compilerSnapshot.matches(Regex("[0-9a-f]{7}-SNAPSHOT"))) {
    "Expected jNativeSnapshot to contain the first seven commit hash characters followed by -SNAPSHOT."
}
val javaVersion = libs.versions.java.get().toInt()
val publishedModules = listOf(
    ":jNative:api",
    ":jNative:core",
    ":jNative:compiler",
    ":jNative:backend:cpp",
    ":jNative:runtime",
    ":jNative:toolchain:cmake",
    ":jNative:interop",
    ":jNative:substitution",
    ":jNative:substitution-processor",
    ":jNative:classlib",
    ":jNative:cli"
)

allprojects {
    group = compilerGroup
    version = compilerSnapshot

    repositories {
        providers.gradleProperty("mavenCentralMirror").orNull?.let { mirror ->
            maven {
                url = uri(mirror)
            }
        }
        mavenCentral()
    }

    plugins.withId("java") {
        extensions.configure<JavaPluginExtension> {
            toolchain.languageVersion.set(JavaLanguageVersion.of(javaVersion))
        }
        tasks.withType<JavaCompile>().configureEach {
            options.release.set(javaVersion)
            options.encoding = "UTF-8"
        }
        tasks.withType<Javadoc>().configureEach {
            options.encoding = "UTF-8"
            (options as StandardJavadocDocletOptions).addBooleanOption("-no-fonts", true)
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
        tasks.withType<Jar>().configureEach {
            from(rootProject.file("LICENSE")) {
                into("META-INF")
            }
        }
    }
}

easyPublishing {
    modules(publishedModules)
    groupId.set(compilerGroup)
    releaseVersion.set(compilerRelease)
    snapshotVersion.set(compilerSnapshot)

    snapshotRepositoryUrl.set("https://central.sonatype.com/repository/maven-snapshots/")
    releaseRepositoryUrl.set("https://central.sonatype.com")
    username.set(providers.environmentVariable("CENTRAL_PORTAL_USERNAME"))
    password.set(providers.environmentVariable("CENTRAL_PORTAL_PASSWORD"))
    signingKey.set(providers.environmentVariable("SIGNING_KEY"))
    signingPassword.set(providers.environmentVariable("SIGNING_PASSWORD"))
    automaticRelease.set(
        providers.environmentVariable("CENTRAL_PUBLISHING_TYPE")
            .map { it.equals("AUTOMATIC", ignoreCase = true) }
            .orElse(false)
    )

    pomName.set("jNative")
    pomDescription.set("Java bytecode to C++ generation and native compilation tooling.")
    licenseName.set("Apache License, Version 2.0")
    licenseUrl.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
    projectUrl.set("https://github.com/xpenatan/jNative")
    developerId.set("Xpe")
    developerName.set("Natan")
    scmUrl.set("https://github.com/xpenatan/jNative")
    scmConnection.set("scm:git:https://github.com/xpenatan/jNative.git")
    scmDeveloperConnection.set("scm:git:ssh://git@github.com/xpenatan/jNative.git")
}

tasks.register("printReleaseVersion") {
    group = "publishing"
    description = "Print the release version configured in the version catalog."
    doLast {
        println(compilerRelease)
    }
}

tasks.named("assemble") {
    dependsOn(
        ":jNative:core:assemble",
        ":jNative:cli:assemble",
        ":examples:hello-world:assemble",
        ":examples:buffers:assemble",
        ":examples:native-interop:assemble",
        ":examples:native-callbacks:assemble",
        ":examples:reflection:assemble",
        ":examples:diagnostics:assemble",
        ":examples:portability:assemble",
        ":examples:substitution:assemble"
    )
}

val otherLibraryChecks = listOf(
    ":jNative:api:check",
    ":jNative:substitution:check",
    ":jNative:substitution-processor:check",
    ":jNative:runtime:check",
    ":jNative:compiler:check",
    ":jNative:backend:cpp:check",
    ":jNative:toolchain:cmake:check",
    ":jNative:classlib:check",
    ":jNative:interop:check",
    ":jNative:cli:check"
)

tasks.register("checkLibrary") {
    group = "verification"
    description = "Run the library unit tests and Debug and Release C++ runtime contracts."
    dependsOn(otherLibraryChecks, ":jNative:core:fastTest")
}

tasks.named("check") {
    dependsOn(
        otherLibraryChecks,
        ":jNative:core:check",
        ":benchmarks:check",
        ":examples:hello-world:check",
        ":examples:buffers:check",
        ":examples:native-interop:check",
        ":examples:native-callbacks:check",
        ":examples:reflection:check",
        ":examples:diagnostics:check",
        ":examples:portability:check",
        ":examples:substitution:check"
    )
}
