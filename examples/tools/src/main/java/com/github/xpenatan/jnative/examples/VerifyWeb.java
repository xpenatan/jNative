package com.github.xpenatan.jnative.examples;

import com.github.xpenatan.jnative.cli.Main;
import com.github.xpenatan.jnative.internal.Json;
import com.github.xpenatan.jnative.internal.ProjectFiles;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Exercises the shipping HTML, browser download and CLI with a fresh browser profile. */
public final class VerifyWeb implements ExampleTool {
    private static final String DRIVER = """
        <!doctype html><title>jNative verification</title><iframe></iframe><script>
        const frame = document.querySelector('iframe');
        const page = () => frame.contentDocument;
        const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
        function navigate(path) {
            return new Promise(resolve => { frame.onload = resolve; frame.src = path; });
        }
        async function until(predicate, detail) {
            for (let i = 0; i < 300; i++) {
                if (predicate()) return;
                await pause(100);
            }
            throw new Error(detail + ' — ' + page().body.innerText);
        }
        (async () => {
            await navigate('/diagnostics/diagnostics-demo.html');
            let count = 0;
            for (const action of ['worker', 'crash', 'exception']) {
                await until(() => page().querySelector('#status')?.textContent === count + ' saved', 'initial list');
                page().querySelector('button[value="' + action + '"]').click();
                count++;
                await until(() => page().querySelector('#status')?.textContent === count + ' saved', action);
                if (action === 'exception') {
                    await until(() => page().querySelector('#output').textContent.includes('Example failure'), 'caught exception');
                }
                await navigate('/diagnostics/diagnostics-demo.html');
                await until(() => page().querySelector('#status')?.textContent === count + ' saved', 'reload');
                await until(() => page().querySelector('#reports li')?.textContent.includes('user/demo.cpp:'), 'source location');
                page().querySelector('#reports button').click();
                await pause(250);
            }
            await navigate('/denied/diagnostics-demo.html?action=worker');
            await until(() => page().querySelector('#status')?.textContent.includes('storage unavailable')
                && page().querySelector('#reports button'), 'in-memory export');
            page().querySelector('#reports button').click();
            await pause(250);
            const examples = await (await fetch('/expected')).json();
            for (const [name, expected] of Object.entries(examples)) {
                await navigate('/' + name + '/' + name + '.html');
                await until(() => page().querySelector('#output')?.value.trim() === expected, name);
            }
            return 'ok';
        })().catch(e => String(e) + '\\n' + (e.stack || '')).then(body => fetch('/result', {method:'POST', body}));
        </script>
        """;

