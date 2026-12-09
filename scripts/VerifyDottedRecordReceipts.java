import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

final class VerifyDottedRecordReceipts {
    private static final Set<String> REQUIRED = Set.of(
        "checkedAstNestedRecordPunsRunActualGuest",
        "nestedPunsAreRealGuestValuesNotFlattened",
        "emptyRecordsAndAnonymousArgumentsRun",
        "duplicateAndBareCaptureRejectInProductionParser",
        "undefinedCaptureReachesSemanticAdmissionAndRejects",
        "readonlyCaptureCannotCreateWritableAlias");

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 1, "expected Surefire report directory");
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        for (String suite : new String[]{"DottedRecordGuestTest", "RecursiveRecordParserTest"}) {
            String qualified = "dev.oreslang." + suite;
            var root = factory.newDocumentBuilder().parse(Path.of(args[0], "TEST-" + qualified + ".xml").toFile()).getDocumentElement();
            require(root.getTagName().equals("testsuite") && root.getAttribute("name").equals(qualified), "wrong suite: " + suite);
            var nodes = root.getElementsByTagName("testcase");
            require(nodes.getLength() > 0 && Integer.parseInt(root.getAttribute("tests")) == nodes.getLength(), "empty or inconsistent suite: " + suite);
            var cases = new HashSet<String>();
            for (int i = 0; i < nodes.getLength(); i++) {
                var test = (Element) nodes.item(i);
                require(test.getAttribute("classname").equals(qualified) && !test.getAttribute("name").isBlank() && cases.add(test.getAttribute("name")), "invalid or duplicate test: " + suite);
            }
            for (String tag : new String[]{"failure", "error", "skipped"}) {
                require(root.getElementsByTagName(tag).getLength() == 0 && Integer.parseInt(root.getAttribute(tag.equals("skipped") ? tag : tag + "s")) == 0, "nonpassing " + tag + ": " + suite);
            }
            if (suite.equals("DottedRecordGuestTest")) require(cases.equals(REQUIRED), "wrong guest inventory");
            System.out.println("EXECUTED " + suite + " " + cases.size());
        }
    }
}
