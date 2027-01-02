package dev.oreslang.types;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code --emit-borrow-report <source.atto>... --out <report.jsonl> [--compiler-git-sha SHA] [--cache-dir DIR]
 * [--strict-atto-standalone] [--link-imports]}.
 *
 * <p>{@code --link-imports} runs the linked compiler on a source that has imports, and
 * reports its verdicts without graphs. Without it such a source is an error.
 *
 * <p>{@code --cache-dir} makes re-exports incremental per source file. A file's
 * report depends only on its bytes, its path, the stated git SHA, the strict
 * switch and the compiler itself, so the key is SHA-256 over exactly those, where the compiler
 * is identified by the hash of the class files or jar it was loaded from. An
 * unchanged file is a hit with byte-identical output; any compiler change
 * invalidates every entry. Undecodable entries are misses and are rewritten.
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
                    + " [--compiler-git-sha SHA] [--cache-dir DIR]"
                    + " [--strict-atto-standalone] [--link-imports]");
            out.println("Each source must be standalone, unless --link-imports is given.");
            return 0;
        }
        if (args.length < 4 || !args[0].equals("--emit-borrow-report")) {
            err.println("Invalid arguments; use --help");
            return 2;
        }
        String output = null;
        String sha = "unknown";
        boolean strictStandalone = false;
        boolean linkImports = false;
        Path cacheDir = null;
        java.util.List<String> sources = new java.util.ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--out") && i + 1 < args.length) output = args[++i];
            else if (args[i].equals("--compiler-git-sha") && i + 1 < args.length) sha = args[++i];
            else if (args[i].equals("--strict-atto-standalone")) strictStandalone = true;
            else if (args[i].equals("--link-imports")) linkImports = true;
            else if (args[i].equals("--cache-dir") && i + 1 < args.length) cacheDir = Path.of(args[++i]);
            else sources.add(args[i]);
        }
        // A cached report or the standalone profile would ignore what is imported.
        if (output == null || sources.isEmpty() || linkImports && (cacheDir != null || strictStandalone)) {
            err.println("Invalid arguments; use --help");
            return 2;
        }
        BorrowReportCache cache = null;
        if (cacheDir != null) {
            try {
                cache = new BorrowReportCache(cacheDir);
            } catch (IOException e) {
                err.println("Cannot use cache " + cacheDir + ": " + e.getMessage());
                return 2;
            }
        }
        final String gitSha = sha;
        StringBuilder report = new StringBuilder();
        for (String source : sources) {
            try {
                byte[] bytes = Files.readAllBytes(Path.of(source));
                if (bytes.length > MAX_SOURCE_BYTES) {
                    err.println("Source budget exceeded: " + source);
                    return 2;
                }
                String text = new String(bytes, StandardCharsets.UTF_8);
                boolean strict = strictStandalone;
                if (linkImports && BorrowReportV1.hasImports(text)) {
                    report.append(BorrowReportV1.reportLinked(Path.of(source), source, gitSha));
                    continue;
                }
                report.append(cache == null ? BorrowReportV1.report(text, source, gitSha, strict)
                        : cache.report(bytes, source, gitSha, strict,
                                () -> BorrowReportV1.report(text, source, gitSha, strict)));
            } catch (BorrowReportV1.UnlinkedSource e) {
                err.println(source + ": " + e.getMessage());
                return 2;
            } catch (IOException e) {
                err.println("Cannot read " + source + ": " + e.getMessage());
                return 2;
            }
        }
        try {
            Files.writeString(Path.of(output), report, StandardCharsets.UTF_8);
            if (cache != null) err.println("borrow-report cache: " + cache.hits() + " hits, " + cache.misses() + " misses");
        } catch (IOException e) {
            err.println("Cannot write " + output + ": " + e.getMessage());
            return 2;
        }
        return 0;
    }
}
