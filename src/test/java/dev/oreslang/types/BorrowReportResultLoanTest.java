package dev.oreslang.types;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BorrowReportResultLoanTest {
    private static String record(String source, String function) {
        String report = BorrowReportV1.report(source, "guest.atto", "a".repeat(40), true);
        return report.lines().filter(row -> row.contains("\"function\":\"" + function + "\""))
                .findFirst().orElseThrow(() -> new AssertionError(report));
    }

    private static void ordered(String report, String... events) {
        int offset = 0;
        for (String event : events) {
            int found = report.indexOf(event, offset);
            assertTrue(found >= 0, () -> event + " missing or out of order in " + report);
            offset = found + event.length();
        }
    }

    @Test void genericSelectorRetainsTheExactSecondLoanUntilTheRead() {
        String main = record("""
                define class Item as pub let int value = 21; end
                fnc right<T, lt! a, lt! b>(Borrow<T, lt=a> l, Borrow<T, lt=b> r): Borrow<T, lt=b> { return r; }
                pub fnc main(): int {
                  val x = new Item();
                  val y = new Item();
                  val view = right(x, y);
                  val old = view.value;
                  val moved = take! y;
                  return old + moved.value;
                }
                """, "main");
        ordered(main, "\"verdict\":\"accept\"", "\"Borrow\",\"owner\":1,\"loan\":1",
                "\"Borrow\",\"owner\":2,\"loan\":2", "\"EndBorrow\",\"loan\":1",
                "\"ReadThrough\",\"owner\":2,\"loan\":2", "\"EndBorrow\",\"loan\":2", "\"Move\",\"from\":2");
    }

    @Test void receiverAndFunctionFieldResultsAreNeverNewOwners() {
        String child = "define class Child as pub let int value = 21; end\n";
        for (boolean receiver : new boolean[] {true, false}) {
            String source = child + "define class Parent as pub let Child child = new Child(); "
                    + (receiver ? "pub read(): Borrow<Child> { return self.child; } end\n"
                                : "end\nfnc read(Parent p): Borrow<Child> { return p.child; }\n")
                    + "pub fnc main(): int { val p = new Parent(); val v = "
                    + (receiver ? "p.read()" : "read(p)") + "; return v.value + v.value; }";
            String producer = record(source, receiver ? "Parent.read" : "read");
            ordered(producer, "\"Borrow\"", "\"ReadThrough\"", "\"EndBorrow\"");
            String main = record(source, "main");
            ordered(main, "\"verdict\":\"accept\"", "\"Borrow\",\"owner\":1", "\"ReadThrough\",\"owner\":1",
                    "\"ReadThrough\",\"owner\":1", "\"EndBorrow\"");
            assertFalse(main.contains("\"Init\",\"owner\":2"), main);
        }
    }

    @Test void fieldAccessDoesNotGrantReferentPermissions() {
        String source = """
                define class Child as pub let int value = 21; end
                define class Parent as pub let mut Child child; end
                fnc update(mut Parent p): void { set p.child.value <- p.child.value + 1; return; }
                pub fnc main(): int { val p = new Parent(new Child()); update(borrow! p); return p.child.value; }
                """;
        ordered(record(source, "update"), "\"ReadThrough\"", "\"WriteThrough\"", "\"EndBorrow\"");
        ordered(record(source.replace("let mut Child", "let Child"), "update"),
                "\"verdict\":\"reject\"", "E_MUTABILITY", "mirUnavailable");
    }
}
