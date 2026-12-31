package dev.oreslang.types;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Bounded suspension report, not an independent source wait census. */
class BorrowReportSuspensionV1Test {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String DATA = "define class Parcel as pub val int value; end\n";
    private static final String SUSPEND = "\"effect\":\"Suspension\",\"op\":{\"op\":\"Suspend\"}";
    private static final String END_LOAN = "\"op\":\"EndBorrow\"";

    private static String line(String report, String function) {
        for (String line : report.split("\n")) {
            if (line.contains("\"function\":\"" + function + "\"")) return line;
        }
        return fail("no record for " + function + " in\n" + report);
    }

    @Test
    void namedTaskAwaitExportsTheActualCheckedLoanExpiry() {
        String prefix = DATA + "pub susp fnc main(): int { val p = new Parcel(21); "
                + "val pending = task<int> { return 21; }; const view = borrow! p; ";
        String pass = line(BorrowReportV1.report(prefix +
                "val m = view.value; val n = await pending; return n + m; }", "pass.atto", SHA), "main");
        assertTrue(pass.contains("\"verdict\":\"accept\""), pass);
        assertTrue(pass.contains(SUSPEND), pass);
        assertTrue(pass.contains(END_LOAN), pass);
        assertTrue(pass.indexOf(END_LOAN) < pass.indexOf(SUSPEND), pass);
        assertTrue(pass.contains("\"op\":\"Drop\",\"owner\":2"), pass);
        String fail = line(BorrowReportV1.report(prefix +
                "val m = view.value; val n = await pending; return n + m + view.value; }", "fail.atto", SHA), "main");
        assertTrue(fail.contains("\"code\":\"E_LOAN_SUSPEND\""), fail);
        assertTrue(fail.contains(SUSPEND), fail);
        assertTrue(fail.contains(END_LOAN), fail);
        assertTrue(fail.indexOf(SUSPEND) < fail.indexOf(END_LOAN), fail);
    }

    @Test
    void timerAwaitExportsSuspensionWithoutInventingAnEarlyLoanExpiry() {
        String prefix = DATA + "pub susp fnc main(): int { val p = new Parcel(21); ";
        String pass = line(BorrowReportV1.report(prefix + "val x = p.value; "
                + "await process.sleep_async(1); return x + 21; }", "timer.atto", SHA), "main");
        assertTrue(pass.contains("\"verdict\":\"accept\""), pass);
        assertTrue(pass.contains(SUSPEND), pass);
        String fail = line(BorrowReportV1.report(prefix + "const view = borrow! p; val x = view.value; "
                + "await process.sleep_async(1); return x + 21; }", "timer-loan.atto", SHA), "main");
        // The bounded production proof recognizes a named await, not a
        // computed timer operand. Preserve that conservative local rejection.
        assertTrue(fail.contains("\"code\":\"E_LOAN_SUSPEND\""), fail);
        assertTrue(fail.contains(SUSPEND), fail);
        assertTrue(fail.contains(END_LOAN), fail);
        assertTrue(fail.indexOf(SUSPEND) < fail.indexOf(END_LOAN), fail);
    }

    @Test
    void joinedSuspendingCallTransfersTheCheckedOwnedDataBeforeWait() {
        String report = BorrowReportV1.report(DATA
                + "susp fnc read_later(take! Parcel p): int { await process.sleep_async(10); return p.value; }\n"
                + "pub susp fnc main(): int { val p = new Parcel(21); "
                + "val result = await read_later(take! p); return result + result; }", "joined.atto", SHA);
        String later = line(report, "read_later");
        String main = line(report, "main");
        assertTrue(later.contains(SUSPEND), later);
        assertTrue(main.contains("\"copy\":false,\"send\":true"), main);
        assertTrue(main.contains("\"op\":\"TaskCaptureMove\",\"owner\":1"), main);
        assertTrue(main.indexOf("\"op\":\"TaskCaptureMove\"") < main.indexOf(SUSPEND), main);
        assertFalse(main.contains("mirUnavailable"), main);
    }

    @Test
    void unsupportedSuspensionShapesStayUnavailable() {
        String[] sources = {
                DATA + "pub susp fnc main(): int { val p = new Parcel(21); "
                        + "loop { val borrowed = borrow! p; if borrowed.value eq 21 then break; fi } return p.value + p.value; }",
                "pub susp fnc main(): int { return await task<int> { return 42; }; }",
                "pub susp fnc main(): int { val x = 42; val pending = task<int> { return x; }; return await pending; }",
        };
        for (String source : sources) {
            String main = line(BorrowReportV1.report(source, "unsupported.atto", SHA), "main");
            assertTrue(main.contains("mirUnavailable"), main);
            assertFalse(main.contains("\"mir\":{"), main);
        }
        String deferred = BorrowReportV1.report(DATA
                + "susp fnc read_later(borrow! Parcel p): int { await process.sleep_async(10); return p.value; }\n"
                + "pub susp fnc main(): int { val p = new Parcel(21); val pending = read_later(p); "
                + "val q = take! p; val result = await pending; return result + q.value; }", "deferred.atto", SHA);
        // read_later alone may hold its read loan while suspended. Starting it
        // without awaiting it, then moving the owner, is the unsafe part.
        String main = line(deferred, "main");
        assertTrue(main.contains("\"code\":\"E_LOAN_SUSPEND\""), deferred);
        assertFalse(main.contains("\"mir\":{"), deferred);
    }
}
