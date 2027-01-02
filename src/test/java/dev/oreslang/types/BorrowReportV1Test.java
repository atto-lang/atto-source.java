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
                + "fnc g(rebind C c): int { return 1; }\n"
                + "pub fnc main(): int { val c = new C(); val d = take! c; return g(take! d); }\n", "s.atto", SHA);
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
                + "fnc g(rebind C c): int { return 1; }\n"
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
                + "fnc consume(rebind C x): int { return x.x; }\n"
                + "fnc forward(rebind C x): int { return consume(take! x); }\n"
                + "fnc forward_again(rebind C x): int { return forward(take! x); }\n"
                + "pub fnc main(): int { val x = new C(); return forward_again(take! x) + x.x; }\n",
                "declared-owned.atto", SHA);
        for (String function : new String[] {"forward", "forward_again"}) {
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
                + "fnc consume(rebind C x): int { return x.x; }\n"
                + "fnc forward(rebind C x): int { return consume(take! x); }\n"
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
    void methodCallsBorrowTheReceiver() {
        String report = BorrowReportV1.report(
                "define class C as pub let int x = 1; pub get(): int { return self.x; } end\n"
                + "pub fnc main(): int { val c = new C(); return c.get(); }\n", "c.atto", SHA);
        String main = line(report, "main");
        assertTrue(main.contains("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Shared\"}"), main);
        assertTrue(main.contains("{\"op\":\"EndBorrow\",\"loan\":1}"), main);
    }

    @Test
    void methodCallsBorrowTheReceiverBeforeTheArguments() {
        String report = BorrowReportV1.report(
                "define class C as pub let int x = 1; pub put(int v): int { self.x = self.x + v; return self.x; } end\n"
                + "pub fnc main(): int { let mut c = new C(); return c.put(c.x); }\n", "c.atto", SHA);
        String main = line(report, "main");
        assertTrue(main.contains("\"verdict\":\"reject\",\"code\":\"E_BORROW\""), main);
        int lent = main.indexOf("{\"op\":\"Borrow\",\"owner\":1,\"loan\":1,\"kind\":\"Mutable\"}");
        int read = main.indexOf("{\"op\":\"Read\",\"owner\":1}");
        assertTrue(0 <= lent && lent < read, main);
    }

    @Test
    void outsideTheProfileFailsClosedWithAReason() {
        String report = BorrowReportV1.report(CLASS
                + "pub fnc main(): int { val c = new C(); val f = |int x| -> x + c.x; return f(1); }\n", "p.atto", SHA);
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
    @Test
    void freshScalarDataIsLentForTheWholeCallAndRetiredOnce() {
        String report = BorrowReportV1.report(CLASS
                + "fnc make(): C { return new C(); }\n"
                + "fnc sum(C a, C b): int { return a.x + b.x; }\n"
                + "pub fnc main(): int { return sum(make(), new C()); }\n", "fresh.atto", SHA);
        String factory = line(report, "make");
        assertTrue(factory.contains("{\"op\":\"Init\",\"owner\":1,\"copy\":false"), factory);
        assertTrue(factory.contains("{\"op\":\"Drop\",\"owner\":1}"), factory);
        String main = line(report, "main");
        assertFalse(main.contains("mirUnavailable"), main);
        assertTrue(main.contains("\"local\":{\"verdict\":\"accept\",\"code\":null}"), main);
        int next = 0;
        for (String op : new String[] {
            "\"op\":\"Init\",\"owner\":1", "\"op\":\"Borrow\",\"owner\":1",
            "\"op\":\"Init\",\"owner\":2", "\"op\":\"Borrow\",\"owner\":2",
            "\"op\":\"EndBorrow\",\"loan\":1", "\"op\":\"EndBorrow\",\"loan\":2",
            "\"op\":\"Drop\",\"owner\":2", "\"op\":\"Drop\",\"owner\":1", "\"op\":\"Return\""
        }) {
            int offset = main.indexOf(op, next);
            assertTrue(offset >= next, main);
            assertEquals(offset, main.lastIndexOf(op), main);
            next = offset + op.length();
        }
    }

    @Test
    void forAndWhileLoopsExportACfgWithABackEdge() {
        String report = BorrowReportV1.report(CLASS
                + "fnc get(C c): int { return c.x; }\n"
                + "pub fnc sum(int n): int { let int s = 0; for (let int i = 0; i < n; set i <- i + 1) { set s <- s + i; } return s; }\n"
                + "pub fnc main(): int { val c = new C(); let int k = 0; while k < 3 { set k <- k + get(c); } return k; }\n",
                "loop.atto", SHA);
        for (String fn : new String[] {"sum", "main"}) {
            String record = line(report, fn);
            assertTrue(record.contains("\"verdict\":\"accept\""), record);
            assertTrue(record.contains("\"mir\":{"), record);
            assertFalse(record.contains("mirUnavailable"), record);
            // Copy assignments are Read operands then a Write of the target.
            assertTrue(record.contains("{\"op\":\"Write\",\"owner\":"), record);
        }
        // sum: entry(0) -> head(1); head -> body(2), exit(3); body -> head.
        String sum = line(report, "sum");
        assertTrue(sum.contains("\"id\":0,") && sum.contains("\"successors\":[1]"), sum);
        assertTrue(sum.contains("\"successors\":[2,3]"), sum);
        assertTrue(sum.contains("\"id\":2,"), sum);
        // The body block jumps back to the loop head.
        assertTrue(sum.matches(".*\"id\":2,\"instructions\":\\[[^\\]]*\\],\"successors\":\\[1\\].*"), sum);
        // main: the implicit borrow of c for get() is a per-call loan inside the body.
        String main = line(report, "main");
        assertTrue(main.contains("\"kind\":\"Shared\""), main);
    }

    @Test
    void loopsThatNeedBreakOrMoveOnlyCountersStayOutsideTheProfile() {
        String report = BorrowReportV1.report(CLASS
                + "pub fnc forever(): int { let int k = 0; while true { set k <- k + 1; if k > 3 then return k; fi } return 0; }\n"
                + "pub fnc rebind(): int { let C c = new C(); set c <- new C(); return c.x; }\n",
                "noloop.atto", SHA);
        assertTrue(line(report, "forever").contains("mirUnavailable"), report);
        assertTrue(line(report, "rebind").contains("mirUnavailable"), report);
    }

    @Test
    void breakAndContinueEndTheScopesTheyLeave() {
        String report = BorrowReportV1.report(CLASS
                + "fnc get(C c): int { return c.x; }\n"
                + "pub fnc once(): int { val int n = 3; loop { val c = new C(); break; } return n; }\n"
                + "pub fnc skip(int n): int { let int s = 0; for (let int i = 0; i < n; set i <- i + 1) {"
                + " val c = new C(); if i > 2 then continue; fi set s <- s + get(c); } return s; }\n"
                + "pub fnc stop(): int { let int k = 0; while true { val c = new C();"
                + " if k > 3 then break; fi set k <- k + get(c); } return k; }\n",
                "jump.atto", SHA);
        for (String fn : new String[] {"once", "skip", "stop"}) {
            String record = line(report, fn);
            assertTrue(record.contains("\"mir\":{"), record);
            assertFalse(record.contains("mirUnavailable"), record);
        }
        // once: the loop-scoped owner is dropped on the break edge.
        String once = line(report, "once");
        assertTrue(once.contains("{\"op\":\"Init\",\"owner\":2,\"copy\":false,\"send\":false}},"
                + "{\"instructionId\":3,\"sourceNodeId\":3,\"effect\":\"Ownership\",\"op\":{\"op\":\"Drop\",\"owner\":2}}"),
                once);
        // Each move-only loop owner is dropped exactly once per path: on the jump and at the body end.
        for (String fn : new String[] {"skip", "stop"}) {
            String record = line(report, fn);
            int drops = record.split("\\{\"op\":\"Drop\",\"owner\":", -1).length - 1;
            assertTrue(drops >= 2, record);
            assertFalse(record.contains("DropIfOwned"), record);
        }
        // skip: continue and the body end both reach a shared update block.
        assertTrue(line(report, "skip").contains("\"op\":\"Write\""), line(report, "skip"));
    }

    @Test
    void jumpsOutsideTheProfileFailClosed() {
        String report = BorrowReportV1.report(CLASS
                + "pub fnc spin(): int { let int k = 0; loop { set k <- k + 1; } return k; }\n",
                "spin.atto", SHA);
        assertTrue(line(report, "spin").contains("mirUnavailable"), report);
    }
}
