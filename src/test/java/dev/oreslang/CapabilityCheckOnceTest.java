package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The capability check visits each declaration once per policy, and misses nothing by doing so.
 * The type checker already refuses some of these programs; this check must not rely on that.
 */
final class CapabilityCheckOnceTest {
    private static void check(String source) {
        CapabilityChecker.check(Parser.parse(source), IsolatePolicy.developer());
    }

    @Test void aLongCallChainIsCheckedInLinearTime() {
        StringBuilder source = new StringBuilder("fnc step0(): int { return 1; }\n");
        for (int i = 1; i <= 60; i++) {
            source.append("fnc step%d(): int { return step%d() + step%d(); }\n".formatted(i, i - 1, i - 1));
        }
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> check(source.toString()));
    }

    private static final String LOCK = """
            fnc inner(int n): void { if n > 0 do outer(n - 1); fi val lock = SharedMutex.new(1); return; }
            fnc outer(int n): void { inner(n); return; }
            pub fnc main(): void { outer(2); return; }
            """;

    private static final String WORKER = """
            define isoactor Worker as
              pub fnc run(): void { outer(0); return; }
            end
            """;

    @Test void aHelperAllowedOutsideAnActorIsStillRefusedInside() {
        assertDoesNotThrow(() -> check(LOCK));
        // main reaches outer first, under a policy that allows it.
        assertThrows(SecurityException.class, () -> check(LOCK + WORKER));
        assertThrows(SecurityException.class, () -> check(WORKER + LOCK));
    }

    @Test void aClassAllowedOutsideAnActorIsStillRefusedInside() {
        String box = """
                define class Box as
                  pub touch(): void { val lock = SharedMutex.new(1); return; }
                end
                fnc use(Box b): void { b.touch(); return; }
                """;
        assertDoesNotThrow(() -> check(box));
        assertThrows(SecurityException.class, () -> check(box
                + """
                define isoactor Worker as
                  pub fnc run(): void { val b = new Box(); return; }
                end
                """));
    }
}
