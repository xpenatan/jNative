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
include(":samples:tools")
include(":samples:hello-world")
include(":samples:native-interop")
include(":samples:native-callbacks")
include(":samples:reflection")
include(":samples:diagnostics")
include(":samples:portability")
include(":samples:substitution")
include(":samples:substitution-fixtures:library")
include(":samples:substitution-fixtures:provider")
