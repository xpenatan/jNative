package com.github.xpenatan.jnative.examples.buffers;

import com.github.xpenatan.jnative.BuildLog;
import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativePlatform;
import com.github.xpenatan.jnative.StackTraceMode;
import com.github.xpenatan.jnative.examples.ExampleTool;
import java.nio.file.Path;
import java.util.Locale;

public final class BuildBuffers implements ExampleTool {
    @Override
    public void run(String[] args) {
        var builder = NativeBuilder.create()
                .classpathFromCurrentJvm()
                .mainClass(BufferExample.class.getName())
                .buildRoot(Path.of(System.getProperty("jnative.buildRoot", "build")))
                .targetFileName("buffers")
                .buildType(BuildType.valueOf(System.getProperty("jnative.buildType", "DEBUG").toUpperCase(Locale.ROOT)))
                .javaSourceLocations(false)
                .stackTraces(StackTraceMode.NONE)
                .cmakeBuildArgs("--parallel", "2")
                .log(BuildLog.console());
        switch (args.length == 0 ? "build" : args[0]) {
            case "generate" -> builder.generate();
            case "build" -> System.out.println(builder.build().artifact().path());
            case "web" -> System.out.println(builder.platform(NativePlatform.WEB).build().artifact().path());
            default -> throw new IllegalArgumentException(args[0]);
        }
    }
}
