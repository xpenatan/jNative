package com.github.xpenatan.jnative.examples.portability;

import com.github.xpenatan.jnative.*;
import com.github.xpenatan.jnative.examples.ExampleTool;
import java.nio.file.Path;

public final class BuildPortability implements ExampleTool {
    @Override
    public void run(String[] args) {
        var builder =
                NativeBuilder.create()
                        .classpathFromCurrentJvm()
                        .mainClass(PortableApplication.class.getName())
                        .reflectClass(Player.class.getName())
                        .exportClass(PortableApplication.class.getName())
                        .buildRoot(Path.of(System.getProperty("jnative.buildRoot", "build")))
                        .targetFileName("portability")
                        .buildType(
                                BuildType.valueOf(System.getProperty("jnative.buildType", "DEBUG")))
                        .nativeFile(Path.of("src/main/cpp/portable.h"))
                        .nativeFile(Path.of("src/main/cpp/portable.cpp"))
                        .cmakeBuildArgs("--parallel", "2")
                        .log(BuildLog.console());
        String standard = System.getProperty("jnative.cppStandard");
        if(standard != null) builder.cmakeDefine("CMAKE_CXX_STANDARD", standard);
        switch(args.length == 0 ? "build" : args[0]) {
            case "generate" -> builder.generate();
            case "web" -> {
                var compiled = builder.platform(NativePlatform.WEB).build();
                System.out.println("Browser entry point: " + compiled.artifact().path());
            }
            default -> System.out.println(builder.build().artifact().path());
        }
    }
}
