import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Trusted build-time emitter. Only a checked plan and hex digest enter source. */
final class EmitSession {
    public static void main(String[] args) throws IOException {
        if (args.length != 2 || !args[0].matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("E_NATIVE_DIGEST");
        }
        byte[] raw;
        try (var input = Files.newInputStream(Path.of(args[1]))) {
            raw = input.readNBytes(197);
        }
        String plan = new String(raw, StandardCharsets.US_ASCII);
        if (!plan.matches("(?:[apcsv][0-9]{2}){1,64}r[0-9]{2}\\n")) {
            throw new IllegalArgumentException("E_NATIVE_PLAN");
        }
        System.out.print("""
            import java.lang.foreign.*;
            import static java.lang.foreign.ValueLayout.*;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Path;
            import java.util.Arrays;

            final class AttoSession {
                private static final String DIGEST = "%s";
                private static final String PLAN = "%s";

                private static MemorySegment text(Arena arena, String s) {
                    byte[] b = s.getBytes(StandardCharsets.UTF_8);
                    return arena.allocate(b.length+1L, 1L)
                        .copyFrom(MemorySegment.ofArray(Arrays.copyOf(b, b.length+1)));
                }

                private static int run(String[] args) throws Throwable {
                    if (args.length != 9 || !"regular".equals(args[0]) ||
                        !"archive_store".equals(args[1]) || !"session_blocking".equals(args[2]) ||
                        !DIGEST.equals(args[3])) return 1;
                    for (int i = 4; i <= 7; ++i) {
                        if (!args[i].startsWith("/") || args[i].indexOf(0xfffd) >= 0) return 1;
                    }
                    if (!args[8].matches("0|[1-9][0-9]{0,6}") ||
                        Integer.parseInt(args[8]) > 1048576) return 1;
                    try (Arena arena = Arena.ofConfined()) {
                        var library = SymbolLookup.libraryLookup(
                            Path.of(System.getProperty("atto.session.library")), arena);
                        var symbol = library.find("atto_native_launch_session").orElseThrow();
                        var signature = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS,
                                                              ADDRESS, ADDRESS, ADDRESS, ADDRESS);
                        var call = Linker.nativeLinker().downcallHandle(symbol, signature);
                        var argv = arena.allocate(11L * ADDRESS.byteSize(), ADDRESS.byteAlignment());
                        argv.setAtIndex(ADDRESS, 0, text(arena, "AttoSession"));
                        for (int i = 0; i < args.length; ++i)
                            argv.setAtIndex(ADDRESS, i+1, text(arena, args[i]));
                        argv.setAtIndex(ADDRESS, 10, MemorySegment.NULL);
                        return (int)call.invokeExact(10, argv, text(arena,"archive_store"),
                            text(arena,"session_blocking"), text(arena,DIGEST), text(arena,PLAN));
                    }
                }

                public static void main(String[] args) {
                    int status;
                    try { status = run(args); }
                    catch (Throwable failure) { status = 70; }
                    System.exit(status);
                }
            }
            """.formatted(args[0], plan.stripTrailing()));
    }
}
