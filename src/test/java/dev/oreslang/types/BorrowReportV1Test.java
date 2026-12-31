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
    void borrowedFormalsAreLoansOnCallerStorageAndFieldReadsGoThroughThem() {
        String report = BorrowReportV1.report(CLASS
                + "fnc get(C c): int { return c.x; }\n"
                + "pub fnc main(): int { val c = new C(); val n = get(c); return c.x + n; }\n", "b.atto", SHA);
        String get = line(report, "get");
        // Implicitly borrowed formal: synthetic Copy owner (never dropped here) + shared loan.
        assertTrue(get.contains("{\"op\":\"Init\",\"owner\":1,\"copy\":true,\"send\":false}"), get);
        assertTrue(get.contains("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Shared\"}"), get);
        assertTrue(get.contains("{\"op\":\"ReadThrough\",\"owner\":1,\"loan\":1}"), get);
        String main = line(report, "main");
        // Implicit borrow! of the argument for the call only.
        assertTrue(main.contains("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Shared\"}"), main);
        assertTrue(main.contains("{\"op\":\"EndBorrow\",\"loan\":1}"), main);
    }

    @Test
    void declaredConsumingFormalReportsTheSameConsumptionAsTheChecker() {
        String report = BorrowReportV1.report(CLASS
                + "fnc consume(take! C x): int { return x.x; }\n"
                + "fnc forward(take! C x): int { return consume(take! x); }\n"
                + "fnc forwardAgain(take! C x): int { return forward(take! x); }\n"
                + "pub fnc main(): int { val x = new C(); return forwardAgain(take! x) + x.x; }\n",
                "declared-owned.atto", SHA);
        for (String function : new String[] {"forward", "forwardAgain"}) {
            String forwarding = line(report, function);
            assertTrue(forwarding.contains("\"local\":{\"verdict\":\"accept\",\"code\":null}"), forwarding);
            assertTrue(forwarding.contains("{\"op\":\"Init\",\"owner\":1,\"copy\":false,\"send\":false}"), forwarding);
            assertTrue(forwarding.contains("{\"op\":\"Drop\",\"owner\":1}"), forwarding);
            assertFalse(forwarding.contains("mirUnavailable"), forwarding);
        }
        String main = line(report, "main");
        assertTrue(main.contains("\"local\":{\"verdict\":\"reject\",\"code\":\"E_MOVED\""), main);
        assertTrue(main.contains("{\"op\":\"Drop\",\"owner\":1}"), main);
        assertFalse(main.contains("\"op\":\"Borrow\""), main);
        assertTrue(main.indexOf("{\"op\":\"Drop\",\"owner\":1}") < main.indexOf("{\"op\":\"Read\",\"owner\":1}"), main);
    }

    @Test
    void sameNamedFormalsKeepTheirOwnDeclaredOwnershipContracts() {
        String report = BorrowReportV1.report(CLASS
                + "fnc consume(take! C x): int { return x.x; }\n"
                + "fnc forward(take! C x): int { return consume(take! x); }\n"
                + "fnc read(C x): int { return x.x; }\n"
                + "pub fnc main(): int { val x = new C(); val n = read(x); return n + forward(take! x); }\n",
                "mixed-formals.atto", SHA);
        String read = line(report, "read");
        assertTrue(read.contains("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Shared\"}"), read);
        String main = line(report, "main");
        assertTrue(main.contains("\"local\":{\"verdict\":\"accept\",\"code\":null}"), main);
        assertTrue(main.contains("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Shared\"}"), main);
        assertTrue(main.contains("{\"op\":\"Drop\",\"owner\":1}"), main);
    }

    @Test
    void branchesAreStructuredBlocksWithScopeEndReleases() {
        String report = BorrowReportV1.report(CLASS
                + "pub fnc main(): int { val int n = 1; if n > 0 then val c = new C(); "
                + "if n > 1 then val d = take! c; fi fi return n; }\n", "i.atto", SHA);
        String main = line(report, "main");
        assertTrue(main.contains("\"mir\":{"), main);
        // d is dropped at its scope end; c was consumed on only one inner path.
        assertTrue(main.contains("{\"op\":\"Drop\",\"owner\":3}"), main);
        assertTrue(main.contains("{\"op\":\"DropIfOwned\",\"owner\":2}"), main);
        assertTrue(main.contains("\"successors\":[1,2]"), main);
    }

    @Test
    void methodCallsBorrowTheReceiverAfterTheArguments() {
        String report = BorrowReportV1.report(
                "define class C as pub let int x = 1; pub get(): int { return self.x; } end\n"
                + "pub fnc main(): int { val c = new C(); return c.get(); }\n", "c.atto", SHA);
        String main = line(report, "main");
        assertTrue(main.contains("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Shared\"}"), main);
        assertTrue(main.contains("{\"op\":\"EndBorrow\",\"loan\":1}"), main);
    }

    @Test
    void outsideTheProfileFailsClosedWithAReason() {
        String report = BorrowReportV1.report(CLASS
                + "pub fnc main(): int { val int n = 3; while n > 0 { val c = new C(); } return n; }\n", "p.atto", SHA);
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
