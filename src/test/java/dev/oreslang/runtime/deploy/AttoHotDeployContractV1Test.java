package dev.oreslang.runtime.deploy;

import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BUSY;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INCOMPATIBLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INVALID_ARGUMENT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.NO_CANDIDATE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.RESOURCE_LIMIT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.ROLLBACK_UNAVAILABLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.STALE_EPOCH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Java host conformance for atto-common-source contracts/v1/hot-deploy:
 * normative bucket vectors, code-image lease vectors, and the CohortRouting
 * decisions of std/deployment.atto (scenario from tests/hot-deploy-route.test.mjs).
 */
final class AttoHotDeployContractV1Test {
    private static byte[] resource(String name) throws IOException {
        try (InputStream in = AttoHotDeployContractV1Test.class.getResourceAsStream("/atto-hot-deploy-v1/" + name)) {
            if (in == null) throw new IOException("missing vendored contract file " + name);
            return in.readAllBytes();
        }
    }

    private static String text(String name) throws IOException {
        return new String(resource(name), StandardCharsets.UTF_8);
    }

    @Test
    void vendoredContractFilesMatchTheirPinnedHashes() throws Exception {
        int checked = 0;
        for (String line : text("PROVENANCE.txt").split("\n")) {
            Matcher m = Pattern.compile("^([0-9a-f]{64})  (\\S+)$").matcher(line);
            if (!m.matches()) continue;
            String actual = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(resource(m.group(2))));
            assertEquals(m.group(1), actual, m.group(2) + " was edited; re-vendor from atto-common-source");
            checked++;
        }
        assertEquals(8, checked);
    }

    @Test
    void bucketMatchesNormativeVectors() throws Exception {
        int rows = 0;
        for (String line : text("bucket-vectors-v1.txt").split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.trim().split("\\s+");
            long salt = Long.parseUnsignedLong(f[0], 16);
            long key = Long.parseUnsignedLong(f[1], 16);
            assertEquals(Integer.parseInt(f[2]), AttoDeployRouteV1.bucket(salt, key), line);
            rows++;
        }
        assertEquals(32, rows);
    }

    @Test
    void startValuesGiveTheNormativeKeys() throws Exception {
        int rows = 0;
        for (String line : text("key-vectors-v1.txt").split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.split(" ");
            long key = f[0].equals("int") ? Long.parseLong(f[1])
                    : AttoDeployRouteV1.textKey(f[1].equals("-") ? "" : new String(HexFormat.of().parseHex(f[1]), StandardCharsets.UTF_8));
            assertEquals(f[2], HexFormat.of().toHexDigits(key), line);
            assertEquals(Integer.parseInt(f[3]), AttoDeployRouteV1.bucket(0xa770de9107L, key), line);
            rows++;
        }
        assertEquals(28, rows);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void imageSignaturesMatchNormativeVectors(@TempDir Path root) throws Exception {
        int rows = 0, good = 0;
        for (String line : text("image-signature-vectors-v1.txt").split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.split(" ");
            Path file = AttoDeployTestKey.trust(root.resolve("keys"), "p256 " + f[1] + " vector");
            boolean accepted;
            if (f[0].startsWith("key-")) {
                assertThrows(IOException.class, () -> AttoDeployTrustV1.read(file), f[0]);
                accepted = false;
            } else {
                String cohort = new String(HexFormat.of().parseHex(f[2]), StandardCharsets.UTF_8);
                accepted = AttoDeployTrustV1.read(file).signed(cohort, f[3], f[4]);
            }
            assertEquals(f[5].equals("1"), accepted, f[0]);
            rows++;
            if (accepted) good++;
        }
        assertEquals(24, rows);
        assertEquals(5, good);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void onlyACompleteFileOfTrustedKeysIsUsed(@TempDir Path root) throws Exception {
        String key = new AttoDeployTestKey("Worker").line("release 2027");
        Path file = root.resolve("keys");
        String[] sixteen = java.util.Collections.nCopies(16, key).toArray(String[]::new);
        assertEquals(1, AttoDeployTrustV1.read(AttoDeployTestKey.trust(file, "# who may deploy", "", key)).size());
        assertEquals(16, AttoDeployTrustV1.read(AttoDeployTestKey.trust(file, sixteen)).size());
        for (String bad : new String[]{"", "# none", key + "\r", key + "\n" + "p256", " " + key, key.replace("p256 04", "p256 02"),
                key.replace("p256", "p384"), key.substring(0, key.indexOf(" release")), key.substring(0, key.indexOf("release")),
                key + "\t", key + "\0", key.replace("p256 04", "p256 04\uff11").replaceFirst(".(?= release)", ""),
                key.substring(0, 7) + key.substring(7, 135).toUpperCase() + key.substring(135),
                key.substring(0, 7) + "-" + key.substring(8), key + "\n" + String.join("\n", sixteen), "#".repeat(70_000) + "\n" + key})
            assertThrows(IOException.class, () -> AttoDeployTrustV1.read(AttoDeployTestKey.trust(file, bad)), bad);
        for (String access : new String[]{"rw--w----", "rw-----w-"})
            assertThrows(IOException.class, () -> AttoDeployTrustV1.read(AttoDeployTestKey.write(file, access, key)), access);
        assertThrows(IOException.class, () -> AttoDeployTrustV1.read(root));
        Files.delete(file);
        assertThrows(IOException.class, () -> AttoDeployTrustV1.read(file));
    }

    @Test
    void canaryDecisionsMatchNormativeVectors() throws Exception {
        int[] byAction = new int[3];
        for (String line : text("canary-vectors-v1.txt").split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            long[] f = java.util.Arrays.stream(line.trim().split("\\s+")).mapToLong(Long::parseLong).toArray();
            assertEquals(f[7], AttoCanaryControlV1.decide(f[0], f[1], f[2], f[3], f[4], f[5], f[6]), line);
            byAction[(int) f[7]]++;
        }
        assertEquals(4608, byAction[0] + byAction[1] + byAction[2]);
        assertTrue(byAction[0] > 0 && byAction[1] > 0 && byAction[2] > 0, "every action occurs");
    }

    @Test
    void receiptRulesMatchNormativeVectors() throws Exception {
        java.util.Map<String, Integer> rows = new java.util.TreeMap<>();
        for (String line : text("receipt-vectors-v1.txt").split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] words = line.trim().split("\\s+");
            long[] f = java.util.Arrays.stream(words).skip(1).mapToLong(Long::parseLong).toArray();
            long got = switch (words[0]) {
                case "admit" -> AttoDeployReceiptV1.admit(f[0] != 0, f[1], f[2], f[3], f[4] != 0, f[5] != 0);
                case "issue" -> AttoDeployReceiptV1.issue(f[0]);
                case "slot" -> AttoDeployReceiptV1.slot(f[0], f[1]);
                default -> throw new AssertionError("unknown rule " + line);
            };
            assertEquals(f[f.length - 1], got, line);
            rows.merge(words[0], 1, Integer::sum);
        }
        assertEquals(java.util.Set.of("admit", "issue", "slot"), rows.keySet());
        assertEquals(610, rows.values().stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    void canaryStepsAndAdmissionMatchTheSharedModule() {
        assertTrue(AttoCanaryControlV1.stepValid(0, 1));
        assertTrue(AttoCanaryControlV1.stepValid(9999, 10_000));
        assertFalse(AttoCanaryControlV1.stepValid(0, 0));
        assertFalse(AttoCanaryControlV1.stepValid(500, 500));
        assertFalse(AttoCanaryControlV1.stepValid(500, 499));
        assertFalse(AttoCanaryControlV1.stepValid(500, 10_001));
        assertFalse(AttoCanaryControlV1.stepValid(-1, 5));
        for (int bits = 0; bits < 16; bits++) {
            boolean on = (bits & 1) != 0, fenced = (bits & 2) != 0, stopped = (bits & 4) != 0, failed = (bits & 8) != 0;
            boolean expected = stopped ? false : on ? !(fenced || failed) : true;
            assertEquals(expected, AttoCanaryControlV1.admits(on, fenced, stopped, failed), "case " + bits);
        }
    }

    private static final Pattern CASE = Pattern.compile(
            "\\{\"name\":\"([^\"]+)\",\"id\":(-?\\d+),\"steps\":\\[(.*?)\\]\\}(?=,\\s*\\{\"name\"|\\s*\\])", Pattern.DOTALL);
    private static final Pattern STEP = Pattern.compile(
            "\\[\"(\\w+)\",(-?\\d+),(\\d+),(\\d+),(true|false)\\]");

    @Test
    void ledgerMatchesLeaseVectors() throws Exception {
        String json = text("lease-vectors-v1.json");
        assertTrue(json.contains("\"schema\": \"atto.hot-deploy.code-lease-v1\""), "schema id");
        int cases = 0, steps = 0;
        Matcher c = CASE.matcher(json);
        while (c.find()) {
            String name = c.group(1);
            AttoCodeImageLedgerV1 ledger = AttoCodeImageLedgerV1.open(Long.parseLong(c.group(2)));
            Matcher s = STEP.matcher(c.group(3));
            int caseSteps = 0;
            while (s.find()) {
                long got = switch (s.group(1)) {
                    case "acquire_lease" -> ledger.acquireLease();
                    case "release_lease" -> ledger.releaseLease();
                    case "add_reference" -> ledger.addReference();
                    case "drop_reference" -> ledger.dropReference();
                    case "retire" -> ledger.retire();
                    default -> throw new AssertionError("unknown op " + s.group(1));
                };
                String at = name + " step " + caseSteps + " " + s.group();
                assertEquals(Long.parseLong(s.group(2)), got, at);
                assertEquals(Long.parseLong(s.group(3)), ledger.leaseCount(), at);
                assertEquals(Long.parseLong(s.group(4)), ledger.referenceCount(), at);
                assertEquals(Boolean.parseBoolean(s.group(5)), ledger.isRetired(), at);
                caseSteps++;
            }
            assertTrue(caseSteps > 0, name + " has no steps");
            steps += caseSteps;
            cases++;
        }
        assertEquals(7, cases, "case count in lease-vectors-v1.json");
        assertEquals(42, steps, "step count in lease-vectors-v1.json");
    }

    @Test
    void cohortDecisionsMatchSharedHostScenario() {
        AttoCohortRoutingV1 c = AttoCohortRoutingV1.open(1);
        assertEquals(NO_CANDIDATE, c.setTraffic(100, 1));
        assertEquals(INCOMPATIBLE, c.stage(2, false));
        assertEquals(OK, c.stage(2, true));
        assertEquals(BUSY, c.stage(3, true), "one candidate at a time");
        assertEquals(OK, c.setTraffic(100, 1), "1% canary");
        assertEquals(STALE_EPOCH, c.setTraffic(5000, 1));
        assertEquals(2, c.restartImage(99), "canary key restarts on candidate");
        assertEquals(1, c.restartImage(100), "others on stable");
        assertEquals(BUSY, c.promote(2), "not fully rolled out");
        assertEquals(BUSY, c.abort(2), "traffic still on candidate");
        assertEquals(OK, c.setTraffic(0, 2), "traffic rollback");
        assertEquals(1, c.restartImage(99), "restart after rollback runs stable");
        assertEquals(OK, c.abort(3));
        assertEquals(OK, c.stage(2, true));
        assertEquals(OK, c.setTraffic(10_000, 4));
        assertEquals(OK, c.promote(5));
        assertEquals(2, c.stable());
        assertEquals(2, c.restartImage(9999));
        assertEquals(6, c.routingEpoch());
    }

    @Test
    void checkOrderAndFailClosedEdges() {
        AttoCohortRoutingV1 c = AttoCohortRoutingV1.open(1);
        // set_traffic validates bps before the epoch; promote/abort check the epoch first.
        assertEquals(INVALID_ARGUMENT, c.setTraffic(10_001, 99));
        assertEquals(INVALID_ARGUMENT, c.setTraffic(-1, 1));
        assertEquals(STALE_EPOCH, c.promote(99));
        assertEquals(STALE_EPOCH, c.abort(0));
        assertEquals(NO_CANDIDATE, c.promote(1));
        assertEquals(NO_CANDIDATE, c.abort(1));
        assertEquals(OK, c.setTraffic(0, 1), "zero traffic without a candidate is allowed");
        assertEquals(INCOMPATIBLE, c.stage(1, true), "candidate equal to stable");
        assertEquals(INCOMPATIBLE, c.stage(0, true));
        assertEquals(1, c.memberImage(0), "no candidate: everyone stable");

        AttoCohortRoutingV1 exhausted = AttoCohortRoutingV1.openAtEpoch(1, AttoDeployRouteV1.GENERATION_LIMIT);
        assertEquals(RESOURCE_LIMIT, exhausted.setTraffic(0, AttoDeployRouteV1.GENERATION_LIMIT));
        assertEquals(AttoDeployRouteV1.GENERATION_LIMIT, exhausted.routingEpoch(), "refused mutation publishes nothing");

        assertEquals(-1, AttoDeployRouteV1.generationNext(0));
        assertEquals(-1, AttoDeployRouteV1.generationNext(AttoDeployRouteV1.GENERATION_LIMIT));
        assertEquals(AttoDeployRouteV1.GENERATION_LIMIT, AttoDeployRouteV1.generationNext(AttoDeployRouteV1.GENERATION_LIMIT - 1));
        assertFalse(AttoDeployRouteV1.epochAccepts(0, 0));
        assertFalse(AttoDeployRouteV1.routesToCandidate(-1, 10_000));
        assertFalse(AttoDeployRouteV1.routesToCandidate(10_000, 10_000));
        assertFalse(AttoDeployRouteV1.routesToCandidate(5, 10_001));
        assertTrue(AttoDeployRouteV1.routesToCandidate(9_999, 10_000));
        assertFalse(AttoDeployRouteV1.routesToCandidate(100, 100), "bucket < bps, strictly");

        assertTrue(AttoDeployRouteV1.codeAbiCompatible(3, 7, 9, 11, 0, 3, 7, 9, 11, 0));
        assertFalse(AttoDeployRouteV1.codeAbiCompatible(3, 7, 9, 0, 0, 3, 7, 9, 0, 0), "CONTROL id 0");
        assertFalse(AttoDeployRouteV1.codeAbiCompatible(3, 7, 9, 11, 0, 3, 7, 9, 12, 0), "parent CONTROL seam");
        assertFalse(AttoDeployRouteV1.codeAbiCompatible(3, 7, 9, 11, 1, 3, 7, 9, 11, 0), "suspending profile");
        assertFalse(AttoDeployRouteV1.codeAbiCompatible(0, 7, 9, 11, 0, 0, 7, 9, 11, 0), "no fields");
        assertFalse(AttoDeployRouteV1.codeAbiCompatible(3, 7, 9, 11, 0, 4, 7, 9, 11, 0), "field count");
    }

    // common-source #378 tests/hot-deploy-route.test.mjs, step for step.
    @Test
    void schemaChangingCandidateIsPromoteAllOrAbortBeforeRouting() {
        AttoCohortRoutingV1 c = AttoCohortRoutingV1.open(1);
        assertEquals(INCOMPATIBLE, c.stageMigrating(2, true, false));
        assertEquals(OK, c.stageMigrating(2, true, true));
        assertEquals(ROLLBACK_UNAVAILABLE, c.setTraffic(100, 1));
        assertEquals(1, c.routingEpoch());
        assertEquals(OK, c.abort(1));
        assertFalse(c.candidateMigrates());
        assertEquals(OK, c.stageMigrating(2, true, true));
        assertEquals(OK, c.setTraffic(10_000, 2));
        assertEquals(ROLLBACK_UNAVAILABLE, c.setTraffic(0, 3));
        assertEquals(ROLLBACK_UNAVAILABLE, c.setTraffic(5_000, 3));
        assertEquals(2, c.restartImage(0));
        assertEquals(OK, c.promote(3));
        assertEquals(2, c.stable());
        assertFalse(c.candidateMigrates());
        assertEquals(OK, c.stage(3, true));
        assertEquals(OK, c.setTraffic(100, 4));
    }

    @Test
    void rollbackUnavailableIsCheckedAfterEarlierFailures() {
        AttoCohortRoutingV1 c = AttoCohortRoutingV1.open(1);
        assertEquals(OK, c.stageMigrating(2, true, true));
        assertEquals(INVALID_ARGUMENT, c.setTraffic(10_001, 1));
        assertEquals(STALE_EPOCH, c.setTraffic(100, 7));
        assertEquals(BUSY, c.stageMigrating(3, true, true));
        AttoCohortRoutingV1 full = AttoCohortRoutingV1.openAtEpoch(1, AttoDeployRouteV1.GENERATION_LIMIT);
        assertEquals(OK, full.stageMigrating(2, true, true));
        assertEquals(RESOURCE_LIMIT, full.setTraffic(100, AttoDeployRouteV1.GENERATION_LIMIT));
        assertEquals(9, ROLLBACK_UNAVAILABLE);
    }

    @Test
    void onePercentIsAboutOnePercentOfSequentialKeys() {
        int hits = 0;
        for (long key = 0; key < 200_000; key++)
            if (AttoDeployRouteV1.routesToCandidate(AttoDeployRouteV1.bucket(0x00a770de9107L, key), 100)) hits++;
        assertTrue(Math.abs(hits - 2000) < 270, "1% cohort size " + hits);
    }
}
