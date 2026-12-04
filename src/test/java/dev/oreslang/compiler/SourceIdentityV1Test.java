package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;

/** Runs the standalone host codec checks during the ordinary Java test suite. */
final class SourceIdentityV1Test {
    @Test
    void sharedKnownAnswersAndRejectedFields() {
        SourceIdentityV1Check.main(new String[0]);
    }

    @Test
    void portablePathsAndCoordinateIdentity() {
        SourceIdentityPathCheck.main(new String[0]);
    }
    @Test
    void resolvedContextForwardingAndStableTraceIds() {
        SourceIdentityContextCheck.main(new String[0]);
    }
    @Test
    void boundedIdentityRegistryRejectsDuplicatesAndCollisions() {
        SourceIdentityRegistryCheck.main(new String[0]);
    }
    @Test
    void boundedIdentityRegistryModelAgreement() {
        SourceIdentityRegistryModelCheck.main(new String[0]);
    }
    @Test
    void typedSourceIdentityMacroValues() {
        SourceIdentityMacroValuesCheck.main(new String[0]);
    }
    @Test
    void logicalSourceCoordinateMapping() {
        SourceIdentityCoordinatesCheck.main(new String[0]);
    }
    @Test
    void indexedCoordinateMappingMatchesScanningReference() {
        SourceIdentityCoordinateIndexCheck.main(new String[0]);
    }
    @Test
    void routineScopeAndTypedTraceOverloads() {
        SourceIdentityScopeCheck.main(new String[0]);
    }
    @Test
    void exactRealShaIdentityAdmissionTranscript() throws Exception {
        SourceIdentityTranscriptCheck.main(new String[0]);
    }
}
