package com.github.xpenatan.jnative.benchmarks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Runs a diagnostic probe with bounded execution and separate output streams. */
final class BenchmarkProcess {
    private static int sequence;

    private BenchmarkProcess() {}

    static String run(Path output, List<String> command, int seconds) throws Exception {
        String prefix = String.format(Locale.ROOT, "%03d", sequence++);
        Path stdout = output.resolve(prefix + ".out.log"), stderr = output.resolve(prefix + ".err.log");
        Files.writeString(output.resolve(prefix + ".command.txt"), String.join("\n", command));
        ProcessBuilder builder = new ProcessBuilder(command).directory(output.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        builder.environment().remove("JNATIVE_STATS");
        builder.environment().remove("JNATIVE_GC_INTERVAL");
        Process process = builder.start();
        process.getOutputStream().close();
        try {
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) throw new IOException("Timed out: " + command);
            if (process.exitValue() != 0) throw new IOException("Failed: " + command + "\n" + Files.readString(stderr)
                    + "\n" + Files.readString(stdout));
            return Files.readString(stdout);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }
}
