package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exact shared .atto bytes; opt-in guest gate, not native AOT. */
final class SharedSequenceIndexCorpusIT {
    private record Case(String id, String blob, String stdout, String diagnostic) {}
    private static final List<Case> CASES = List.of(
        new Case("array-read-above-i32", "ed190900886d714831efdd9e2e279a8a7efd5d86", "", "array/list index outside supported signed 32-bit range"),
        new Case("array-read-negative-wrap", "6dc98cd09641a36d34c898d14bd17bb61781f355", "", "array/list index outside supported signed 32-bit range"),
        new Case("array-read-negative", "636e06e410015b6b6ff4746f22189c51b9940b47", "", "array/list/tuple index -1 outside length 2"),
        new Case("array-read-positive-wrap", "4b6de93f1b1737ed29759fd9df1b5160531ac060", "", "array/list index outside supported signed 32-bit range"),
        new Case("array-read-upper", "fbc5eeef778068fe8df04a1d566f373aee8ee9f2", "", "array/list/tuple index 2 outside length 2"),
        new Case("array-write-above-i32", "b8acb2319b48cb5a8fe4f90a2911629b5814c28a", "", "array/list index outside supported signed 32-bit range"),
        new Case("array-write-frame", "035144fbce78873376efd66d57274d4ae1c5440a", "11\n42\n33\n", null),
        new Case("array-write-negative-wrap", "95d38410cde96b1c5f9111eaddaaedee9773b406", "", "array/list index outside supported signed 32-bit range"),
        new Case("array-write-negative", "1a4997a04bd6f5107fc1397fc4976260411b265d", "", "array/list/tuple index -1 outside length 2"),
        new Case("array-write-positive-wrap", "8fd52ed17292875eb1ee6f7bc75df6db1fca94cd", "", "array/list index outside supported signed 32-bit range"),
        new Case("array-write-upper", "6c65cde7b8f536b753e5d73469b865eea59dcc02", "", "array/list/tuple index 2 outside length 2"),
        new Case("tuple-dynamic-read", "3cee1a50f130f1450f61b38cdac1e7e904bbe070", "42\n", null)
    );
    private static String source(Path root, Case c) throws Exception {
        byte[] bytes = Files.readAllBytes(root.resolve(c.id() + ".atto"));
        var hash = MessageDigest.getInstance("SHA-1");
        hash.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals(c.blob(), HexFormat.of().formatHex(hash.digest(bytes)), c.id());
        return new String(bytes, StandardCharsets.UTF_8);
    }
    private static Ast.Program admit(String source, boolean optimized) {
        if (!optimized) return OresCompiler.parseAndTypeCheckStrictAtto(source);
        var compiled = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.executable());
        var checked = TypeChecker.checkTypesWithDiagnostics(compiled.program(), true);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }
    @Test
    void exactSharedCorpusCheckedAndOptimized() throws Exception {
        String configured = System.getenv("ATTO_SEQUENCE_CORPUS");
        assertNotNull(configured, "exact shared corpus required");
        Path root = Path.of(configured);
        int runs = 0, positive = 0, rejected = 0;
        for (Case c : CASES) {
            String source = source(root, c), prior = null;
            for (boolean optimized : new boolean[]{false, true}) {
                Ast.Program program = admit(source, optimized);
                var output = new ByteArrayOutputStream();
                String name = c.id() + ".atto";
                try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
                     Context context = Context.newBuilder(OresLanguage.ID)
                         .allowAllAccess(false).out(output).build()) {
                    var guest = Source.newBuilder(OresLanguage.ID, source, name)
                        .mimeType(OresLanguage.MIME_TYPE).build();
                    if (c.diagnostic() == null) {
                        context.eval(guest);
                        positive++;
                    } else {
                        var failure = assertThrows(PolyglotException.class, () -> context.eval(guest));
                        assertTrue(failure.getMessage().contains(c.diagnostic()), failure::getMessage);
                        if (prior != null) assertEquals(prior, failure.getMessage());
                        prior = failure.getMessage();
                        rejected++;
                    }
                }
                assertEquals(c.stdout(), output.toString(StandardCharsets.UTF_8).replace("\r\n","\n"), c.id());
                runs++;
            }
        }
        assertEquals(24, runs);
        assertEquals(4, positive);
        assertEquals(20, rejected);
        System.out.println("SHARED_SEQUENCE_CORPUS_PASS fixtures=12 executions=24 positive=4 rejected=20");
    }
}
