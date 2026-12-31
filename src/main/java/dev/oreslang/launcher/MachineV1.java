package dev.oreslang.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;

/** Host-only scalar export. The absolute checker executable is trusted build configuration. */
final class MachineV1 {
    private MachineV1() {}

    static int run(String[] args) throws IOException, InterruptedException {
        if (args.length != 2 || !Path.of(args[1]).isAbsolute()) {
            System.err.println("expected --machine-v1 /absolute/path/to/checker");
            return 2;
        }
        Process process = new ProcessBuilder(args[1], "projection")
                .redirectInput(ProcessBuilder.Redirect.INHERIT).start();
        try {
            // A valid reply is under 512 bytes, well below the pipe capacity.
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw new IOException("machine checker timed out");
            byte[] data = process.getInputStream().readNBytes(513);
            byte[] error = process.getErrorStream().readNBytes(513);
            if (data.length > 512 || error.length > 512) throw new IOException("machine reply too long");
            String diagnostic = new String(error, StandardCharsets.US_ASCII);
            if (process.exitValue() == 1 && data.length == 0 &&
                    diagnostic.matches("E_SM_[A-Z0-9_]+ at byte [0-9]+\\n")) {
                System.err.print(diagnostic);
                return 1;
            }
            if (process.exitValue() != 0 || error.length != 0) throw new IOException("machine checker failed");
            System.out.print(lower(new String(data, StandardCharsets.US_ASCII)));
            return System.out.checkError() ? 1 : 0;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static String lower(String line) throws IOException {
        if (!line.endsWith("\n") || line.length() > 512) throw invalid();
        String[] words = line.substring(0, line.length() - 1).split(" ", -1);
        if (words.length < 3 || words.length > 129 ||
                !words[0].equals("atto.scalar.projection.v1") || !words[1].matches("[1-4]")) throw invalid();
        int count = words[1].charAt(0) - '0';
        var params = new StringJoiner(", ");
        for (int i = 0; i < count; i++) params.add("long p" + i);
        var stack = new ArrayDeque<String>();
        for (int i = 2; i < words.length; i++) {
            String op = words[i];
            if (op.length() != 2) throw invalid();
            int slot = op.charAt(1) - '0';
            if (slot < 0 || slot >= count) throw invalid();
            if (op.charAt(0) == 'p') stack.push("p" + slot);
            else if (op.charAt(0) == 'z' && stack.size() >= 2) {
                String other = stack.pop();
                String zero = stack.pop();
                stack.push("(p" + slot + " == 0L ? " + zero + " : " + other + ")");
            } else throw invalid();
        }
        if (stack.size() != 1) throw invalid();
        return "final class Machine { static long entry(" + params + ") { return " + stack.pop() + "; } }\n";
    }

    private static IOException invalid() { return new IOException("invalid machine projection"); }
}
