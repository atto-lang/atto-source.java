package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.ReturnCleanupChecker;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

// Exact shared scalar sources. Explicit test-only import flattening; not a module resolver.
final class SharedRelationalScalarGuestTest {
    private static final Path ROOT = Path.of("tests/fixtures/shared-relational-v1");
    private static final Map<String,String> PINS = Map.of(
        "stdlib/core/query_bounds.atto", "63d1c659e49967777fc6ff0240699d4c6fabf578",
        "conformance/relational/query_bounds.atto", "2b65b253e6ab249231bde83584d955d17818a961",
        "stdlib/core/query_truth.atto", "f9259c61f9197140144c6b56bd97613ff06ae1af",
        "conformance/relational/query_truth.atto", "5c740cb9201571ee90139c2a7967cb8ff58208f0",
        "stdlib/core/query_range.atto", "fc7ba6d56993570295563d22d3ba428ed8447146",
        "conformance/relational/query_range.atto", "ce2d82cb1bf6a278bcf83b364215f7705983bb43"
    );

    private static String read(String path) throws Exception {
        byte[] bytes = Files.readAllBytes(ROOT.resolve(path));
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        assertEquals(PINS.get(path), HexFormat.of().formatHex(digest.digest(bytes)), "source blob drift");
        return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    }

    private static void check(String source) {
        var typed = TypeChecker.check(Parser.parse(source));
        OwnershipChecker.check(typed);
        ReturnCleanupChecker.check(typed);
    }

    @Test void sharedScalarGuestsExecute() throws Exception {
        String[][] cases = {{"query_bounds", "query"}, {"query_truth", "truth"}, {"query_range", "ranges"}};
        for (String[] c : cases) {
            String path = "stdlib/core/" + c[0] + ".atto";
            String entry = read("conformance/relational/" + c[0] + ".atto");
            String header = "import module " + c[1] + " from \"" + path + "\";\n";
            assertTrue(entry.startsWith(header));
            String body = entry.substring(header.length());
            assertFalse(body.contains("import"));
            assertTrue(body.contains(c[1] + "."));
            String source = read(path) + "\n" + body.replace(c[1] + ".", "");
            check(source);
            try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                assertEquals(0L, context.eval("ores", source).asLong(), c[0]);
            }
        }
    }

    @Test void invalidTypedCallsRejectBeforeGuestExecution() throws Exception {
        String core = read("stdlib/core/query_bounds.atto");
        for (String call : new String[]{"query_row_valid(true, 0)", "query_row_valid(0)"}) {
            String source = core + "\npub fnc main() -> int { if " + call + " then return 1; fi return 0; }";
            assertThrows(RuntimeException.class, () -> check(source), call);
        }
    }
}
