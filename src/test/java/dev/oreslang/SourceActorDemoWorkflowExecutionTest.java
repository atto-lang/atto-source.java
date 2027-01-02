package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * REAL Java/Graal Oreslang guest execution of .ores fixtures.
 * This is not host-side simulation. Fixture string approvals/evidence are not
 * authenticated production capabilities and state remains non-durable.
 *
 * Nine base fixtures: oreslang-step-function-demo at
 * 0ba32f019a0c1dfcf9aaa2f91accb030178f5a45.
 * Four additional saga fixtures: feat/native-checkout-saga-20261029;
 * their exact Git blobs are pinned below after same-organization copying.
 * This file's expected Git blobs bind all thirteen copied source fixtures.
 */
final class SourceActorDemoWorkflowExecutionTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void executesAcceptedOrderForkAndJoin() throws Exception {
        assertGuest("order-workflow", "order:complete", "ffae4c293e71f03527dbc40b67faf44d8119725f");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void rejectsInvalidOrderBeforeDownstreamWork() throws Exception {
        assertGuest("order-rejected", "order:rejected", "4319ec422a864feddf531eab7a80ade20f36fb5a");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void executesMemoryFixtureCaptureVerificationAndIndex() throws Exception {
        assertGuest("agent-memory-workflow", "memory:fixture-indexed", "511453060e57fb7dd3b85b7c5caafe34b3cb3bde");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void quarantinesUntrustedEvidenceWithoutIndex() throws Exception {
        assertGuest("agent-memory-quarantine", "memory:quarantined", "f11f77b3216cfb2a05d6ea9d8a8b21c3bff56b62");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void executesReviewFixtureToPreviewOnly() throws Exception {
        assertGuest("release-review-workflow", "release:preview-only", "90e2d777248f3a37b134d4248b5792c7ce03442b");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void staysWaitingWithoutApprovalFixture() throws Exception {
        assertGuest("release-waiting", "release:waiting", "2f99ce9bf194689659d49dbac57496cee022a759");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void boundsRetryToTwoDistinctActors() throws Exception {
        assertGuest("bounded-retry", "retry:complete-after-two", "606f40654c35da572f8ef35fd71f53ed8a9e2508");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void stopsBeforeWorkOnCancellation() throws Exception {
        assertGuest("cancel-before-work", "cancel:stopped-before-work", "b774babccb52ce4d51eff2d8262f6a5e6eeab0de");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void rejectsForeignDuplicateAndOutOfOrderMessages() throws Exception {
        assertGuest("coordinator-state", "workflow:state-guarded", "63cdb366ac2501df5885d6e61f6988ccaecf0b0d");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void executesSagaSuccessWithNoCompensation() throws Exception {
        assertGuest("order-saga-success", "saga:complete", "cad982f23449c26656186155e9c9c1115c0ddd1f");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void compensatesKnownNoEffectRejectionInReverseOrder() throws Exception {
        assertGuest("order-saga-compensated", "saga:compensated", "6649871d31513ad14f14356ae409db0cc59eb898");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void quarantinesAmbiguousSagaOutcomeWithoutCompensation() throws Exception {
        assertGuest("order-saga-ambiguous", "saga:reconciliation-required", "68e947a5cc8c67d826038e4ca692549f45622b03");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void doesNotReleaseInventoryAfterUnconfirmedPaymentVoid() throws Exception {
        assertGuest("order-saga-void-unknown", "saga:compensation-incomplete",
                "a61f067ed06ba9984735789dd518d758c4862f1e");
    }

    private static void assertGuest(String fixture, String expected, String expectedGitBlob)
            throws Exception {
        String resource = "/parity/step-demo-v1/" + fixture + ".ores";
        byte[] bytes;
        try (InputStream file = SourceActorDemoWorkflowExecutionTest.class
                .getResourceAsStream(resource)) {
            assertNotNull(file, "Native .ores fixture missing: " + resource);
            bytes = file.readAllBytes();
        }
        MessageDigest gitSha1 = MessageDigest.getInstance("SHA-1");
        gitSha1.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        gitSha1.update(bytes);
        assertEquals(expectedGitBlob, HexFormat.of().formatHex(gitSha1.digest()),
                "Source bytes drifted from pinned native demo fixture: " + resource);

        String sourceText = new String(bytes, StandardCharsets.UTF_8);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, resource)
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        assertEquals(expected, output.toString(StandardCharsets.UTF_8),
                "Unexpected guest stdout from " + resource);
        System.out.println("ORESLANG_NATIVE_GUEST_PASS fixture=" + fixture
                + " git_blob=" + expectedGitBlob);
    }
}
