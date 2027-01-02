package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.OresMutex;
import dev.oreslang.stdlib.CoreLibrarySources;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
final class JsonTextObjectGuestTest {
    private static final Path FIXTURES = Path.of("src/test/resources/stdlib-parity/json-text-object");
    private static final String IMPORT =
            "import module json_text_object as json_text from \"atto.std/json_text_object\";\n";

    @Test void stdSelectorLoadsTheExactSharedModuleOnly() throws Exception {
        var unit = CoreLibrarySources.libraryUnit("atto.std/json_text_object");
        assertEquals(CoreLibrarySources.Layer.STD, unit.layer());
        assertEquals(unit, CoreLibrarySources.libraryUnit("std/json_text_object.atto"));
        for (String layer : new String[]{"atto.core", "atto.alloc"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> CoreLibrarySources.libraryUnit(layer + "/json_text_object"));
        }
        // atto-common-source b47883a4, stdlib/std/json_text_object.atto
        byte[] source = CoreLibrarySources.librarySource(unit).getBytes(StandardCharsets.UTF_8);
        assertEquals("516179782750b1966d66ec48f2fb07441a6537eb859a6c86dc24a3d060b3a731",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)));
    }

    @Test void decoderAndWriterRunAsLinkedAtto() throws Exception {
        assertGuest(FIXTURES.resolve("decode.atto"));
        assertGuest(FIXTURES.resolve("scalars.atto"));
    }

    @Test void bothLoanSpellingsPreserveTheSourceOnScalarErrors(@TempDir Path dir) throws Exception {
        var source = new StringBuilder("pub fnc main() -> int {\n");
        source.append("val empty = new Array<int>(); if String.from_codepoints(empty).unwrap() != \"\" do return 1; fi\n");
        int index = 0;
        for (String invalid : new String[]{"-1", "55296", "57343", "1114112", "4294967296"}) {
            String a = "points" + ++index;
            source.append("val " + a + " = new Array<int>(); " + a + ".add(" + invalid + ");\n")
                    .append("if !String.from_codepoints(" + a + ").is_err() do return 2; fi\n")
                    .append("if !String.from_codepoints(borrow! " + a + ").is_err() do return 3; fi\n")
                    .append("if " + a + ".get(0) != " + invalid + " do return 4; fi\n");
        }
        assertGuest(Files.writeString(dir.resolve("invalid.atto"), source.append("return 42; }")));
    }

    @Test void scalarConversionRejectsInvalidShapesAndTransfers() {
        for (String args : new String[]{"()", "(1)", "(new Array<String>())",
                "(take! points)", "(points, points)", "<int>(points)"}) {
            String source = "pub fnc main() -> int { val points = new Array<int>(); "
                    + "val converted = String.from_codepoints" + args + "; return 0; }";
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source), args);
        }
    }

    @Test void moduleProductDoesNotCollideWithAnInjectedPreludeClass(@TempDir Path dir) throws Exception {
        String source = """
                define pub module scoped as
                  pub fnc answer() -> int { return new Entry(42).code; }
                  pub define class Entry as
                    pub val int code;
                  end
                end
                pub fnc main() -> int {
                  val pair = new Pair<int>("forty", 42);
                  if pair.key != "forty" || pair.value != 42 do return 0; fi
                  return scoped.answer();
                }
                """;
        assertGuest(Files.writeString(dir.resolve("scoped.atto"), source));
    }

    @Test void byteLimitCountsUtf8RatherThanHostStringUnits(@TempDir Path dir) throws Exception {
        String prefix = "{\\\"k\\\":\\\"" + "😀".repeat(16382);
        String source = IMPORT + "pub fnc main() -> int {\n"
                + "if json_text.decode(\"" + prefix + "\\\"}\").is_err() do return 1; fi\n"
                + "if !json_text.decode(\"" + prefix + "x\\\"}\").is_err() do return 2; fi\n"
                + "return 42; }";
        assertGuest(Files.writeString(dir.resolve("budget.atto"), source));
    }

    /** A guard left behind by MutexRuntimeTest made the test above time out in CI. */
    @Test void decodingStaysLinearWhileAnotherProgramHoldsAGuard(@TempDir Path dir) throws Exception {
        var foreign = OresMutex.local(new Object()).lock();
        try {
            byteLimitCountsUtf8RatherThanHostStringUnits(dir);
        } finally {
            foreign.release();
        }
    }

    private static void assertGuest(Path path) throws Exception {
        var errors = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(path, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), errors);
        assertEquals(42, result.exitStatus(), errors::toString);
    }
}
