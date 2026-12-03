import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

class DottedRecordReceipt {
    static final Set<String> GUEST = Set.of(
        "checkedAstNestedRecordPunsRunActualGuest", "nestedPunsAreRealGuestValuesNotFlattened",
        "emptyRecordsAndAnonymousArgumentsRun", "duplicateAndBareCaptureRejectInProductionParser",
        "undefinedCaptureReachesSemanticAdmissionAndRejects", "readonlyCaptureCannotCreateWritableAlias");
    static final Set<String> PARSER = Set.of(
        "nestedRecordSpellingUsesOneAst", "callArgumentsAreNotAssignmentsOrCoalescedRecords",
        "quotedLabelsAreValidatedAndComparedAfterDecoding", "anonymousColonAndEqualsRecordsPreserveAstAndCallArity",
        "explicitBraceRecordCallIsNotNamedArgumentExpansion", "anonymousRecordSeparatorsAndDuplicateFieldsFailClosed",
        "inlinePairEntriesProduceTheSameRecordAst", "inlinePairEntriesDoNotAdmitAmbiguousOrDuplicateFields",
        "groupingAndTupleArityAreDistinct", "recordFactoryUsesSameIdentifierDomainAsLiteral",
        "recursiveProductsPreserveEachDelimiterLevel", "dottedAndBareRecordsPreserveFieldPunsAndNestedCallArity",
        "emptyExplicitRecordAndDirectTypedBraceHaveSameAst", "parenthesizedQuotedLabelsAcceptBothSeparators");

