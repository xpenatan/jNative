package com.github.xpenatan.jnative.examples.reflection;

import com.github.xpenatan.jnative.*;
import com.github.xpenatan.jnative.examples.ExampleTool;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Host-side generation and compilation launcher.
 */
public final class BuildReflection implements ExampleTool {
    public static NativeBuilder builder(Path output) {
        return NativeBuilder.create()
                .classpathFromCurrentJvm()
                .mainClass(ReflectionExample.class.getName())
                .reflectClass(Player.class.getName())
                .buildRoot(output)
                .targetFileName("reflection")
                .sourceLayout(SourceLayout.PACKAGE_FILENAME)
                .buildType(BuildType.RELEASE)
                .consoleMode(ConsoleMode.PAUSE_ON_EXIT)
                .javaSourceLocations(false)
                .log(BuildLog.console());
    }

    @Override
    public void run(String[] args) {
        if(args.length > 1)
            throw new IllegalArgumentException("Expected describe, generate, build, or web");
        var builder =
                builder(Path.of(System.getProperty("jnative.buildRoot", "build")))
                        .buildType(
                                BuildType.valueOf(
                                        System.getProperty("jnative.buildType", "DEBUG")
                                                .toUpperCase(Locale.ROOT)));
        switch(args.length == 0 ? "describe" : args[0]) {
            case "describe" -> System.out.println(builder.request());
            case "generate" -> System.out.println(builder.generate().request().generatedSourcesDirectory());
            case "build" -> System.out.println(builder.build().executable());
            case "web" -> {
                var compiled = builder.platform(NativePlatform.WEB)
                        .consoleMode(ConsoleMode.NORMAL)
                        .build();
                System.out.println("Browser entry point: " + compiled.artifact().path());
            }
            default -> throw new IllegalArgumentException("Expected describe, generate, build, or web");
        }
    }
}
