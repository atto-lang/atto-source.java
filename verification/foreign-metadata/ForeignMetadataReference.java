import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.spi.ToolProvider;

/** Test-only metadata characterization, not a production binding generator. */
public final class ForeignMetadataReference {
    static final String KEY = "atto.foreign.fixture.initialized";
    static final String NAME = "fixture.ForeignMath";
    static String inspect(Path root) throws Exception {
        var output = new StringWriter();
        var errors = new StringWriter();
        int result = ToolProvider.findFirst("javap").orElseThrow().run(
                new PrintWriter(output), new PrintWriter(errors),
                "-classpath", root.toString(), "-s", "-public", NAME);
        if (result != 0 || !errors.toString().isBlank()) throw new AssertionError(errors.toString());
        return output.toString();
    }
    static boolean matches(String metadata, String declaration, String descriptor) {
        String[] lines = metadata.lines().map(String::strip).toArray(String[]::new);
        int count = 0;
        for (int i = 0; i + 1 < lines.length; i++) {
            if (lines[i].equals(declaration) && lines[i+1].equals("descriptor: " + descriptor)) count++;
        }
        return count == 1;
    }
    static void require(boolean value) { if (!value) throw new AssertionError("metadata mismatch"); }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("atto-metadata-reference-");
        try {
            System.clearProperty(KEY);
            Path src = root.resolve("ForeignMath.java");
            Files.writeString(src, """
                    package fixture;
                    public final class ForeignMath {
                        static { System.setProperty("atto.foreign.fixture.initialized", "yes"); }
                        public static long combine(long a, long b) { return Math.addExact(Math.multiplyExact(a,3L),b); }
                        public static int combine(int a, int b) { return -1; }
                        public long instance(long a, long b) { return a+b; }
                    }
                    """);
            require(javax.tools.ToolProvider.getSystemJavaCompiler().run(null,null,null,"-d",root.toString(),src.toString()) == 0);
            String metadata = inspect(root);
            require(System.getProperty(KEY) == null);
            require(matches(metadata,"public static long combine(long, long);","(JJ)J"));
            require(matches(metadata,"public static int combine(int, int);","(II)I"));
            require(!matches(metadata,"public static long combine(long, long);","(II)I"));
            require(!matches(metadata,"public static long instance(long, long);","(JJ)J"));
            require(!matches(metadata,"public static long missing(long, long);","(JJ)J"));
            try (var loader = new URLClassLoader(new java.net.URL[]{root.toUri().toURL()}, null)) {
                Class<?> type = Class.forName(NAME, false, loader);
                require(System.getProperty(KEY) == null);
                Object result = type.getMethod("combine",long.class,long.class).invoke(null,11L,9L);
                require(result.equals(42L));
                require("yes".equals(System.getProperty(KEY)));
            }
            System.out.println("FOREIGN_METADATA_REFERENCE_PASS overloads=2 negative=3 inert_discovery=true invocation=42");
        } finally {
            System.clearProperty(KEY);
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
