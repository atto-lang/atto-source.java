package dev.oreslang.launcher;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Shared, bounded execution of the explicitly selected local AOT toolchain. */
final class AotBuildTools {
    private AotBuildTools() {}

    static Path configured(String key) throws IOException {
        String value = System.getenv(key);
        if (value == null || !Path.of(value).isAbsolute())
            throw new IOException(key + " must be an absolute path");
        return Path.of(value).toRealPath();
    }

    static void runTool(Path directory, String... command) throws IOException, InterruptedException {
        ProcessBuilder tool = new ProcessBuilder(command).directory(directory.toFile());
        tool.redirectError(ProcessBuilder.Redirect.INHERIT);
        tool.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        var env = tool.environment();
        env.clear();
        env.put("PATH", "/usr/bin:/bin");
        env.put("HOME", directory.toString());
        env.put("TMPDIR", directory.toString());
        env.put("LC_ALL", "C.UTF-8");
        Process child = tool.start();
        try {
            child.getOutputStream().close();
            if (!child.waitFor(10, TimeUnit.MINUTES)) throw new IOException("compiler timed out");
            if (child.exitValue() != 0) throw new IOException("compiler failed with exit " + child.exitValue());
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }
}
