package dev.oreslang.runtime;
// A single closed-world entry point for the existing standalone host suites.
public final class OwnerCompletionNativeImageTest {
    public static void main(String[] args) throws Exception {
        OwnerCompletionPumpHostTest.main(args);
        OwnerCompletionFreeIndexTest.main(args);
        OwnerCompletionDifferentialTest.main(args);
        OwnerCompletionScalarTest.main(args);
        System.out.println("JAVA_OWNER_NATIVE_IMAGE_PASS suites=4");
    }
}
