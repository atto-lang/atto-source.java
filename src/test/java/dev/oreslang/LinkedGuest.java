package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/** Runs one guest source the way the launcher does, so library imports are linked. */
final class LinkedGuest {
    private LinkedGuest() { }

    static String run(String source) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        run(source, output);
        return output.toString(StandardCharsets.UTF_8);
    }

    static void run(String source, ByteArrayOutputStream output) throws Exception {
        Path directory = Files.createTempDirectory("linked-guest-");
        Path entry = directory.resolve("main.atto");
        try {
            Files.writeString(entry, source);
            LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                    Set.of(), Map.of(), output, new ByteArrayOutputStream());
        } finally {
            Files.deleteIfExists(entry);
            Files.deleteIfExists(directory);
        }
    }
}