    static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
    static int check(byte[] bytes, String suite, Set<String> expected) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
        var root = doc.getDocumentElement();
        require(root.getTagName().equals("testsuite"), "expected single testsuite");
        require(root.getAttribute("name").equals(suite), "wrong suite");
        require(root.getAttribute("tests").equals(Integer.toString(expected.size())), "wrong test count");
        for (String tag : Set.of("failure", "error", "skipped")) {
            String count = tag.equals("skipped") ? tag : tag + "s";
            require(root.getAttribute(count).equals("0"), "nonzero or missing " + count);
            require(doc.getElementsByTagName(tag).getLength() == 0, "unexpected " + tag);
        }
        var actual = new HashSet<String>();
        var cases = doc.getElementsByTagName("testcase");
        require(cases.getLength() == expected.size(), "wrong testcase count");
        for (int i = 0; i < cases.getLength(); i++) {
            var test = (Element) cases.item(i);
            require(test.getParentNode() == root, "nested testcase");
            require(test.getAttribute("classname").equals(suite), "wrong testcase class");
            require(actual.add(test.getAttribute("name")), "duplicate testcase");
        }
        require(actual.equals(expected), "missing or unexpected testcase");
        return actual.size();
    }
    static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    static void reject(String text, String suite, Set<String> expected) throws Exception {
        try { check(bytes(text), suite, expected); }
        catch (IllegalArgumentException | SAXException expectedFailure) { return; }
        throw new IllegalStateException("invalid receipt accepted");
    }
    static void selfTest() throws Exception {
        String suite = "example.Sample";
        var names = Set.of("a", "b");
        String good = "<testsuite name='example.Sample' tests='2' failures='0' errors='0' skipped='0'>"
            + "<testcase classname='example.Sample' name='a'/>"
            + "<testcase classname='example.Sample' name='b'/></testsuite>";
        require(check(bytes(good), suite, names) == 2, "valid receipt");
        reject(good.replace("name='b'", "name='a'"), suite, names);
        reject(good.replace("name='b'", "name='c'"), suite, names);
        reject(good.replace("tests='2'", "tests='1'"), suite, names);
        reject(good.replace("skipped='0'", "skipped='1'"), suite, names);
        reject(good.replace("failures='0'", "failures='1'"), suite, names);
        reject(good.replace("errors='0'", "errors='1'"), suite, names);
        reject(good.replace("name='a'/>", "name='a'><failure/></testcase>"), suite, names);
        reject(good.replace("name='a'/>", "name='a'><skipped/></testcase>"), suite, names);
        reject(good.replace("classname='example.Sample'", "classname='other.Suite'"), suite, names);
        reject("<!DOCTYPE testsuite [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>" + good, suite, names);
        System.out.println("RECEIPT_SELF_TEST_PASS positive=1 negative=10");
    }
    public static void main(String[] args) throws Exception {
        selfTest();
        if (args.length == 1 && args[0].equals("--self-test")) return;
        require(args.length == 1, "expected report directory");
        for (var item : java.util.Map.ofEntries(
                java.util.Map.entry("DottedRecordGuestTest", Set.of("checkedAstNestedRecordPunsRunActualGuest", "nestedPunsAreRealGuestValuesNotFlattened", "emptyRecordsAndAnonymousArgumentsRun", "duplicateAndBareCaptureRejectInProductionParser", "undefinedCaptureReachesSemanticAdmissionAndRejects", "readonlyCaptureCannotCreateWritableAlias")),
                java.util.Map.entry("RecursiveRecordParserTest", Set.of("nestedRecordSpellingUsesOneAst", "callArgumentsAreNotAssignmentsOrCoalescedRecords", "quotedLabelsAreValidatedAndComparedAfterDecoding", "anonymousColonAndEqualsRecordsPreserveAstAndCallArity", "explicitBraceRecordCallIsNotNamedArgumentExpansion", "anonymousRecordSeparatorsAndDuplicateFieldsFailClosed", "inlinePairEntriesProduceTheSameRecordAst", "inlinePairEntriesDoNotAdmitAmbiguousOrDuplicateFields", "parenthesizedQuotedLabelsAcceptBothSeparators", "groupingAndTupleArityAreDistinct", "recordFactoryUsesSameIdentifierDomainAsLiteral", "recursiveProductsPreserveEachDelimiterLevel", "dottedAndBareRecordsPreserveFieldPunsAndNestedCallArity", "emptyExplicitRecordAndDirectTypedBraceHaveSameAst")),
                java.util.Map.entry("StrictAttoNumericReturnTest", Set.of("declaredRecordParametersPreserveExactMemberWidth", "recordMemberProvenanceCannotLaunderDifferentWidths", "nestedDeclaredRecordsRetainMemberWidth", "rejectsImplicitNarrowingOrWideningOfReturnedInteger", "rejectsDifferentFloatReturnPrecision", "allowsLiteralSpecializationInTypedReturnAndRejectsOverflow", "legacyReturnWideningRemainsAvailableOnlyOutsideStrictProfile", "genericEqualityNeedsMonomorphizationOrStaticallyProvenContract", "typedLocalAliasPreservesReturnWidth")),
                java.util.Map.entry("InlinePairLiteralParserTest", Set.of("atomicTokenDoesNotJoinAcrossTrivia", "mapAndRecordInlineFactoryEquivalence", "noUnsupportedStoredPairOrImplicitReclassification")),
                java.util.Map.entry("StoredPairStrictGuestTest", Set.of("sameNameFormsAndFactoryShareCheckedScalarAst", "actualStrictCheckedGuestExecution", "rejectUnsupportedOrUnsafeBeforeGuestExecution", "quotedRecordSeparatorsExecuteWithTheSameValue")),
                java.util.Map.entry("ReadonlyShapeGuest84Test", Set.of("structuralInterfaceToDifferentlyLaidOutClassesMustExecute", "bareAnonymousShapeToDifferentlyLaidOutClassesMustExecute")),
                java.util.Map.entry("ReadonlyShapeProjectionV1Test", Set.of("sp001ClassAOffsetZero", "sp002ClassBOffsetOneAndHostOracle84", "sp003ExtraPublicFieldAccepted", "sp004PrivateFieldRejected", "sp005MissingFieldRejected", "sp006WrongTypeRejected", "sp007SealedActorRejected", "sp008DynamicMapRejected", "sp009MutableFieldRejected", "sp010StaleLayoutRejected", "sp011ExpiredLoanRejected", "sp012DuplicateSourceNameRejected", "sp013OverlappingSourceOffsetsRejected", "sp014EmptyRequiredShapeRejected", "sp015MissingSourceIdentityRejected", "sp016DuplicateRequiredFieldRejected", "matchingNonI64TypesAreNotYetAnExecutableAbi", "callerCannotMutateProofFieldList"))).entrySet()) {
            String suite = "dev.oreslang." + item.getKey();
            int count = check(Files.readAllBytes(Path.of(args[0], "TEST-" + suite + ".xml")), suite, item.getValue());
            System.out.println("EXECUTED " + suite + " " + count);
        }
    }
}
