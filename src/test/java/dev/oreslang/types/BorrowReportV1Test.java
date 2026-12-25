package dev.oreslang.types;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BorrowReportV1Test {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String CLASS = "define class C as pub let int x = 1; end\n";

    private static String line(String report, String function) {
        for (String line : report.split("\n")) {
            if (line.contains("\"function\":\"" + function + "\"")) return line;
        }
        return fail("no record for " + function + " in\n" + report);
    }

    @Test
    void acceptedStraightLineFunctionsExportCanonicalMir() {
        String report = BorrowReportV1.report(CLASS
                + "fnc g(take! C c): int { return 1; }\n"
                + "pub fnc main(): int { val c = new C(); val d = take! c; return g(d); }\n", "s.atto", SHA);
        String main = line(report, "main");
        assertTrue(main.contains("\"schema\":\"atto-borrow-backend-report-v1\""), main);
        assertTrue(main.contains("\"backend\":\"java\""), main);
        assertTrue(main.contains("\"local\":{\"verdict\":\"accept\",\"code\":null}"), main);
        // Move introduces its destination: no Init for owner 2.
        assertTrue(main.contains("{\"op\":\"Init\",\"owner\":1,\"copy\":false,\"send\":false}"), main);
        assertTrue(main.contains("{\"op\":\"Move\",\"from\":1,\"into\":2}"), main);
        assertFalse(main.contains("\"owner\":2,\"copy\""), main);
        assertTrue(main.contains("{\"op\":\"Drop\",\"owner\":2}"), main);
        assertTrue(main.endsWith("}"), main);
    }

    @Test
    void theCheckerVerdictIsAttributedToTheFailingFunction() {
        String report = BorrowReportV1.report(CLASS
                + "fnc g(take! C c): int { return 1; }\n"
                + "pub fnc main(): int { val c = new C(); val n = g(take! c); return g(take! c); }\n", "m.atto", SHA);
        assertTrue(line(report, "g").contains("\"verdict\":\"accept\""), report);
        String main = line(report, "main");
        assertTrue(main.contains("\"verdict\":\"reject\",\"code\":\"E_MOVED\""), main);
        // The lowering still exports the graph, so the master can confirm the rejection.
        assertTrue(main.contains("\"mir\":{"), main);
    }

    @Test
    void outsideTheProfileFailsClosedWithAReason() {
        String report = BorrowReportV1.report(CLASS
                + "pub fnc main(): int { val c = new C(); return c.x; }\n", "p.atto", SHA);
        String main = line(report, "main");
        assertTrue(main.contains("\"mirUnavailable\":"), main);
        assertFalse(main.contains("\"mir\":{"), main);
    }

    @Test
    void parseErrorsAreModuleLevelNonOwnershipRejects() {
        String report = BorrowReportV1.report("pub fnc main(: int {", "e.atto", SHA);
        String module = line(report, "<module>");
        assertTrue(module.contains("\"verdict\":\"reject\""), module);
        assertTrue(module.contains("rejected before ownership analysis"), module);
    }
}
