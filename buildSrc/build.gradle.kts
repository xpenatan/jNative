plugins {
    `java-gradle-plugin`
}

gradlePlugin {
    plugins {
        register("examplePlatforms") {
            id = "jnative.example-platforms"
            implementationClass = "com.github.xpenatan.jnative.gradle.ExamplePlatformsPlugin"
        }
    }
}
