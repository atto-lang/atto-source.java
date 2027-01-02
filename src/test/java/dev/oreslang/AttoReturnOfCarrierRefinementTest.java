package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AttoReturnOfCarrierRefinementTest {
    private static void check(String source) {
        TypeChecker.check(Parser.parseVersionedAtto(source, 2));
    }

    private static String signature(String result) {
        return "denote type F = ((). -> " + result + ");\n"
                + "denote type R = ReturnOf<F>;\n";
    }

    private static String pair(String from, String to) {
        return "fnc transfer(" + from + " value): " + to
                + " { return value; }\npub fnc main(): int { return 42; }\n";
    }

    @Test void projectedCarrierRetainsPayloadIdentityInBothDirections() {
        for (String type : new String[] {"Task<int>", "Task<bool>"}) {
            assertDoesNotThrow(() -> check(pair(type, type)), type);
            assertDoesNotThrow(() -> check(signature(type) + pair("R", type)), type);
            assertDoesNotThrow(() -> check(signature(type) + pair(type, "R")), type);
        }
    }

    @Test void wrongPayloadIsRejectedWithAndWithoutProjection() {
        for (String[] types : new String[][] {
                {"Task<int>", "Task<bool>"}, {"Task<bool>", "Task<int>"}}) {
            String actual = types[0], wrong = types[1];
            assertDoesNotThrow(() -> check(pair(actual, actual)), actual);
            assertDoesNotThrow(() -> check(pair(wrong, wrong)), wrong);
            assertThrows(IllegalArgumentException.class, () -> check(pair(actual, wrong)));
            assertThrows(IllegalArgumentException.class,
                    () -> check(signature(actual) + pair("R", wrong)));
            assertThrows(IllegalArgumentException.class,
                    () -> check(signature(actual) + pair(wrong, "R")));
        }
    }

    @Test void nestedCarrierCannotBeFlattened() {
        String nested = "Task<Option<int>>", shallow = "Task<int>";
        assertDoesNotThrow(() -> check(pair(nested, nested)));
        assertDoesNotThrow(() -> check(pair(shallow, shallow)));
        assertDoesNotThrow(() -> check(signature(nested) + pair("R", nested)));
        assertDoesNotThrow(() -> check(signature(nested) + pair(nested, "R")));
        assertThrows(IllegalArgumentException.class, () -> check(pair(nested, shallow)));
        assertThrows(IllegalArgumentException.class, () -> check(signature(nested) + pair("R", shallow)));
        assertThrows(IllegalArgumentException.class, () -> check(signature(nested) + pair(shallow, "R")));
    }
}
