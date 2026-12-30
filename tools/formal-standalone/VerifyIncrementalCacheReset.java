import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.util.*;
import javax.tools.ToolProvider;

/** Executes verbatim cache selection, publication, empty reset and clear blocks
 * with typed dummy values; this is not full compiler transaction execution. */
public final class VerifyIncrementalCacheReset {
    private static String extract(String source, String begin, String end) {
        int a = source.indexOf(begin);
        if (a < 0 || source.indexOf(begin, a + 1) >= 0)
            throw new AssertionError("missing/ambiguous start: " + begin);
        int b = source.indexOf(end, a + begin.length());
        if (b < 0) throw new AssertionError("missing end: " + end);
        return source.substring(a, b);
    }
    private static int count(String source, String needle) {
        return source.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }
    private static List<Object> expected(int[] generation, int[] layout) {
        List<Object> out = new ArrayList<>();
        for (int kind = 0; kind < 3; kind++)
            for (int profile = 0; profile < 2; profile++) {
                int g = generation[profile];
                String token = switch (kind) { case 0 -> "C"; case 1 -> "P"; default -> "B"; };
                out.add(g == 0 ? Map.of() : Map.of("u" + g, token + g));
            }
        out.add(layout[0]); out.add(layout[1]);
        return out;
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("supply IncrementalCompiler.java");
        String source = Files.readString(Path.of(args[0]));
        if (count(source, "public synchronized BuildResult compile(") != 3
                || count(source, "public synchronized BuildResult compileStrictAtto(") != 3
                || count(source, "public synchronized void clear()") != 1
                || count(source, "compileWithProfile(") != 5)
            throw new AssertionError("public monitor entry or helper call inventory changed");
        String fields = extract(source,
                "    private final Map<String, CompiledUnit> cache =",
                "    // Raw AST is the input");
        String selection = extract(source,
                "        Map<String, CompiledUnit> selectedCache =",
                "        boolean sameLayout =");
        String empty = extract(source,
                "            // The input map is a complete source snapshot",
                "            return new BuildResult(Map.of(),");
        String publish = extract(source,
                "        // Publish syntax, imported bindings and checked units together ONLY",
                "        return new BuildResult(");
        String reset = extract(source,
                "    public synchronized void clear() {",
                "    /**\n     * Resolves named cross-file contract imports");
        String prefix = """
            import java.util.*;
            public final class ExtractedCacheReset {
                record CompiledUnit(String token) {}
                record ParsedUnit(String token) {}
                static final class Ast { record ImportDecl(String token) {} }
                record PackageLayout(int id) { static final PackageLayout NONE = new PackageLayout(0); }
            """;
        String wrapper = """
                public synchronized void apply(int op, int generation) {
                    if (op == 6) { clear(); return; }
                    boolean strictAtto = (op & 1) != 0;
                    PackageLayout layout = new PackageLayout(generation);
            """;
        String stage = """
                    if (op < 2) {
                        String id = "u" + generation;
                        Map<String, CompiledUnit> next = Map.of(id, new CompiledUnit("C" + generation));
                        Map<String, ParsedUnit> stagedParsed = Map.of(id, new ParsedUnit("P" + generation));
                        Map<String, List<ImportBinding>> resolvedBindings = Map.of(id,
                            List.of(new ImportBinding(new Ast.ImportDecl("B" + generation), id)));
            """;
        String inspect = """
                private static <T> Map<String,String> view(Map<String,T> m,
                        java.util.function.Function<T,String> f) {
                    Map<String,String> out = new HashMap<>();
                    m.forEach((k,v) -> out.put(k, f.apply(v)));
                    return Map.copyOf(out);
                }
                public synchronized List<Object> inspect() {
                    return List.of(view(cache, CompiledUnit::token), view(strictAttoCache, CompiledUnit::token),
                        view(parsedCache, ParsedUnit::token), view(strictAttoParsedCache, ParsedUnit::token),
                        view(importBindingCache, x -> x.get(0).declaration().token()),
                        view(strictAttoImportBindingCache, x -> x.get(0).declaration().token()),
                        legacyLayout.id(), strictLayout.id());
                }
            }
            """;
        String generated = prefix + fields + wrapper + selection
                + "if (op >= 4) return;\nif (op >= 2) {\n" + empty
                + "return;\n}\n" + stage + publish + "}\n}\n" + reset + inspect;
        Path tmp = Files.createTempDirectory("cache-reset-");
        try {
            Path file = tmp.resolve("ExtractedCacheReset.java");
            Files.writeString(file, generated);
            var javac = ToolProvider.getSystemJavaCompiler();
            if (javac == null || javac.run(null, null, null, "--release", "21", "-Xlint:all",
                    "-Werror", "-d", tmp.toString(), file.toString()) != 0)
                throw new AssertionError("extracted production blocks failed compilation");
            try (var loader = new URLClassLoader(new java.net.URL[]{tmp.toUri().toURL()})) {
                Class<?> cls = loader.loadClass("ExtractedCacheReset");
                Method apply = cls.getMethod("apply", int.class, int.class);
                Method snapshot = cls.getMethod("inspect");
                long histories = 0, prefixes = 0;
                long[] ops = new long[7];
                for (int history = 0; history < 117649; history++) {
                    Object instance = cls.getConstructor().newInstance();
                    int[] gen = new int[2], layouts = new int[2];
                    if (!snapshot.invoke(instance).equals(expected(gen, layouts)))
                        throw new AssertionError("initial state");
                    int code = history;
                    for (int step = 1; step <= 6; step++) {
                        int op = code % 7; code /= 7; ops[op]++;
                        int p = op & 1;
                        if (op < 2) { gen[p] = step; layouts[p] = step; }
                        else if (op < 4) { gen[p] = 0; layouts[p] = step; }
                        else if (op == 6) { Arrays.fill(gen, 0); Arrays.fill(layouts, 0); }
                        // Rejection is a modeled pre-publication no-op, not a real compiler failure.
                        apply.invoke(instance, op, step);
                        if (!snapshot.invoke(instance).equals(expected(gen, layouts)))
                            throw new AssertionError("history=" + history + " step=" + step + " op=" + op);
                        prefixes++;
                    }
                    histories++;
                }
                if (histories != 117649 || prefixes != 705894
                        || Arrays.stream(ops).anyMatch(x -> x != 100842))
                    throw new AssertionError("incomplete inventory");
                System.out.println("INCREMENTAL_CACHE_RESET_PASS histories=" + histories
                        + " prefixes=" + prefixes + " eachOp=" + ops[0]);
            }
        } finally {
            try (var paths = Files.walk(tmp)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
