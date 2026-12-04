#!/usr/bin/env bash
set -euo pipefail
component_tmp=$(mktemp -d)
trap 'rm -rf "$component_tmp"' EXIT
javac --release 21 -Xlint:all -Werror -d "$component_tmp" \
  src/main/java/dev/oreslang/runtime/ActorSubtreeRetirement.java \
  tools/formal-standalone/subtree-retirement/Check.java
java -cp "$component_tmp" dev.oreslang.runtime.Check
javac --release 21 -Xlint:all -Werror -d "$component_tmp" \
  src/main/java/dev/oreslang/runtime/ManagedRestartConstructionFailure.java \
  src/main/java/dev/oreslang/runtime/ManagedRestartAdmission.java \
  tools/formal-standalone/managed-restart/CheckManagedRestart.java
java -cp "$component_tmp" dev.oreslang.runtime.CheckManagedRestart
javac --release 21 -Xlint:all -Werror -cp "$component_tmp" -d "$component_tmp" \
  tools/formal-standalone/managed-restart/CheckManagedRestartRecovery.java
java -cp "$component_tmp" dev.oreslang.runtime.CheckManagedRestartRecovery
javac --release 21 -Xlint:all -Werror -cp "$component_tmp" -d "$component_tmp" \
  tools/formal-standalone/managed-restart/CheckConstructionFailure.java
java -cp "$component_tmp" dev.oreslang.runtime.CheckConstructionFailure
javac --release 21 -Xlint:all -Werror -d "$component_tmp" \
  tools/formal-standalone/supervisor-lifecycle/CheckSupervisorLifecycle.java
java -cp "$component_tmp" dev.oreslang.runtime.CheckSupervisorLifecycle
# Isolated lane build: never put the stub ActorRuntime on the Maven classpath.
mkdir -p "$component_tmp/pinned-lane"
javac --release 21 -Xlint:all -Werror -d "$component_tmp/pinned-lane" \
  src/main/java/dev/oreslang/runtime/ActorSupervisorControlLane.java \
  src/main/java/dev/oreslang/runtime/ManagedRestartConstructionFailure.java \
  src/main/java/dev/oreslang/runtime/ManagedRestartAdmission.java \
  tools/formal-standalone/pinned-control-lane/ActorRuntime.java \
  tools/formal-standalone/pinned-control-lane/CheckPinnedControlLane.java
java -cp "$component_tmp/pinned-lane" dev.oreslang.runtime.CheckPinnedControlLane
rm -rf "$component_tmp"
tests=(ActorSupervisorControlLanePortTest ActorSupervisorControlAtomicTransferTest ActorSupervisorControlCounterSaturationTest ActorSupervisorControlV2Test ActorSupervisorControlConservationTest)
for t in "${tests[@]}"; do rm -f "target/surefire-reports/TEST-dev.oreslang.runtime.$t.xml"; done
selection=$(IFS=,; echo "${tests[*]}")
mvn -B -ntp -Dores.runtime.carriers=native -Dtest="$selection" -DfailIfNoTests=true test
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/Verify.java" <<'JAVA'
import java.nio.file.*;
import java.util.*;
import javax.xml.parsers.*;
class Verify {
  public static void main(String[] args) throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    var expected = Set.of("missingSecondRootReservationRejectsWholeTransferWithoutPartialMove",
      "staleOrOccupiedRootReservationNeverConsumesParentNotice", "transferredInFlightNoticeCannotBeDroppedByParentAck",
      "opposingTransfersDoNotDeadlockAndRetainEveryNotice", "staleAndForeignSettlementLeasesCannotAckANewerDelivery",
      "localDeliveryIdentityDoesNotDependOnAnExhaustibleCounter", "strictInvocationIdentitySurvivesRetainedObservationReoffers", "typedDecisionAdmissionIsStrictAndCannotResolvePriorInvocation", "competingAckAndRestartDecisionsHaveExactlyOneWinner", "admittedParentEscalationTransfersExactTypedIdentityAndRejectsLegacySettlement", "failedReceiptConstructionPreservesPendingNotice",
      "independentManagedPinsPreserveEligibleFifoAndAccounting",
      "unpublishedManagedSuccessorRetirementDoesNotAuthorizeAnotherReservation",
      "preconstructionReceiptFencesExactInvocationAcrossObservationRetry",
      "successorReservationPermanentlyExcludesPreconstructionReceipt");
    for (String test : args) {
      Path p = Path.of("target/surefire-reports/TEST-dev.oreslang.runtime." + test + ".xml");
      if (!Files.isRegularFile(p) || Files.isSymbolicLink(p)) throw new AssertionError("missing report: " + test);
      var root = factory.newDocumentBuilder().parse(p.toFile()).getDocumentElement();
      var cases = root.getElementsByTagName("testcase");
      if (!root.getTagName().equals("testsuite") || cases.getLength() == 0
          || Integer.parseInt(root.getAttribute("tests")) != cases.getLength()
          || !root.getAttribute("errors").equals("0") || !root.getAttribute("failures").equals("0")
          || !root.getAttribute("skipped").equals("0") || root.getElementsByTagName("failure").getLength() != 0
          || root.getElementsByTagName("error").getLength() != 0 || root.getElementsByTagName("skipped").getLength() != 0)
        throw new AssertionError("invalid report: " + test);
      if (test.equals("ActorSupervisorControlLanePortTest")) {
        var names = new HashSet<String>();
        for (int i=0;i<cases.getLength();i++) names.add(((org.w3c.dom.Element)cases.item(i)).getAttribute("name"));
        if (cases.getLength()!=expected.size() || !names.equals(expected)) throw new AssertionError("wrong regression set");
      }
      if (test.equals("ActorSupervisorControlV2Test")) {
        var names = new HashSet<String>();
        for (int i=0;i<cases.getLength();i++) names.add(((org.w3c.dom.Element)cases.item(i)).getAttribute("name"));
        var required = Set.of("typedRootDecisionDoesNotExecuteOrSettleAnEffect",
          "typedParentDecisionAcknowledgesWithoutInvokingLegacyCallback",
          "typedParentEscalationRetainsTypedInvocationAtRoot",
          "parentStopWinningBeforeTypedDecisionReturnCannotAdmitEscalation",
          "retiredLeafStopRequiresPhysicalBarrierAndExactInvocation",
          "retiredLeafStopRejectsCleanupFailureEvenAfterBarrier",
          "subtreeStopWaitsForRemovedChildFinalBarrier",
          "subtreeStopRejectsPreviouslyRetiredUnqualifiedChild",
          "managedRootRestartRetainsExactReplacementAcrossRetry",
          "managedRootRestartAdmissionFailureCannotAuthorizeReplay",
          "deferredManagedRestartCanProceedAfterCapacityReturns",
          "managedRootRestartRejectsReplacementInitializationFailure",
          "managedRestartSuccessorPinnedUntilFailedHandoff",
          "readyManagedReplacementFailureRemainsPinnedUntilSuccessSettlement",
          "managedRestartRejectedFactoryReoffersOriginalWithoutConstruction",
          "managedRestartAfterShutdownSealHasPreconstructionReceipt");
        if (!names.containsAll(required)) throw new AssertionError("missing typed decision integration regressions");
      }
      System.out.println("SUPERVISOR_CONTROL_JUNIT_PASS " + test + " tests=" + cases.getLength());
    }
  }
}
JAVA
java "$tmp/Verify.java" "${tests[@]}"
