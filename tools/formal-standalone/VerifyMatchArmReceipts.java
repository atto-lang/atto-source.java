import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

/** Exact JUnit receipt validation; not an attestation of runner authenticity. */
public final class VerifyMatchArmReceipts {
    private static final String MATCH = "dev.oreslang.MatchArmCompletion534GuestTest";
    private static final String CANON = "dev.oreslang.CanonicalMatchJoinCurrentMainTest";
    private static final Set<String> MATCH_CASES = Set.of(
        "nestedArmReturnJoinsInnermostScopeAndRunsCleanup",
        "missingArmOrIncompatibleNestedWidthRejects",
        "nestedCooperationPreservesArmPayloadAndCleanupOrder",
        "exactLocalIntResultCanJoinButCannotWidenNarrowResult",
        "exactArmLocalArithmeticJoinsWithoutErasingWidth",
        "checkedNestedArmArithmeticRetainsExactIntWidth",
        "arithmeticWidthWitnessCannotLaunderNarrowArmLocals",
        "checkedArmWidthDoesNotWidenShadowedOrMutableLocals",
        "fixedScalarValAndConstAgreeAtArmJoin",
        "fixedConstCannotLaunderNarrowArmWidth");
    private static final Set<String> CANON_CASES = Set.of(
        "bracedValueArmRunsCleanupBeforeJoining",
        "terminalVoidDoMatchExitsReturnFromVoidCallable",
        "invalidCallableReturnsAreRejectedByChecker",
        "literalJoinDoesNotEraseNumericWidthOrTrustUnprovenArmLocals",
        "discardedValueMatchCannotSatisfyNamedCallableReturn",
        "discardedMatchContinuesAndBareExpressionSuppliesArmValue");
    private static final int MAX_REPORT = 16 * 1024 * 1024;

    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException(reason);
    }

    private static int verify(byte[] bytes, String suite, Set<String> expected) throws Exception {
        require(bytes.length > 0 && bytes.length <= MAX_REPORT, "report size");
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        var parser = factory.newDocumentBuilder();
        parser.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
            @Override public void error(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
            @Override public void fatalError(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
        });
        Element root = parser.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        require(root.getTagName().equals("testsuite") && root.getAttribute("name").equals(suite), "suite identity");
        require(root.getAttribute("tests").equals(Integer.toString(expected.size())), "suite count");
        for (String key : List.of("errors", "failures", "skipped")) {
            require(root.getAttribute(key).equals("0"), "nonpassing suite: " + key);
        }
        var seen = new HashSet<String>();
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element test)) continue;
            if (Set.of("properties", "system-out", "system-err").contains(test.getTagName())) continue;
            require(test.getTagName().equals("testcase"), "unexpected suite element");
            String name = test.getAttribute("name");
            require(test.getAttribute("classname").equals(suite), "case class");
            require(expected.contains(name) && seen.add(name), "missing, unexpected or duplicate case");
            for (Node c = test.getFirstChild(); c != null; c = c.getNextSibling()) {
                if (c instanceof Element element) {
                    require(Set.of("system-out", "system-err").contains(element.getTagName()), "nonpassing or retried case");
                }
            }
        }
        require(seen.equals(expected), "case inventory");
        return seen.size();
    }

    private static int verifyFile(Path dir, String suite, Set<String> expected) throws Exception {
        Path path = dir.resolve("TEST-" + suite + ".xml");
        require(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS), "report directory");
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "regular report required");
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return verify(stream.readNBytes(MAX_REPORT + 1), suite, expected);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String synthetic(String suite, List<String> names) {
        StringBuilder b = new StringBuilder("<testsuite name=\"").append(suite)
            .append("\" tests=\"").append(names.size()).append("\" errors=\"0\" failures=\"0\" skipped=\"0\">");
        for (String name : names) b.append("<testcase classname=\"").append(suite)
            .append("\" name=\"").append(name).append("\"/>");
        return b.append("</testsuite>").toString();
    }

    private static void reject(String xml, String suite, Set<String> expected) throws Exception {
        try {
            verify(bytes(xml), suite, expected);
        } catch (IllegalArgumentException | SAXException expectedFailure) {
            return;
        }
        throw new AssertionError("invalid receipt accepted");
    }

    private static void selfTest() throws Exception {
        int positives = 0, negatives = 0;
        for (String suite : List.of(MATCH, CANON)) {
            Set<String> expected = suite.equals(MATCH) ? MATCH_CASES : CANON_CASES;
            var names = new ArrayList<>(expected);
            names.sort(String::compareTo);
            for (int i = 0; i < names.size(); i++) {
                java.util.Collections.rotate(names, 1);
                require(verify(bytes(synthetic(suite, names)), suite, expected) == expected.size(), "rotation");
                positives++;
            }
            java.util.Collections.reverse(names);
            require(verify(bytes(synthetic(suite, names)), suite, expected) == expected.size(), "reverse");
            positives++;
            String good = synthetic(suite, names);
            for (String name : names) {
                String tag = "<testcase classname=\"" + suite + "\" name=\"" + name + "\"/>";
                reject(good.replace(tag, ""), suite, expected); negatives++;
                reject(good.replace(tag, tag + tag), suite, expected); negatives++;
                reject(good.replace(tag, tag.replace(name, "unexpected")), suite, expected); negatives++;
                reject(good.replace(tag, tag.replace(suite, "other.Class")), suite, expected); negatives++;
                for (String bad : List.of("error", "failure", "skipped", "flakyFailure", "flakyError", "rerunFailure", "rerunError")) {
                    reject(good.replace(tag, tag.substring(0, tag.length() - 2) + "><" + bad + "/></testcase>"), suite, expected);
                    negatives++;
                }
            }
            for (String key : List.of("errors", "failures", "skipped", "tests")) {
                String value = key.equals("tests") ? Integer.toString(names.size()) : "0";
                String attr = " " + key + "=\"" + value + "\"";
                reject(good.replace(attr, " " + key + "=\"-1\""), suite, expected); negatives++;
                reject(good.replace(attr, ""), suite, expected); negatives++;
            }
            reject(good.replace("name=\"" + suite + "\"", "name=\"other.Suite\""), suite, expected); negatives++;
            reject("<testsuite>", suite, expected); negatives++;
            reject("<!DOCTYPE testsuite [<!ENTITY x SYSTEM 'file:///nonexistent'>]>" + good, suite, expected); negatives++;
        }
        System.out.printf("MATCH_ARM_RECEIPT_CONTROLS_PASS positive=%d negative=%d%n", positives, negatives);
    }

    private static void rejectFile(Path dir, String suite, Set<String> expected, String reason) throws Exception {
        try {
            verifyFile(dir, suite, expected);
        } catch (IllegalArgumentException denied) {
            require(reason.equals(denied.getMessage()), "unexpected file denial: " + denied.getMessage());
            return;
        }
        throw new AssertionError("invalid file receipt accepted: " + reason);
    }

    private static void selfTestFileBoundaries() throws Exception {
        Path root = Files.createTempDirectory("match-arm-receipt-controls-");
        Path dir = root.resolve("reports");
        Path alias = root.resolve("alias");
        int positives = 0, negatives = 0;
        try {
            rejectFile(dir, MATCH, MATCH_CASES, "report directory"); negatives++;
            Files.createDirectory(dir);
            for (String suite : List.of(MATCH, CANON)) {
                Set<String> expected = suite.equals(MATCH) ? MATCH_CASES : CANON_CASES;
                Path report = dir.resolve("TEST-" + suite + ".xml");
                Path target = root.resolve("valid-report.xml");
                byte[] good = bytes(synthetic(suite, new ArrayList<>(expected)));
                rejectFile(dir, suite, expected, "regular report required"); negatives++;
                Files.createDirectory(report);
                rejectFile(dir, suite, expected, "regular report required"); negatives++;
                Files.delete(report);
                Files.write(target, good);
                Files.createSymbolicLink(report, target);
                rejectFile(dir, suite, expected, "regular report required"); negatives++;
                Files.delete(report);
                Files.write(report, good);
                require(verifyFile(dir, suite, expected) == expected.size(), "regular file receipt"); positives++;
                Files.createSymbolicLink(alias, dir);
                rejectFile(alias, suite, expected, "report directory"); negatives++;
                Files.delete(alias);
                Files.write(report, new byte[0]);
                rejectFile(dir, suite, expected, "report size"); negatives++;
                Files.write(report, new byte[MAX_REPORT + 1]);
                rejectFile(dir, suite, expected, "report size"); negatives++;
                Files.delete(report);
                Files.delete(target);
            }
        } finally {
            Files.deleteIfExists(alias);
            for (String suite : List.of(MATCH, CANON)) {
                Files.deleteIfExists(dir.resolve("TEST-" + suite + ".xml"));
            }
            Files.deleteIfExists(root.resolve("valid-report.xml"));
            Files.deleteIfExists(dir);
            Files.deleteIfExists(root);
        }
        System.out.printf("MATCH_ARM_FILE_CONTROLS_PASS positive=%d negative=%d%n", positives, negatives);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 1, "expected report directory or --self-test");
        if (args[0].equals("--self-test")) {
            selfTest();
            selfTestFileBoundaries();
            return;
        }
        Path dir = Path.of(args[0]);
        int a = verifyFile(dir, MATCH, MATCH_CASES);
        int b = verifyFile(dir, CANON, CANON_CASES);
        System.out.printf("MATCH_ARM_RECEIPTS_PASS exact=%d canonical=%d%n", a, b);
    }
}
