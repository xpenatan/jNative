package com.github.xpenatan.jnative.examples;

import com.github.xpenatan.jnative.BuildLog;
import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativeDiagnostics;
import com.github.xpenatan.jnative.NativePlatform;
import com.github.xpenatan.jnative.NativeProjectCompilationResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Runs the same generated project through the public compiler API on each target. */
public final class PlatformExample implements ExampleTool {
    @Override
    public void run(String[] args) throws Exception {
        NativePlatform platform = NativePlatform.parse(args[0]);
        String operation = args[1];
        Path root = Path.of(args[2]);
        var builder = NativeBuilder.create().platform(platform).buildType(BuildType.valueOf(args[3].toUpperCase(Locale.ROOT)))
                .cmakeDefine("JNATIVE_PAUSE_ON_EXIT", "OFF").log(BuildLog.console());
        if(platform == NativePlatform.ANDROID) {
            String abi = args[4];
            if(abi.isEmpty() && !operation.equals("build"))
                abi = command(List.of(adb(), "shell", "getprop", "ro.product.cpu.abi")).strip();
            if(!abi.isEmpty()) builder.cmakeDefine("ANDROID_ABI", abi);
        }
        var build = builder.compileProject(root.resolve("native"));
        System.out.println(build.artifact().path());
        if(operation.equals("build")) return;
        String example = Path.of("").toAbsolutePath().getFileName().toString();
        Path output = root.resolve("verification").resolve(platform.name().toLowerCase(Locale.ROOT));
        boolean verify = operation.equals("verify");
        if(verify) output = output.resolve(UUID.randomUUID().toString());
        Files.createDirectories(output);
        String remote = "/data/local/tmp/jnative/" + example + (verify ? "/" + output.getFileName() : "");
        String reports = platform == NativePlatform.ANDROID ? remote + "/reports" : output.resolve("reports").toString();
        var launch = new ArrayList<String>();
        var env = Map.of("JNATIVE_REPORT_DIR", reports);
        if(platform == NativePlatform.ANDROID) {
            command(List.of(adb(), "shell", "mkdir", "-p", reports));
            String exe = remote + "/" + build.artifact().path().getFileName();
            command(List.of(adb(), "push", build.artifact().path().toString(), exe));
            command(List.of(adb(), "shell", "chmod", "700", exe));
            launch.addAll(List.of(adb(), "shell", "JNATIVE_REPORT_DIR=" + reports, exe));
        } else {
            if(platform == NativePlatform.IOS_SIMULATOR) {
                launch.addAll(List.of("xcrun", "simctl", "spawn", System.getenv().getOrDefault("SIMULATOR_UDID", "booted")));
                env = Map.of("SIMCTL_CHILD_JNATIVE_REPORT_DIR", reports);
            }
            launch.add(build.executable().toString());
        }
        if(verify && example.equals("diagnostics")) {
            verifyDiagnostics(build, platform, launch, env, output);
            return;
        }
        if(!args[5].isEmpty()) {
            if(!args[5].matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Expected one example command");
            launch.add(args[5]);
        }
        String actual = execute(launch, env).success();
        System.out.print(actual);
        if(verify) {
            String expected = Files.readString(Path.of("expected-output.txt"));
            if(!actual.strip().equals(expected.replace("\r\n", "\n").strip()))
                throw new AssertionError("Unexpected " + example + " output on " + platform + "\n" + actual);
        }
    }

    private static void verifyDiagnostics(NativeProjectCompilationResult build, NativePlatform platform,
            List<String> launch, Map<String, String> env, Path output) throws Exception {
        String caught = invoke(launch, env, "exception").success();
        if(!caught.contains("Example failure from handwritten C++")) throw new AssertionError(caught);
        List<String> source = Files.readAllLines(Path.of("src/main/native/demo.cpp"));
        int faultLine = 1;
        while(faultLine <= source.size() && !source.get(faultLine - 1).contains("*invalid_address = 42")) faultLine++;
        if(faultLine > source.size()) throw new AssertionError("Missing native fault in demo.cpp");
        String faultLocation = "demo.cpp:" + faultLine;
        for(String action : List.of("crash", "worker")) {
            if(invoke(launch, env, action).code == 0) throw new AssertionError("Expected a fault on " + action);
            String exported = invoke(launch, env, "export").success();
            String marker = "Attach this directory to your support request: ";
            String destination = exported.lines().filter(line -> line.startsWith(marker))
                    .map(line -> line.substring(marker.length())).findFirst().orElseThrow(() -> new AssertionError(exported));
            Path local;
            if(platform == NativePlatform.ANDROID) {
                local = output.resolve(action);
                command(List.of(adb(), "pull", destination, local.toString()));
            } else {
                local = Path.of(destination);
            }
            Path report = NativeDiagnostics.pendingReports(local).getFirst();
            String decoded = NativeDiagnostics.decode(report, build.diagnostics().directory()).text();
            String thread = action.equals("worker") ? "render" : "main";
            if(!decoded.contains(" " + thread + "  [fault]")
                    || decoded.lines().noneMatch(line -> line.startsWith("#0 ") && line.endsWith(faultLocation))) {
                throw new AssertionError("Expected fault on " + thread + " at demo.cpp:" + faultLine + "\n" + decoded);
            }
            Files.writeString(output.resolve(action + "-decoded.txt"), decoded);
            System.out.println(decoded);
        }
    }

    private static Result invoke(List<String> launch, Map<String, String> env, String action) throws Exception {
        var args = new ArrayList<>(launch);
        args.add(action);
        return execute(args, env);
    }

    private static String adb() {
        for(String key : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String sdk = System.getenv(key);
            if(sdk == null) continue;
            String name = System.getProperty("os.name").startsWith("Windows") ? "adb.exe" : "adb";
            Path executable = Path.of(sdk, "platform-tools", name);
            if(Files.isRegularFile(executable)) return executable.toString();
        }
        return "adb";
    }

    private record Result(int code, String text) {
        String success() {
            if(code != 0) throw new IllegalStateException("Process exited with " + code + "\n" + text);
            return text;
        }
    }

    private static String command(List<String> args) throws Exception {
        return execute(args, Map.of()).success();
    }

    private static Result execute(List<String> args, Map<String, String> env) throws Exception {
        Path log = Files.createTempFile("jnative-platform-", ".log");
        var command = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile());
        command.environment().putAll(env);
        Process process = null;
        try {
            process = command.start();
            if(!process.waitFor(90, TimeUnit.SECONDS)) throw new IOException("Timed out running " + args);
            return new Result(process.exitValue(), Files.readString(log).replace("\r\n", "\n"));
        } finally {
            if(process != null && process.isAlive()) process.destroyForcibly().waitFor();
            Files.deleteIfExists(log);
        }
    }
}
