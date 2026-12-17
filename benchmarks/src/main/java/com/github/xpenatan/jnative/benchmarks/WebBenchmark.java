package com.github.xpenatan.jnative.benchmarks;

import com.github.xpenatan.jnative.internal.Json;
import com.github.xpenatan.jnative.internal.ProjectFiles;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Runs either Emscripten executable in a fresh Chromium process with the same browser driver. */
final class WebBenchmark implements AutoCloseable {
    private static final String DRIVER = """
            <!doctype html><meta charset="utf-8"><script>
            const output = [], errors = [];
            let done = false;
            function finish(code) {
                if (done) return;
                done = true;
                const body = code || errors.length ? 'Exit ' + code + ': ' + errors.join('\\n') : output.join('\\n');
                fetch('/result', {method: 'POST', body});
            }
            addEventListener('error', e => { errors.push(e.message); finish(1); });
            addEventListener('unhandledrejection', e => { errors.push(e.reason); finish(1); });
            var Module = {
                arguments: %s,
                print: line => output.push(line),
                printErr: line => errors.push(line),
                onAbort: reason => { errors.push(reason); finish(1); },
                onExit: finish
            };
            </script><script src="%s" onerror="finish(1)"></script>
            """;
    private final Path profile;

    WebBenchmark(Path output) throws IOException {
        profile = Files.createTempDirectory(output, ".jnative-stage-browser-");
    }

    String run(Path wasm, List<String> arguments, long timeout) throws Exception {
        String script = wasm.getFileName().toString().replaceFirst("\\.wasm$", ".js");
        if(!script.matches("(generated|reference)\\.js") || !Files.isRegularFile(wasm.resolveSibling(script)))
            throw new IOException("Missing benchmark loader for " + wasm);
        byte[] driver = DRIVER.formatted(Json.write(arguments), script).getBytes(StandardCharsets.UTF_8);
        var result = new CompletableFuture<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var files = SimpleFileServer.createFileHandler(wasm.getParent());
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Cross-Origin-Opener-Policy", "same-origin");
            exchange.getResponseHeaders().set("Cross-Origin-Embedder-Policy", "require-corp");
            if(!exchange.getRequestURI().getPath().equals("/")) {
                files.handle(exchange);
                return;
            }
            try(exchange) {
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, driver.length);
                exchange.getResponseBody().write(driver);
            }
        });
        server.createContext("/result", exchange -> {
            try(exchange) {
                String body = new String(exchange.getRequestBody().readNBytes(4 * 1024 * 1024), StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(204, -1);
                result.complete(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var browser = new ProcessBuilder(executable(), "--headless", "--no-first-run", "--no-default-browser-check",
                    "--user-data-dir=" + profile, url).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                browser.onExit().thenRun(() -> result.completeExceptionally(new IOException("Browser exited before " + wasm)));
                String response = result.get(timeout, TimeUnit.SECONDS);
                if(!response.startsWith("BENCH,")) throw new IOException("Web benchmark failed: " + response);
                return response;
            } finally {
                var children = browser.descendants().toList();
                browser.destroy();
                if(!browser.waitFor(4, TimeUnit.SECONDS)) browser.destroyForcibly().waitFor();
                children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            }
        } finally {
            server.stop(0);
        }
    }

    private static String executable() {
        String configured = System.getProperty("jnative.webBrowser", "");
        if(!configured.isBlank()) return configured;
        if(System.getenv("ProgramFiles") != null)
            return Path.of(System.getenv("ProgramFiles"), "Google/Chrome/Application/chrome.exe").toString();
        if(System.getProperty("os.name").startsWith("Mac"))
            return "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
        return "google-chrome";
    }

    @Override
    public void close() throws Exception {
        for(int attempt = 0; ; attempt++) {
            try {
                ProjectFiles.removeStaging(profile);
                return;
            } catch(FileSystemException busy) {
                if(attempt == 19) throw busy;
                Thread.sleep(150);
            }
        }
    }
}
