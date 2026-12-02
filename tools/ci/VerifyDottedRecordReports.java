import java.nio.file.*;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Checks named Surefire cases, not runner authenticity. */
public final class VerifyDottedRecordReports {
    static final String GUEST = "DottedRecordGuestTest";
    static final String PARSER = "RecursiveRecordParserTest";
    static final Map<String, Set<String>> EXPECTED = Map.of(
        GUEST, Set.of("checkedAstNestedRecordPunsRunActualGuest", "nestedPunsAreRealGuestValuesNotFlattened", "emptyRecordsAndAnonymousArgumentsRun", "duplicateAndBareCaptureRejectInProductionParser", "undefinedCaptureReachesSemanticAdmissionAndRejects", "readonlyCaptureCannotCreateWritableAlias"),
        PARSER, Set.of("nestedRecordSpellingUsesOneAst", "callArgumentsAreNotAssignmentsOrCoalescedRecords", "quotedLabelsAreValidatedAndComparedAfterDecoding", "anonymousColonAndEqualsRecordsPreserveAstAndCallArity", "explicitBraceRecordCallIsNotNamedArgumentExpansion", "anonymousRecordSeparatorsAndDuplicateFieldsFailClosed", "inlinePairEntriesProduceTheSameRecordAst", "inlinePairEntriesDoNotAdmitAmbiguousOrDuplicateFields", "groupingAndTupleArityAreDistinct", "recordFactoryUsesSameIdentifierDomainAsLiteral", "recursiveProductsPreserveEachDelimiterLevel", "dottedAndBareRecordsPreserveFieldPunsAndNestedCallArity", "emptyExplicitRecordAndDirectTypedBraceHaveSameAst"));
    static void require(boolean ok) { if (!ok) throw new IllegalArgumentException("invalid or incomplete Surefire receipt"); }
    static Path report(Path dir, String suite) { return dir.resolve("TEST-dev.oreslang." + suite + ".xml"); }
    static int verify(Path dir) throws Exception {
        for (Path p = dir.toAbsolutePath(); p != null; p = p.getParent())
            require(Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS));
        int total = 0;
        for (var entry : EXPECTED.entrySet()) {
            String suite = "dev.oreslang." + entry.getKey();
            Path file = report(dir, entry.getKey());
            require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 4_000_000);
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            Element root;
            try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                root = factory.newDocumentBuilder().parse(in).getDocumentElement();
            }
            require(root.getTagName().equals("testsuite") && root.getAttribute("name").equals(suite));
            require(root.getAttribute("tests").equals(Integer.toString(entry.getValue().size())));
            for (String tag : List.of("failure", "error", "skipped", "flakyFailure", "flakyError", "rerunFailure", "rerunError"))
                require(root.getElementsByTagName(tag).getLength() == 0);
            for (String attr : List.of("failures", "errors", "skipped")) require(root.getAttribute(attr).equals("0"));
            var names = new HashSet<String>();
            var cases = root.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                var test = (Element) cases.item(i);
                require(test.getParentNode() == root && test.getAttribute("classname").equals(suite) && names.add(test.getAttribute("name")));
            }
            require(names.equals(entry.getValue()));
            total += names.size();
        }
        return total;
    }
    static String fixture(String suite) {
        String name = "dev.oreslang." + suite;
        var out = new StringBuilder("<testsuite name=\"" + name + "\" tests=\"" + EXPECTED.get(suite).size() + "\" failures=\"0\" errors=\"0\" skipped=\"0\">");
        for (String test : new TreeSet<>(EXPECTED.get(suite))) out.append("<testcase classname=\"").append(name).append("\" name=\"").append(test).append("\"/>");
        return out.append("</testsuite>").toString();
    }
    static void denied(Path dir) throws Exception {
        try { verify(dir); } catch (Exception expected) { return; }
        throw new AssertionError("invalid receipt accepted");
    }
    static void selfTest() throws Exception {
        Path dir = Files.createTempDirectory("record-receipt-").toRealPath();
        Path file = report(dir, GUEST);
        try {
            for (String suite : EXPECTED.keySet()) Files.writeString(report(dir, suite), fixture(suite));
            require(verify(dir) == 19);
            String valid = fixture(GUEST);
            String first = "checkedAstNestedRecordPunsRunActualGuest";
            for (String bad : List.of(valid.replace("tests=\"6\"", "tests=\"7\""), valid.replace("skipped=\"0\"", "skipped=\"1\""), valid.replace("errors=\"0\"", "errors=\"1\""), valid.replace("failures=\"0\"", "failures=\"1\""), valid.replace(first, "unexpected"), valid.replace(first, "emptyRecordsAndAnonymousArgumentsRun"), valid.replace("dev.oreslang." + GUEST, "Wrong"), valid.replace("</testsuite>", "<failure/></testsuite>"), valid.replace("</testsuite>", "<flakyFailure/></testsuite>"), valid.replace("</testsuite>", "<nested><testcase/></nested></testsuite>"), "<!DOCTYPE testsuite>" + valid, "<testsuite>")) {
                Files.writeString(file, bad); denied(dir);
            }
            Files.delete(file); denied(dir);
            Files.createSymbolicLink(file, report(dir, PARSER)); denied(dir);
            System.out.println("RECORD_RECEIPT_SELF_TEST=PASS positives=1 negatives=14");
        } finally {
            try (var paths = Files.walk(dir)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        require(args.length == 1);
        if (args[0].equals("--self-test")) selfTest();
        else System.out.println("RECORD_JUNIT_RECEIPT=PASS tests=" + verify(Path.of(args[0])) + " failures=0 errors=0 skipped=0");
    }
}
