package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Executes checked-in .atto source through the actual Java/Truffle guest.
 * This tests guest JIT/interpreter execution, NOT Graal Native Image AOT.
 */
final class OwnershipBangGuestTest {
    private static final Path ROOT =
            Path.of("src/test/resources/atto/ownership-bang-v1");
    private static final Map<String, String> PINS = Map.of(
            "compact", "5336fa679a7816dbd353be4480f95dac639b6af7",
            "spaced", "06afd973b34a6cd09d1d78cee258134b1c3b0451",
            "legacy", "fa3d3ef8173d046783efdae808bd291be00891be",
            "mut-canonical", "1a2d3ee72e4541e5578cd1166ff03f5698224d70",
            "mut-compact", "cda26b6eb8fac755e0da6fbdd5e80907d82c413f",
            "mut-rt-tail", "466b7edb6dceeda25fc1f2f0b7de4c192104fcf4",
            "scalar-mut-canonical", "f40e432ab3a873cfa8bbdabb0b17e829b5bec14f",
            "scalar-mut-directed", "a039a39a77dd4a2cedfd9af61f5d74740838012d",
            "scalar-mut-compatible", "fb3d328269119c4dd22b316c9a8eef846dbd7233");

    private static String shaOfGitBlob(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        digest.update(bytes);
        return HexFormat.of().formatHex(digest.digest());
    }

    @Test
    void scalarDeepCopyPreservesBooleanValueAndEvaluatesItsOperand() throws Exception {
        String text = """
                fnc value(): int { return 40 + 2; }
                pub fnc main(): int {
                    const flag: bool = true;
                    return (copy!! flag && !(copy! !flag)) ? copy!! value() : 0;
                }
                """;
        OresCompiler.parseAndTypeCheck(text);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, text,
                    "deep-copy-scalars.atto").build()).asLong());
        }
    }

    @Test
    void deepCopyOfImmutableTextPreservesBothResults() {
        String text = """
                define class Profile as
                  pub let String name = "Ada";
                  pub snapshot(): String { return copy!! self.name; }
                end
                pub fnc main(): int {
                  val Profile p = new Profile();
                  val String first = p.snapshot();
                  if first == (copy!! "Ada") && first == p.snapshot(); then return 42; fi
                  return 0;
                }
                """;
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            assertEquals(42, context.eval(OresLanguage.ID, text).asInt());
        }
    }

    @Test
    void deepCopyRejectsTypesOutsideTheScalarProfile() {
        String text = """
                pub fnc main(): int {
                    val xs = new Array<int>();
                    val duplicate = copy!! xs;
                    return 42;
                }
                """;
        IllegalArgumentException rejection = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(text));
        assertTrue(rejection.getMessage().contains("E_COPY_GRAPH_UNPROVEN"), rejection::getMessage);
    }

    @Test
    void ownershipPrefixesAndMutableBorrowAliasesExecuteAttoGuest() throws Exception {
        // These are actual Java/Truffle guests, not parser-only source checks.
        // Borrow aliases must preserve exclusive access to the same Item.
        for (String variant : new String[]{"compact", "spaced", "legacy",
                "mut-canonical", "mut-compact", "mut-rt-tail"}) {
            assertFixture(variant);
        }
    }

    @Test
    void scalarMutableBorrowCanonicalCallAndTake() throws Exception {
        assertFixture("scalar-mut-canonical");
    }

    @Test
    void scalarMutableBorrowCompatibilityCallAndTake() throws Exception {
        assertFixture("scalar-mut-compatible");
        assertFixture("scalar-mut-directed");
    }

    private static void assertFixture(String variant) throws Exception {
        Path file = ROOT.resolve(variant + ".atto");
        assertTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), variant);
        // Regular-file checks on the leaf are insufficient if any parent
        // component is a symlink into a different source tree.
        for (Path part = file; part != null; part = part.getParent()) {
            assertFalse(Files.isSymbolicLink(part),
                    "fixture path escaped via symlink: " + part);
        }
        long size = Files.size(file);
        assertTrue(size <= 4096 && size > 20, "bounded .atto fixture: " + variant);
        // Files.readAllBytes would allocate beyond the preflight budget if
        // a file grows after Files.size. Open the leaf without following a
        // symlink and cap the actual read at budget + 1 for drift detection.
        byte[] bytes;
        try (InputStream stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = stream.readNBytes(4097);
        }
        assertTrue(bytes.length <= 4096 && bytes.length > 20,
                "fixture exceeded read budget: " + variant);
        assertEquals(size, bytes.length, "fixture size changed during read: " + variant);
        assertEquals(PINS.get(variant), shaOfGitBlob(bytes),
                "reviewed Git blob drift for " + variant);
        String text = new String(bytes, StandardCharsets.UTF_8);
        // Historical compact fixture bytes remain pinned, but the current
        // bang separator rule requires whitespace before identifier operands.
        if (variant.equals("compact") || variant.equals("mut-compact")) {
            var rejection = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(text), variant);
            assertTrue(rejection.getMessage().contains("E_BANG_KEYWORD_WHITESPACE"), variant);
            return;
        }
        // Preserve the compatibility fixture's exact historical bytes.
        // The paired directed fixture changes only the argument operator
        // and still exercises the legacy take operation and immutable owner.
        if (variant.equals("scalar-mut-compatible")) {
            var rejection = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(text), variant);
            assertTrue(rejection.getMessage().contains("E_CALLSITE_MUT_REQUIRES_BORROW"),
                    rejection::getMessage);
            return;
        }
        if (variant.startsWith("scalar-mut-")) {
            String immutable = text.replace("wrapper(int mut x)", "wrapper(int x)");
            assertNotEquals(text, immutable, "immutable-owner negative must change the fixture");
            var rejection = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(immutable), variant);
            assertTrue(rejection.getMessage().contains("E_MUTABILITY"), rejection::getMessage);
        }
        assertNotNull(OresCompiler.parseAndTypeCheck(text),
                "compiler AST/ownership admission missing for " + variant);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(OresLanguage.ID, text,
                "ownership-bang-" + variant + ".atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(guest);
        }
        assertEquals("42", output.toString(StandardCharsets.UTF_8)
                .replace("\r\n", "\n"),
                "actual .atto guest execution " + variant);
    }
}
