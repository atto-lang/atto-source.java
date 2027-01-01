package dev.oreslang.types;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Structured ownership exits and named selectors use actual source-checked MIR. */
class BorrowReportControlV1Test {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String DATA = "define class Parcel as pub val int value; end\n";
    private static final String SHARED_SELECT = """
            fnc pick<lt! a>(bool flag, Borrow<Parcel, lt=a> left, Borrow<Parcel, lt=a> right)
                    -> Borrow<Parcel, lt=a> {
              if flag do return left; fi
              return right;
            }
            """;
    private static final String SEPARATE_SELECT = """
            fnc pick<lt! a, lt! b>(Borrow<Parcel, lt=a> left, Borrow<Parcel, lt=b> right)
                    -> Borrow<Parcel, lt=a> {
              return left;
            }
            """;

    private static String line(String report, String function) {
        for (String line : report.split("\n")) {
            if (line.contains("\"function\":\"" + function + "\"")) return line;
        }
        return fail("no record for " + function + " in\n" + report);
    }

    private static String report(String body) {
        return line(BorrowReportV1.report(DATA + body, "control.atto", SHA), "main");
    }

    private static void hasMir(String line, String verdict) {
        assertTrue(line.contains("\"verdict\":\"" + verdict + "\""), line);
        assertTrue(line.contains("\"mir\":{"), line);
        assertFalse(line.contains("mirUnavailable"), line);
    }

    @Test
    void loopHasActualBackedgeAndBreakCleanup() {
        String accepted = report("""
                pub fnc main() -> int {
                  val p = new Parcel(21);
                  loop {
                    val local = new Parcel(p.value);
                    val q = take! local;
                    if q.value eq 21 do break; fi
                  }
                  return p.value + p.value;
                }
                """);
        hasMir(accepted, "accept");
        assertTrue(accepted.contains("\"successors\":[1]"), accepted);
        assertEquals(2, accepted.split("\\{\"op\":\"Drop\",\"owner\":3}", -1).length - 1, accepted);
        String rejected = report("""
                pub fnc main() -> int {
                  val p = new Parcel(21);
                  loop {
                    if p.value eq 21 do val q = take! p; break; fi
                  }
                  return p.value + p.value;
                }
                """);
        hasMir(rejected, "reject");
        assertTrue(rejected.contains("\"code\":\"E_MOVED\""), rejected);
        assertTrue(rejected.contains("\"op\":\"Move\",\"from\":1,\"into\":2"), rejected);
    }

    @Test
    void loopAndCatchRetainOuterLoansAcrossActualSuspension() {
        String loop = report("""
                pub susp fnc main() -> int {
                  val p = new Parcel(21);
                  const view = borrow! p;
                  loop {
                    if p.value eq 21 do await process.sleep_async(1); break; fi
                  }
                  return view.value + view.value;
                }
                """);
        hasMir(loop, "reject");
        assertTrue(loop.contains("\"code\":\"E_LOAN_SUSPEND\""), loop);
        assertEquals(2, loop.split("\\{\"op\":\"Suspend\"}", -1).length - 1, loop);
        String caught = report("""
                pub susp fnc main() -> int {
                  val p = new Parcel(21);
                  const view = borrow! p;
                  try {
                    if p.value eq 21 do await process.sleep_async(1); return 42; fi
                  } catch(e) { return view.value + view.value; }
                  return 42;
                }
                """);
        hasMir(caught, "reject");
        assertTrue(caught.contains("\"code\":\"E_LOAN_SUSPEND\""), caught);
        assertTrue(caught.indexOf("\"op\":\"Suspend\"") < caught.indexOf("\"op\":\"EndBorrow\""), caught);
    }

    @Test
    void catchReadsTheUnwoundOwnershipState() {
        String prefix = """
                pub fnc main() -> int {
                  val p = new Parcel(21);
                  try {
                """;
        String suffix = """
                  } catch(e) { return p.value + p.value; }
                  return 0;
                }
                """;
        String accepted = report(prefix + """
                    val owned = new Parcel(p.value);
                    val q = take! owned;
                    if q.value eq 21 do throw! new Error("fail"); fi
                """ + suffix);
        hasMir(accepted, "accept");
        String rejected = report(prefix + """
                    if p.value eq 21 do val q = take! p; throw! new Error("fail"); fi
                """ + suffix);
        hasMir(rejected, "reject");
        assertTrue(rejected.contains("\"code\":\"E_MOVED\""), rejected);
    }

    @Test
    void selectorsHoldAllActualLoansUntilTheChosenProjection() {
        String whole = BorrowReportV1.report(DATA + SHARED_SELECT + """
                pub fnc main() -> int {
                  val x = new Parcel(17);
                  val y = new Parcel(25);
                  return pick(true, x, y).value + pick(false, x, y).value;
                }
                """, "select.atto", SHA);
        String selector = line(whole, "pick");
        String main = line(whole, "main");
        hasMir(selector, "accept");
        hasMir(main, "accept");
        assertTrue(main.contains("\"successors\":[1,2]"), main);
        assertTrue(main.contains("\"op\":\"ReadThrough\",\"owner\":1,\"loan\":1"), main);
        assertTrue(main.contains("\"op\":\"ReadThrough\",\"owner\":2,\"loan\":2"), main);
        assertTrue(main.indexOf("\"op\":\"ReadThrough\",\"owner\":2,\"loan\":2")
                < main.indexOf("\"op\":\"EndBorrow\",\"loan\":1"), main);
        String moved = report(SEPARATE_SELECT + """
                pub fnc main() -> int {
                  val x = new Parcel(17);
                  val y = new Parcel(25);
                  val q = take! x;
                  return pick(x, y).value + q.value;
                }
                """);
        hasMir(moved, "reject");
        assertTrue(moved.contains("\"code\":\"E_MOVED\""), moved);
        assertTrue(moved.contains("\"op\":\"Borrow\",\"owner\":1"), moved);
    }

    @Test
    void strictSourceProfilePreservesExactScalarProjectionWidth() {
        String source = DATA + SHARED_SELECT + """
                pub fnc main() -> int {
                  val x = new Parcel(42);
                  val y = new Parcel(21);
                  val bound = pick(true, x, y).value;
                  val divisor = pick(false, x, y).value;
                  return bound - divisor;
                }
                """;
        String strict = line(BorrowReportV1.report(source, "strict.atto", SHA, true), "main");
        hasMir(strict, "accept");
        // The projected fields are still known to be int, and int / int is a double.
        String real = source.replace("bound - divisor", "bound / divisor");
        assertNotEquals(source, real);
        for (boolean profile : new boolean[] {true, false}) {
            String refused = line(BorrowReportV1.report(real, "real.atto", SHA, profile), "<module>");
            assertTrue(refused.contains("\"code\":\"E_TYPE\""), refused);
        }
    }
}
