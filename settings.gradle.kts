pluginManagement {
    repositories {
        providers.gradleProperty("mavenCentralMirror").orNull?.let { mirror ->
            maven {
                url = uri(mirror)
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "jNative"

include(":jNative:core")
include(":jNative:api")
include(":jNative:runtime")
include(":jNative:compiler")
include(":jNative:backend:cpp")
include(":jNative:toolchain:cmake")
include(":jNative:interop")
include(":jNative:substitution")
include(":jNative:substitution-processor")
include(":jNative:cli")
include(":jNative:classlib")
include(":tests:conformance")
include(":examples:tools")
include(":examples:hello-world")
include(":examples:buffers")
include(":examples:native-interop")
include(":examples:native-callbacks")
include(":examples:reflection")
include(":examples:diagnostics")
include(":examples:portability")
include(":examples:substitution")
include(":examples:substitution-fixtures:library")
include(":examples:substitution-fixtures:provider")
