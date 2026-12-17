package com.github.xpenatan.jnative.tests;

import com.github.xpenatan.jnative.BuildType;
import com.github.xpenatan.jnative.NativeArtifactKind;
import com.github.xpenatan.jnative.NativeBuilder;
import com.github.xpenatan.jnative.NativePlatform;
import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("web")
class WebBuildTest {
    @TempDir
    Path temporary;

    @Test
    void runsHelloWorldPackage() throws Exception {
        Path page = Path.of(System.getProperty("jnative.helloWorldPage"));
        String expected = Files.readString(Path.of(System.getProperty("jnative.helloWorldOutput"))).strip();
        verifyBrowserOutput(page, expected);
    }

    @Test
    void runsPackagedWorkerInBrowser() throws Exception {
        var result = NativeBuilder.create()
                .classpath(Path.of(WebProgram.class.getProtectionDomain().getCodeSource().getLocation().toURI()))
                .mainClass(WebProgram.class.getName())
                .buildRoot(Path.of(System.getProperty("jnative.webBuildRoot")))
                .platform(NativePlatform.WEB)
                .buildType(BuildType.valueOf(System.getProperty("jnative.buildType").toUpperCase(Locale.ROOT)))
                .timeout(Duration.ofMinutes(5))
                .build();
        assertEquals(NativeArtifactKind.PACKAGE, result.artifact().kind());
        Path page = result.artifact().path();
        assertEquals("app.html", page.getFileName().toString());
        assertTrue(result.outputFiles().containsAll(Set.of(page.resolveSibling("app.js"), page.resolveSibling("app.wasm"))));

        // Serve only the reported deployment files, as a caller packaging a build would.
        Path site = Files.createDirectory(temporary.resolve("site"));
        for(Path file : result.outputFiles())
            Files.copy(file, site.resolve(file.getFileName()));
        verifyBrowserOutput(site.resolve("app.html"), "Emscripten worker returned 42");
    }

    private void verifyBrowserOutput(Path page, String expected) throws Exception {
        assertTrue(Files.isRegularFile(page), page.toString());
        byte[] driver = """
                <!doctype html><iframe src="%s"></iframe>
                <script>
                  const timer = setInterval(() => {
                    const text = frames[0].document.querySelector('#output')?.value.trim();
                    if (text) {
                      clearInterval(timer);
                      fetch('/result', {method: 'POST', body: text});
                    }
                  }, 50);
                </script>
                """.formatted(page.getFileName()).getBytes(StandardCharsets.UTF_8);
        var output = new CompletableFuture<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var files = server.createContext("/", SimpleFileServer.createFileHandler(page.getParent()));
        var check = server.createContext("/check.html", exchange -> {
            try(exchange) {
                exchange.getResponseHeaders().set("Content-Type", "text/html");
                exchange.sendResponseHeaders(200, driver.length);
                exchange.getResponseBody().write(driver);
            }
        });
        var headers = Filter.beforeHandler("Enable shared WebAssembly memory", exchange -> {
            exchange.getResponseHeaders().set("Cross-Origin-Opener-Policy", "same-origin");
            exchange.getResponseHeaders().set("Cross-Origin-Embedder-Policy", "require-corp");
        });
        files.getFilters().add(headers);
        check.getFilters().add(headers);
        server.createContext("/result", exchange -> {
            try(exchange) {
                output.complete(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var browser = new ProcessBuilder(System.getProperty("jnative.webBrowser"), "--headless",
                    "--no-first-run", "--user-data-dir=" + temporary.resolve("profile"),
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/check.html")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                assertEquals(expected, output.get(45, TimeUnit.SECONDS));
            } finally {
                browser.destroy();
                if(!browser.waitFor(5, TimeUnit.SECONDS)) browser.destroyForcibly().waitFor();
            }
        } finally {
            server.stop(0);
        }
    }
}
