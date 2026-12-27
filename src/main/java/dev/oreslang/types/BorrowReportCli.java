package dev.oreslang.types;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code --emit-borrow-report <source.atto>... --out <report.jsonl> [--compiler-git-sha SHA]}.
 * Writes one {@link BorrowReportV1} line per checked function, for
 * {@code atto-borrow-conform cross-check} in atto-lang/atto-borrow-checker.rs.
 */
public final class BorrowReportCli {
    private static final int MAX_SOURCE_BYTES = 1 << 20;

    private BorrowReportCli() { }

    public static void main(String[] args) { System.exit(run(args, System.out, System.err)); }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 1 && args[0].equals("--help")) {
            out.println("Usage: BorrowReportCli --emit-borrow-report <source.atto>... --out <report.jsonl>"
                    + " [--compiler-git-sha SHA]");
            return 0;
        }
        if (args.length < 4 || !args[0].equals("--emit-borrow-report")) {
            err.println("Invalid arguments; use --help");
            return 2;
        }
        String output = null;
        String sha = "unknown";
        java.util.List<String> sources = new java.util.ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--out") && i + 1 < args.length) output = args[++i];
            else if (args[i].equals("--compiler-git-sha") && i + 1 < args.length) sha = args[++i];
            else sources.add(args[i]);
        }
        if (output == null || sources.isEmpty()) {
            err.println("Invalid arguments; use --help");
            return 2;
        }
        StringBuilder report = new StringBuilder();
        for (String source : sources) {
            try {
                byte[] bytes = Files.readAllBytes(Path.of(source));
                if (bytes.length > MAX_SOURCE_BYTES) {
                    err.println("Source budget exceeded: " + source);
                    return 2;
                }
                report.append(BorrowReportV1.report(new String(bytes, StandardCharsets.UTF_8), source, sha));
            } catch (IOException e) {
                err.println("Cannot read " + source + ": " + e.getMessage());
                return 2;
            }
        }
        try {
            Files.writeString(Path.of(output), report, StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("Cannot write " + output + ": " + e.getMessage());
            return 2;
        }
        return 0;
    }
}
