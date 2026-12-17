package com.github.xpenatan.jnative.examples.substitution;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativePlatform;
import com.github.xpenatan.jnative.examples.ExampleTool;
import java.nio.file.Path;

public class BuildSubstitution implements ExampleTool {
    @Override
    public void run(String[] args) {
        var builder = NativeBuilder.create().classpathFromCurrentJvm()
                .substitutionPath(Path.of(System.getProperty("jnative.provider")))
                .mainClass(SubstitutionExample.class.getName())
                .buildRoot(Path.of(System.getProperty("jnative.buildRoot")))
                .buildType(BuildType.valueOf(System.getProperty("jnative.buildType", "DEBUG")))
                .targetFileName("substitution");
        switch(args.length == 0 ? "generate" : args[0]) {
            case "build" -> builder.build();
            case "web" -> {
                var compiled = builder.platform(NativePlatform.WEB).build();
                System.out.println("Browser entry point: " + compiled.artifact().path());
            }
            default -> builder.generate();
        }
    }
}
