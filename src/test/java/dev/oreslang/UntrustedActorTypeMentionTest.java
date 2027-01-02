package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An untrusted actor may not name a restricted type anywhere, not only in a declaration. */
class UntrustedActorTypeMentionTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "val SharedMutex<int> m = other;",
            "val f = |SharedMutex<int> lock| -> { return; };",
            "val f = |int x| -> { val g = |SharedMutex<int> lock| -> { return; }; return; };",
            "val r = helper<SharedMutex<int>>();"})
    void restrictedTypesAreRefused(String statement) {
        String untrusted = "fnc helper<T>(): int { return 1; } pub untrusted actor fnc worker(): void { " + statement + " return; }";
        SecurityException denied = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(Parser.parse(untrusted), IsolatePolicy.developer()));
        assertTrue(denied.getMessage().contains("SHARED_MEMORY"), denied::getMessage);
    }
}
