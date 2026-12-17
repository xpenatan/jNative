package com.github.xpenatan.jnative.gradle;

import java.io.File;
import java.util.Locale;
import java.util.Objects;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Exec;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.process.ProcessForkOptions;

/** Platform tasks shared by the runnable jNative examples. */
public final class ExamplePlatformsPlugin implements Plugin<Project> {
    @Override
    public void apply(Project example) {
        example.getPluginManager().apply(JavaPlugin.class);
        // The example owns its runtime classpath, including the platform runner.
        SourceSet runner = mainSources(example);
        var jvm = example.getTasks().register("run_jvm", JavaExec.class, task -> {
            task.setGroup("jnative");
            task.setDescription("Run " + example.getName() + " on the JVM.");
            task.setClasspath(runner.getRuntimeClasspath());
            task.workingDir(example.getProjectDir());
            task.jvmArgs("-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8");
        });
        example.getTasks().register("run", task -> {
            task.setGroup("application");
            task.setDescription("Run the example on the JVM.");
            task.dependsOn(jvm);
        });
        registerPlatformTask(example, runner, "verify_host", "host", "verify");
        registerPlatformTask(example, runner, "build_macos", "macos", "build");
        registerPlatformTask(example, runner, "run_macos", "macos", "run");
        registerPlatformTask(example, runner, "verify_macos", "macos", "verify");
        registerPlatformTask(example, runner, "build_ios", "ios", "build");
        registerPlatformTask(example, runner, "build_ios_simulator", "ios-simulator", "build");
        registerPlatformTask(example, runner, "run_ios_simulator", "ios-simulator", "run");
        registerPlatformTask(example, runner, "verify_ios_simulator", "ios-simulator", "verify");
        registerPlatformTask(example, runner, "build_android", "android", "build");
        registerPlatformTask(example, runner, "run_android", "android", "run");
        registerPlatformTask(example, runner, "verify_android", "android", "verify");
        registerWebTasks(example);
    }

    public static void useTool(JavaExec task, String toolClass) {
        task.getMainClass().set("com.github.xpenatan.jnative.examples.ExampleTool");
        task.systemProperty("jnative.exampleTool", toolClass);
    }

    private static SourceSet mainSources(Project project) {
        return project.getExtensions().getByType(SourceSetContainer.class).getByName(SourceSet.MAIN_SOURCE_SET_NAME);
    }

    private static void registerPlatformTask(Project example, SourceSet runner, String name, String target, String operation) {
        example.getTasks().register(name, JavaExec.class, task -> {
            task.setGroup(operation.equals("verify") ? "verification" : "jnative");
            task.setDescription(Character.toUpperCase(operation.charAt(0)) + operation.substring(1)
                    + " " + example.getName() + " for " + target + ".");
            task.dependsOn("generate_native");
            task.setClasspath(runner.getRuntimeClasspath());
            useTool(task, "com.github.xpenatan.jnative.examples.PlatformExample");
            task.workingDir(example.getProjectDir());
            task.args(target, operation, example.getLayout().getBuildDirectory().get().getAsFile().getAbsolutePath(),
                    example.getProviders().gradleProperty("nativeBuildType").getOrElse("DEBUG"),
                    example.getProviders().gradleProperty("androidAbi").getOrElse(""),
                    example.getProviders().gradleProperty("sampleCommand").getOrElse(""));
        });
    }

    private static void registerWebTasks(Project example) {
        var providers = example.getProviders();
        var buildDirectory = example.getLayout().getBuildDirectory();
        var buildType = providers.gradleProperty("nativeBuildType").orElse("DEBUG");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Provider<File> sdk = providers.environmentVariable("EMSDK").map(example::file);
        Provider<File> python = sdk.map(root -> {
            if (!windows || !providers.environmentVariable("EMSDK_PYTHON").getOrElse("").isBlank()) return null;
            var candidates = example.fileTree(new File(root, "python"))
                    .matching(pattern -> pattern.include("*/python.exe")).getFiles();
            return candidates.size() == 1 ? candidates.iterator().next() : null;
        });

        example.getTasks().register("build_web", JavaExec.class, task -> {
            task.setGroup("jnative");
            task.setDescription("Build the " + example.getName() + " browser application with Emscripten.");
            task.setClasspath(mainSources(example).getRuntimeClasspath());
            task.workingDir(example.getProjectDir());
            task.systemProperty("jnative.buildRoot", buildDirectory.get().getAsFile().getAbsolutePath());
            task.systemProperty("jnative.buildType", buildType.get().toUpperCase(Locale.ROOT));
            task.args("web");
            configurePython(task, python);
        });
        example.getTasks().withType(JavaExec.class).named(name -> name.equals("prepare_web_release"))
                .configureEach(task -> configurePython(task, python));

        example.getTasks().register("run_web", Exec.class, task -> {
            task.setGroup("jnative");
            task.setDescription("Build and open " + example.getName() + " in a browser using a local web server.");
            task.dependsOn("build_web");
            Provider<File> emscripten = sdk.map(root -> new File(root, "upstream/emscripten")).filter(File::isDirectory)
                    .orElse(providers.environmentVariable("EMSCRIPTEN").map(example::file));
            task.setExecutable(emscripten.map(root -> new File(root, windows ? "emrun.exe" : "emrun"))
                    .filter(File::isFile).map(File::getAbsolutePath).getOrElse("emrun"));
            configurePython(task, python);
            String defaultPort = Objects.toString(example.findProperty("webDefaultPort"), "0");
            task.args("--hostname", "127.0.0.1", "--port", providers.gradleProperty("webPort").getOrElse(defaultPort),
                    "--serve-after-close", "--no-emrun-detect");
            String browser = providers.gradleProperty("webBrowser").getOrNull();
            if (browser != null) task.args("--browser", browser);
            task.workingDir(buildDirectory.dir("native/web/" + buildType.get().toLowerCase(Locale.ROOT)));
            task.args(Objects.toString(example.findProperty("webEntryName"), example.getName()) + ".html");
        });
    }

    private static void configurePython(ProcessForkOptions task, Provider<File> python) {
        File interpreter = python.getOrNull();
        if (interpreter != null) task.environment("EMSDK_PYTHON", interpreter.getAbsolutePath());
    }
}
