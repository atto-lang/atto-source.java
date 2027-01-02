package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class IndexedNominalTransferProofTest {
    private static final String TYPES = """
        define class Leaf as
          pub let int number = 42;
        end
        fnc consume(Leaf item): int { return item.number; }
        """;
    private static void reject(String body) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(TYPES + body)));
        assertTrue(error.getMessage().contains("E_MOVE_UNPROVEN"), error::getMessage);
    }
    @Test void listElementCannotBecomeOwnedReturn() {
        reject("fnc bad(List<Leaf> items): Leaf { return items[0]; }");
    }
    @Test void arrayElementCannotBecomeOwnedLocal() {
        reject("fnc bad(Array<Leaf> items): int { val alias = items[0]; return alias.number; }");
    }
    private static void accept(String body) {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES + body)), body);
    }
    private static void refuse(String code, String body) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(TYPES + body)), body);
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }
    /** A parameter that is only read lends its argument, so an element needs no {@code borrow!}. */
    @Test void elementIsLentToAReadingParameter() {
        accept("fnc good(List<Leaf> items): int { return consume(items[0]); }");
        accept("fnc good(Array<Leaf> items): int { return consume(items[0]) + consume(borrow! items[0]); }");
        accept("fnc both(Leaf a, Leaf b): int { return a.number + b.number; } "
                + "fnc good(Array<Leaf> items): int { return both(items[0], items[1]); }");
        accept("define class Tree as pub let Array<Leaf> leaves = new Array<Leaf>(); end "
                + "fnc good(Tree tree): int { return consume(tree.leaves[0]); }");
    }
    @Test void elementIsNotLentForWritingOrKeeping() {
        refuse("E_BORROW", "fnc change(mut Leaf item): void { item.number = 1; return; } "
                + "fnc bad(mut Array<Leaf> items): void { change(items[0]); return; }");
        refuse("E_BORROW", "fnc change(mut Leaf a, Leaf b): void { a.number = b.number; return; } "
                + "fnc bad(mut Array<Leaf> items): void { change(borrow! mut items[0], items[0]); return; }");
        refuse("E_", "fnc keep(mut Array<Leaf> to, rebind Leaf item): void { to.add(take! item); return; } "
                + "fnc bad(mut Array<Leaf> to, mut Array<Leaf> items): void { keep(borrow! mut to, take! items[0]); return; }");
        refuse("E_", "fnc both(Leaf a, rebind Array<Leaf> all): int { return a.number; } "
                + "fnc bad(): int { let items = new Array<Leaf>(); return both(items[0], take! items); }");
    }
    @Test void borrowedListElementCannotBecomeOwnedReturn() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(TYPES
                        + "fnc bad(borrow List<Leaf> items): Leaf { return items[0]; }")));
        assertTrue(error.getMessage().contains("E_BORROW"), error::getMessage);
    }
    @Test void scalarReadThroughBorrowRemainsLegal() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "fnc good(borrow List<int> counts): int { return counts[0]; }")));
    }
    @Test void scalarAndNonconsumingNestedReadRemainLegal() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "fnc good(List<int> counts, List<Leaf> items): int { return counts[0] + items[0].number; }")));
    }
}
