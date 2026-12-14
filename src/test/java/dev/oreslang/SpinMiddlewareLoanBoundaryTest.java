package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Immutable shared corpus and narrow direct scalar callback regression. */
final class SpinMiddlewareLoanBoundaryTest {
    private static final Path ROOT = Path.of("src/test/resources/atto/spin-callback-loan-v1");
    private static final Map<String, String> BLOBS = Map.of(
            "local-callback-suspension", "644e32a3703767b70f7a6bf631336da4925ac42c",
            "direct-callback-execution", "9e02442be38263591079e25caefde6c38dba0374",
            "stored-signature-characterization", "c00d34ea91adb4fa5dc9d2f6b2d65c77fcb16873",
            "nested-loan-storage", "f8c3e1ea968c29516b12f123a11ff2a4fdae943c",
            "captured-loan", "a72972eaa3622a2e91dc199963428d0d995fc88a"
    );

    private static String fixture(String id) throws Exception {
        Path path = ROOT.resolve(id + ".atto");
        assertFalse(Files.isSymbolicLink(path));
        byte[] bytes = Files.readAllBytes(path);
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        String blob = HexFormat.of().formatHex(digest.digest(bytes));
        assertEquals(BLOBS.get(id), blob, "immutable shared fixture");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Test void directCaptureFreeCallbackFutureFormalIsNotAnActiveLoan() throws Exception {
        String id = "local-callback-suspension";
        String source = fixture(id);
        assertNotNull(Parser.parse(source));
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        System.out.println("JAVA_SPIN_CALLBACK_CHECK_ACCEPT|" + id + "|" + BLOBS.get(id));
    }

    @Test void directOwnedCallbackMutatesOnlyItsInvocationLoan() throws Exception {
        String id = "direct-callback-execution";
        String source = fixture(id);
        assertNotNull(Parser.parse(source));
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID,
                    source, id + ".atto").build()).asLong());
        }
        System.out.println("JAVA_SPIN_CALLBACK_GUEST_RESULT|" + id + "|" + BLOBS.get(id) + "|42");
    }


    @Test void narrowCallbackDoesNotAdmitSharedOrOpaqueInvocations() throws Exception {
        String source = fixture("direct-callback-execution");
        for (String invalid : new String[] {
                source.replace("borrow! mut box", "borrow! box"),
                source.replace("borrow! mut box", "box"),
                source.replace("let mut Box box", "const Box box"),
                source.replace("s.value = 42;", "s.value = 40 + 2;"),
                source.replace("callback(borrow! mut box);",
                        "val Fnc<borrow mut Box, void> alias = callback; alias(borrow! mut box);")
        }) {
            assertNotEquals(source, invalid);
            assertThrows(IllegalArgumentException.class,
                    () -> OwnershipChecker.check(Parser.parse(invalid)), invalid);
        }
    }

    @Test void storedCallbackSignatureCurrentRejectionCharacterization() throws Exception {
        String id = "stored-signature-characterization";
        String source = fixture(id);
        assertNotNull(Parser.parse(source));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("Registry.middleware"), failure::getMessage);
        assertTrue(failure.getMessage().contains("nested borrow"), failure::getMessage);
        System.out.println("JAVA_SPIN_CALLBACK_CHARACTERIZATION_ONLY|" + id + "|" + BLOBS.get(id));
    }

    @Test void realBorrowStorageMustRemainRejected() throws Exception {
        String id = "nested-loan-storage";
        String source = fixture(id);
        assertNotNull(Parser.parse(source));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("nested borrow"), failure::getMessage);
        System.out.println("JAVA_SPIN_CALLBACK_OWNERSHIP_REJECT_ONLY|" + id + "|" + BLOBS.get(id));
    }

    @Test void capturedLoanMustRemainRejected() throws Exception {
        String id = "captured-loan";
        String source = fixture(id);
        assertNotNull(Parser.parse(source));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("closure cannot capture borrowed value"), failure::getMessage);
        System.out.println("JAVA_SPIN_CALLBACK_OWNERSHIP_REJECT_ONLY|" + id + "|" + BLOBS.get(id));
    }
}
