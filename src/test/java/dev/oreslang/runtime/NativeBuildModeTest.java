package dev.oreslang.runtime;

import java.net.URL;
import java.net.URLClassLoader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class NativeBuildModeTest {
    @Test void nativeCapabilitiesCannotBeEnabledByExecutionPolicy() {
        for (var mode : ExecutionProfile.Mode.values()) {
            assertDoesNotThrow(() -> NativeBuildMode.requireCompatible(NativeBuildMode.Kind.JVM, mode));
            if (mode == ExecutionProfile.Mode.AOT) {
                assertDoesNotThrow(() -> NativeBuildMode.requireCompatible(NativeBuildMode.Kind.AOT, mode));
            } else {
                assertThrows(IllegalArgumentException.class,
                        () -> NativeBuildMode.requireCompatible(NativeBuildMode.Kind.AOT, mode));
            }
            if (mode == ExecutionProfile.Mode.JIT) {
                assertThrows(IllegalArgumentException.class,
                        () -> NativeBuildMode.requireCompatible(NativeBuildMode.Kind.HYBRID, mode));
            } else {
                assertDoesNotThrow(() -> NativeBuildMode.requireCompatible(NativeBuildMode.Kind.HYBRID, mode));
            }
        }
    }
    @Test void nativeReferenceModeIsBuildTimeAndDefaultsCompact() {
        assertEquals(NativeBuildMode.ManagedReferenceMode.COMPRESSED32,
                NativeBuildMode.parseManagedReferenceMode(true, "compressed32"));
        assertEquals(NativeBuildMode.ManagedReferenceMode.NATIVE64,
                NativeBuildMode.parseManagedReferenceMode(true, "native64"));
        assertEquals(NativeBuildMode.ManagedReferenceMode.JVM_MANAGED,
                NativeBuildMode.parseManagedReferenceMode(false, "native64"));
        assertEquals(NativeBuildMode.ManagedReferenceMode.JVM_MANAGED,
                NativeBuildMode.parseManagedReferenceMode(false, null));
        assertThrows(IllegalStateException.class,
                () -> NativeBuildMode.parseManagedReferenceMode(true, null));
        assertThrows(IllegalStateException.class,
                () -> NativeBuildMode.parseManagedReferenceMode(true, "auto"));
    }

    private static URLClassLoader runtimeWithoutImageInfo(boolean broken) {
        URL runtime = NativeBuildMode.class.getProtectionDomain().getCodeSource().getLocation();
        return new URLClassLoader(new URL[]{runtime}, ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals("org.graalvm.nativeimage.ImageInfo")) {
                    if (broken) throw new NoClassDefFoundError("unrelated dependency");
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };
    }

    @Test void aDirectJvmGuestCanRunWithoutTheNativeImageSdk() throws Exception {
        try (var loader = runtimeWithoutImageInfo(false)) {
            Class<?> mode = Class.forName(NativeBuildMode.class.getName(), true, loader);
            assertSame(loader, mode.getClassLoader());
            assertEquals("JVM", mode.getMethod("kind").invoke(null).toString());
            assertEquals("JVM_MANAGED", mode.getMethod("managedReferenceMode").invoke(null).toString());
            assertEquals("jit", mode.getMethod("defaultExecutionMode").invoke(null));
            assertEquals(false, mode.getMethod("fullGuestAotProven").invoke(null));
        }
    }

    @Test void anUnrelatedLinkageFailureStillStopsInitialization() throws Exception {
        try (var loader = runtimeWithoutImageInfo(true)) {
            var failure = assertThrows(NoClassDefFoundError.class,
                    () -> Class.forName(NativeBuildMode.class.getName(), true, loader));
            assertEquals("unrelated dependency", failure.getMessage());
        }
    }

    @Test void jvmDoesNotPretendToBeANativeImage() {
        assertEquals(NativeBuildMode.Kind.JVM, NativeBuildMode.kind());
        assertEquals(NativeBuildMode.ManagedReferenceMode.JVM_MANAGED,
                NativeBuildMode.managedReferenceMode());
        assertEquals("jit", NativeBuildMode.defaultExecutionMode());
        assertEquals(ExecutionProfile.Mode.JIT,
                IsolatePolicy.executionProfileFromApplicationArguments(new String[0]).mode());
        assertEquals(ExecutionProfile.Mode.AOT,
                IsolatePolicy.executionProfileFromApplicationArguments(new String[] {"--ores-execution-mode=aot"}).mode());
    }
}