    @Override
    public void run(String[] args) throws Exception {
        Path project = Path.of(args[0]), source = Path.of(args[1]);
        Path output = Files.createTempDirectory(Files.createDirectories(Path.of(args[2])), "run-");
        var result = new CompletableFuture<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Path web = project.resolve("web").resolve(args[3]);
        serve(server, "/diagnostics", web);
        serve(server, "/denied", web);
        String denied = Files.readString(web.resolve("diagnostics-demo.html")).replace("<script src=",
                "<script>Object.defineProperty(window, 'indexedDB', {get() {throw Error('storage denied')}})</script><script src=");
        server.createContext("/denied/diagnostics-demo.html", exchange -> {
            try(exchange) {
                byte[] body = denied.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html");
                exchange.getResponseHeaders().set("Cross-Origin-Embedder-Policy", "require-corp");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        Map<String, String> expected = new LinkedHashMap<>();
        for(int i = 5; i < args.length; i += 3) {
            serve(server, "/" + args[i], Path.of(args[i + 1]));
            expected.put(args[i], Files.readString(Path.of(args[i + 2])).replace("\r\n", "\n").strip());
        }
        server.createContext("/result", exchange -> {
            try(exchange) {
                result.complete(new String(exchange.getRequestBody().readNBytes(65536), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.createContext("/", exchange -> {
            try(exchange) {
                boolean driver = exchange.getRequestURI().getPath().equals("/");
                byte[] body = (driver ? DRIVER : Json.write(expected)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", driver ? "text/html; charset=utf-8" : "application/json; charset=utf-8");
                exchange.getResponseHeaders().set("Cross-Origin-Opener-Policy", "same-origin");
                exchange.getResponseHeaders().set("Cross-Origin-Embedder-Policy", "require-corp");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        Path profile = Files.createTempDirectory(".jnative-stage-web-browser-");
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var browser = launch(args[4], profile, output, url);
            try {
                String response = result.get(150, TimeUnit.SECONDS);
                if(!response.equals("ok")) throw new AssertionError(response);
            } finally {
                var children = browser.descendants().toList();
                browser.destroy();
                if(!browser.waitFor(4, TimeUnit.SECONDS)) browser.destroyForcibly().waitFor();
                children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            }
        } finally {
            server.stop(0);
            // Windows may release SQLite handles after the browser process exits.
            for(int attempt = 0; attempt < 20; attempt++) {
                try {
                    ProjectFiles.removeStaging(profile);
                    break;
                } catch(FileSystemException busy) {
                    if(attempt == 19) System.err.println("Browser profile still in use: " + profile);
                    else Thread.sleep(150);
                }
            }
        }

        var found = new HashSet<String>();
        int renderReports = 0;
        var sourceLines = Files.readAllLines(source);
        int trap = lineOf(sourceLines, "Deliberate Wasm trap"), construction = lineOf(sourceLines, "throw jnative::NativeException");
        try(var files = Files.newDirectoryStream(output, "*.json")) {
            for(Path file : files) {
                var report = Json.object(Json.read(Files.readString(file)));
                String name = report.get("event") + "/" + report.get("threadName");
                if(name.equals("exception/main") && Json.array(report.get("managedFrames")).isEmpty())
                    throw new AssertionError("Missing managed exception frames");
                if(name.equals("crash/render")) renderReports++;
                found.add(name);
                var buffer = new ByteArrayOutputStream();
                try(var log = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
                    int code = Main.execute(new String[]{"decode", "--report", file.toString(), "--symbols",
                            project.resolve("diagnostics").toString()}, log, log);
                    String text = buffer.toString(StandardCharsets.UTF_8);
                    int line = name.startsWith("crash/") ? trap : construction;
                    if(code != 0 || !text.lines().anyMatch(value -> value.matches(".*user/demo\\.cpp:" + line + "(:.*)?")))
                        throw new AssertionError(name + " expected demo.cpp:" + line + "\n" + text);
                    boolean hasOffsets = Json.array(report.get("frames")).stream().map(Json::object)
                            .anyMatch(frame -> frame.containsKey("fileOffset"));
                    if(name.startsWith("crash/") && hasOffsets && !text.contains(" at user/demo.cpp:" + trap + ":"))
                        throw new AssertionError("The actual Wasm instruction did not resolve\n" + text);
                    Files.writeString(output.resolve(file.getFileName() + ".txt"), text);
                    System.out.println(name + " -> user/demo.cpp:" + line + "  " + file);
                }
                if(name.equals("crash/main")) verifyPartialAndMismatched(report, project.resolve("diagnostics"));
            }
        }
        if(renderReports != 2 || !found.equals(Set.of("crash/render", "crash/main", "exception/main")))
            throw new AssertionError("Unexpected downloaded reports: " + found);
        System.out.println("Verified browser output for " + String.join(", ", expected.keySet()) + ".");
    }

    private static void verifyPartialAndMismatched(Map<String, Object> original, Path symbols) throws Exception {
        var partial = new LinkedHashMap<>(original);
        partial.remove("faultSite");
        partial.put("status", "partial");
        partial.put("frames", List.of(Map.of("type", "browser", "detail", "Unknown browser stack format")));
        Path input = Files.createTempFile("jnative-partial-", ".json");
        try(var buffer = new ByteArrayOutputStream(); var log = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            String[] decode = {"decode", "--report", input.toString(), "--symbols", symbols.toString()};
            Files.writeString(input, Json.write(partial));
            if(Main.execute(decode, log, log) != 0 || !buffer.toString(StandardCharsets.UTF_8).contains("Unknown browser stack format"))
                throw new AssertionError("Partial report lost its original evidence");
            partial.put("sha256", "0".repeat(64));
            Files.writeString(input, Json.write(partial));
            if(Main.execute(decode, log, log) == 0) throw new AssertionError("Accepted mismatched Wasm image");
        } finally {
            Files.deleteIfExists(input);
        }
    }

    private static int lineOf(List<String> lines, String marker) {
        for(int i = 0; i < lines.size(); i++) if(lines.get(i).contains(marker)) return i + 1;
        throw new AssertionError(marker);
    }

    private static void serve(HttpServer server, String prefix, Path directory) {
        var files = SimpleFileServer.createFileHandler(directory.toAbsolutePath());
        server.createContext(prefix + "/", exchange -> {
            exchange.getResponseHeaders().set("Cross-Origin-Opener-Policy", "same-origin");
            exchange.getResponseHeaders().set("Cross-Origin-Embedder-Policy", "require-corp");
            files.handle(exchange);
        });
    }

    private static Process launch(String executable, Path profile, Path downloads, String url) throws Exception {
        boolean firefox = executable.toLowerCase(Locale.ROOT).contains("firefox");
        if(executable.equals("chrome") && System.getenv("ProgramFiles") != null)
            executable = Path.of(System.getenv("ProgramFiles"), "Google/Chrome/Application/chrome.exe").toString();
        ProcessBuilder browser;
        if(firefox) {
            Files.writeString(profile.resolve("user.js"), """
                    user_pref("browser.download.folderList", 2);
                    user_pref("browser.download.dir", %s);
                    user_pref("browser.helperApps.neverAsk.saveToDisk", "application/json");
                    user_pref("browser.download.always_ask_before_handling_new_types", false);
                    """.formatted(Json.write(downloads.toString())));
            browser = new ProcessBuilder(executable, "-headless", "-no-remote", "-profile", profile.toString(), url);
        } else {
            Files.createDirectory(profile.resolve("Default"));
            Files.writeString(profile.resolve("Default/Preferences"), Json.write(Map.of("download",
                    Map.of("default_directory", downloads.toString(), "prompt_for_download", false),
                    "profile", Map.of("default_content_setting_values", Map.of("automatic_downloads", 1)))));
            browser = new ProcessBuilder(executable, "--headless", "--no-first-run", "--user-data-dir=" + profile, url);
        }
        return browser.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }
}
