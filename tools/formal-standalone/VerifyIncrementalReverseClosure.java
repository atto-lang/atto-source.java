import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Method;
import java.util.Comparator;
import javax.tools.ToolProvider;

/**
 * Extract and execute the compiler's actual reverse-dependency construction and
 * queue loop, without compiling unrelated compiler dependencies. This is a
 * scoped algorithm correspondence check, not full compiler refinement.
 */
public final class VerifyIncrementalReverseClosure {
    private static String between(String source, String begin, String end) {
        int a = source.indexOf(begin);
        if (a < 0 || source.indexOf(begin, a + 1) >= 0)
            throw new AssertionError("missing or ambiguous beginning: " + begin);
        int b = source.indexOf(end, a + begin.length());
        if (b < 0 || source.indexOf(end, b + 1) >= 0)
            throw new AssertionError("missing or ambiguous ending: " + end);
        return source.substring(a, b);
    }
    private static int oracle(int n, int graph, int dirty, int abi) {
        int[] reachable = new int[n];
        for (int i = 0; i < n; ++i)
            reachable[i] = ((graph >>> (i * n)) & ((1 << n) - 1)) | (1 << i);
        for (int k = 0; k < n; ++k)
            for (int i = 0; i < n; ++i)
                if ((reachable[i] & (1 << k)) != 0) reachable[i] |= reachable[k];
        int result = dirty;
        for (int i = 0; i < n; ++i)
            if ((reachable[i] & abi) != 0) result |= 1 << i;
        return result;
    }
    private static void check(Method run, int n, int graph, int dirty, int abi, boolean reverse)
            throws ReflectiveOperationException {
        int expected = oracle(n, graph, dirty, abi);
        int actual = (Integer) run.invoke(null, n, graph, dirty, abi, reverse);
        if (actual != expected)
            throw new AssertionError("closure mismatch n=" + n + " graph=" + graph
                + " dirty=" + dirty + " abi=" + abi + " reverse=" + reverse
                + " expected=" + expected + " actual=" + actual);
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("supply IncrementalCompiler.java");
        String compiler = Files.readString(Path.of(args[0]));
        String queue = between(compiler,
            "        Map<String, Set<String>> reverse = reverseDependencies(dependencies);",
            "        LinkedHashMap<String, CompiledUnit> next =");
        String helper = between(compiler,
            "    private static Map<String, Set<String>> reverseDependencies(Map<String, Set<String>> dependencies) {",
            "    private static String packageId(String unitId) {");
        String prefix = """
            import java.util.*;
            public final class ExtractedReverseClosure {
                public static int run(int n, int graph, int dirtyMask, int abiMask, boolean descending) {
                    Map<String, Set<String>> dependencies = new LinkedHashMap<>();
                    LinkedHashSet<String> dirty = new LinkedHashSet<>();
                    LinkedHashSet<String> abiChanged = new LinkedHashSet<>();
                    for (int k = 0; k < n; k++) {
                        int i = descending ? n - 1 - k : k;
                        String id = "u" + i;
                        Set<String> imports = new LinkedHashSet<>();
                        for (int l = 0; l < n; l++) {
                            int j = descending ? n - 1 - l : l;
                            if ((graph & (1 << (i * n + j))) != 0) imports.add("u" + j);
                        }
                        dependencies.put(id, imports);
                        if ((dirtyMask & (1 << i)) != 0) dirty.add(id);
                        if ((abiMask & (1 << i)) != 0) abiChanged.add(id);
                    }
                    Map<String, Set<String>> original = new LinkedHashMap<>();
                    dependencies.forEach((k,v) -> original.put(k, Set.copyOf(v)));
                    Set<String> originalAbi = Set.copyOf(abiChanged);
            """;
        String suffix = """
                    if (!original.equals(dependencies) || !originalAbi.equals(abiChanged))
                        throw new AssertionError("input mutation");
                    int result = 0;
                    for (String id : dirty) {
                        int i = Integer.parseInt(id.substring(1));
                        if (i < 0 || i >= n || !dependencies.containsKey(id))
                            throw new AssertionError("unknown dirty unit");
                        result |= 1 << i;
                    }
                    return result;
                }
            """;
        Path temp = Files.createTempDirectory("incremental-closure-");
        try {
            Path source = temp.resolve("ExtractedReverseClosure.java");
            Files.writeString(source, prefix + queue + suffix + helper + "\n}\n");
            var javac = ToolProvider.getSystemJavaCompiler();
            if (javac == null || javac.run(null, null, null, "--release", "21", "-Xlint:all",
                    "-Werror", "-d", temp.toString(), source.toString()) != 0)
                throw new AssertionError("extracted production algorithm failed compilation");
            try (var loader = new URLClassLoader(new java.net.URL[]{temp.toUri().toURL()})) {
                Method run = loader.loadClass("ExtractedReverseClosure").getMethod("run",
                    int.class, int.class, int.class, int.class, boolean.class);
                long exhaustive = 0, four = 0;
                for (int graph = 0; graph < 512; graph++)
                    for (int dirty = 0; dirty < 8; dirty++)
                        for (int abi = 0; abi < 8; abi++) {
                            if ((abi & dirty) != abi) continue;
                            check(run, 3, graph, dirty, abi, false);
                            check(run, 3, graph, dirty, abi, true);
                            exhaustive += 2;
                        }
                for (int graph = 0; graph < 65536; graph++) {
                    check(run, 4, graph, 5, 0, false);
                    four++;
                    for (int i = 0; i < 4; i++) {
                        int abi = 1 << i;
                        check(run, 4, graph, abi | (1 << ((i + 1) % 4)), abi, (i & 1) != 0);
                        four++;
                    }
                }
                if (exhaustive != 27648 || four != 327680)
                    throw new AssertionError("incomplete inventory");
                System.out.println("INCREMENTAL_REVERSE_CLOSURE_REFINEMENT_PASS three=" + exhaustive
                    + " four=" + four + " total=" + (exhaustive + four));
            }
        } finally {
            try (var paths = Files.walk(temp)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
