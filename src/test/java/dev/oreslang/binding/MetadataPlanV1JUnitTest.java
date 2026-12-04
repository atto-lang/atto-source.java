package dev.oreslang.binding;

import org.junit.jupiter.api.Test;

final class MetadataPlanV1JUnitTest {
    @Test void literalSyntaxContract() { MetadataSyntaxV1Test.main(new String[0]); }
    @Test void finiteMetadataContract() { MetadataPlanV1Test.main(new String[0]); }
}
