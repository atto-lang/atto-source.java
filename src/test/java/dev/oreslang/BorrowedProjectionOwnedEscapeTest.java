package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BorrowedProjectionOwnedEscapeTest {
    private static final String TYPES = """
            define class Leaf as
              pub let int number = 42;
            end
            define class Parcel as
              pub let Leaf child = new Leaf();
            end
            define class Wrapper as
              pub let Parcel parcel = new Parcel();
            end
            """;
    private static void reject(String body) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(TYPES + body)));
        assertTrue(failure.getMessage().contains("E_BORROW"), failure::getMessage);
    }
    private static void accept(String body) {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES + body)));
    }
    @Test void borrowedFieldCannotBecomeOwnedReturn() {
        reject("fnc bad(borrow Parcel input): Leaf { return input.child; }");
    }
    @Test void nestedBorrowedFieldCannotBecomeOwnedBinding() {
        reject("fnc bad(borrow Wrapper input): Leaf { val alias = input.parcel.child; return alias; }");
    }
    @Test void copyScalarReadThroughBorrowRemainsLegal() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "fnc valid(borrow Leaf input): int { return input.number; }")));
    }
    @Test void freshOwnedValueRemainsLegal() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "fnc valid(): Leaf { return new Leaf(); }")));
    }
    @Test void nestedCopyScalarReadThroughBorrowRemainsLegal() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "fnc valid(borrow Wrapper input): int { return input.parcel.child.number; }")));
    }
    @Test void borrowedProjectionCannotEscapeThroughOwnedArgument() {
        reject("fnc consume(take! Leaf value): int { return value.number; } "
                + "fnc bad(borrow Wrapper input): int { return consume(input.parcel.child); }");
        reject("fnc consume(Leaf value): Leaf { return value; } "
                + "fnc bad(borrow Wrapper input): Leaf { return consume(input.parcel.child); }");
    }
    /** implicit-argument-borrow-v1: an ordinary formal is a read loan, not a move. */
    @Test void borrowedProjectionCanBeLentToAnOrdinaryArgument() {
        accept("fnc peek(Leaf value): int { return value.number; } "
                + "fnc valid(borrow Wrapper input): int { return peek(input.parcel.child); }");
        accept("define class Numbers as pub val Array<int> values; end "
                + "fnc same(Array<int> a, Array<int> b): bool { return a.size == b.size && a.get(0) == b.get(0); } "
                + "fnc valid(borrow Numbers input): bool { return same(input.values, input.values); }");
    }
    @Test void arrayFormalThatKeepsItsArgumentIsNotALoan() {
        reject("define class Numbers as pub val Array<int> values; end "
                + "fnc keep(Array<int> a): Array<int> { return a; } "
                + "fnc bad(borrow Numbers input): Array<int> { return keep(input.values); }");
    }
    @Test void lentProjectionBlocksMoveAndMutableBorrowOfItsRoot() {
        reject("fnc both(Leaf a, take! Parcel b): int { return a.number; } "
                + "fnc bad(): int { let p = new Parcel(); return both(p.child, take! p); }");
        reject("fnc both(Leaf a, borrow mut Parcel b): int { return a.number; } "
                + "fnc bad(): int { let mut p = new Parcel(); return both(p.child, rt mut borrow p); }");
    }
    @Test void overrideThatKeepsItsArgumentPreventsProjectedLoan() {
        reject("define class Base as pub look(Leaf v): Leaf { return new Leaf(); } end "
                + "define class Keeper extends Base as pub look(Leaf v): Leaf { return v; } end "
                + "fnc bad(borrow Parcel input, Base b): Leaf { return b.look(input.child); }");
        reject("define class Numbers as pub val Array<int> values; end "
                + "define class Base as pub look(Array<int> v): Array<int> { return new Array<int>(); } end "
                + "define class Keeper extends Base as pub look(Array<int> v): Array<int> { return v; } end "
                + "fnc bad(borrow Numbers input, Base b): Array<int> { return b.look(input.values); }");
    }
    private static final String HISTORY = "pub define class History as "
            + "pub let mut Array<int> values = new Array<int>(); end ";
    @Test void constructorThatOnlyReadsAnArrayFieldBorrowsIt() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(HISTORY
                + "pub define class Snap as let Array<int> values; "
                + "pub constructor(Array<int> values) { let mut Array<int> copy = new Array<int>(); "
                + "for (let int i = 0; i < values.size; i = i + 1) { copy.add(values.get(i)); } "
                + "self.values = copy; } end "
                + "fnc valid(borrow History input): Snap { return new Snap(input.values); }")));
    }
    @Test void constructorThatKeepsAnArrayFieldIsRejected() {
        for (String body : new String[] {
                "self.values = other;",
                "let t = other; self.values = t;",
                "self.values = arguments[0];"}) {
            reject(HISTORY + "pub define class Snap as let Array<int> values; "
                    + "pub constructor(Array<int> other) { " + body + " } end "
                    + "fnc bad(borrow History input): Snap { return new Snap(input.values); }");
        }
    }
    @Test void constructorLoanBlocksMovingItsRootInALaterArgument() {
        reject(HISTORY + "pub define class Snap as let int count; "
                + "pub constructor(Array<int> values, History owner) { self.count = values.size; } end "
                + "fnc bad(): Snap { let h = new History(); return new Snap(h.values, h); }");
    }
    @Test void argumentsSlotCannotTurnALoanIntoAnOwnedValue() {
        reject("fnc bad(Leaf input): Leaf { return arguments[0]; }");
        // The array formal is owned here, so the caller's array has moved.
        var moved = assertThrows(IllegalArgumentException.class, () -> OwnershipChecker.check(Parser.parse(
                "fnc leak(Array<int> input): Array<int> { let int n = input.size; return arguments[0]; } "
                + "fnc bad(): int { let a = new Array<int>(); let b = leak(a); return a.size; }")));
        assertTrue(moved.getMessage().contains("E_MOVED"), moved::getMessage);
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(
                "fnc valid(int first, int second): int { return arguments[0]; }")));
    }
    @Test void scalarSnapshotCanBeUsedToConstructFreshOwnedObject() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "define class Snapshot as pub val int number; end "
                + "fnc valid(borrow Wrapper input): Snapshot { "
                + "return new Snapshot(input.parcel.child.number); }")));
    }
    @Test void borrowedArrayElementCannotBecomeOwnedReturn() {
        reject("fnc bad(borrow Array<Leaf> input): Leaf { return input[0]; }");
    }
    @Test void scalarArrayElementReadThroughBorrowRemainsLegal() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "fnc valid(borrow Array<int> input): int { return input[0]; }")));
    }

    @Test void structuralScalarIndexRetainsClosedFieldDomain() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "define interface PointLike x: int; y: int; end "
                + "fnc read(structural PointLike input, string key): int { return input[key]; }")));
    }
    @Test void structuralMixedIndexCannotBecomeOwned() {
        reject("define interface Mixed x: int; child: Leaf; end "
                + "fnc bad(structural Mixed input, string key): Leaf { return input[key]; }");
    }
    @Test void structuralKnownScalarIndexDoesNotRequireAllFieldsCopy() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "define interface Mixed x: int; child: Leaf; end "
                + "fnc read(structural Mixed input): int { return input[\"x\"]; }")));
    }
    @Test void structuralKnownNonCopyIndexCannotBecomeOwned() {
        reject("define interface Mixed x: int; child: Leaf; end "
                + "fnc bad(structural Mixed input): Leaf { return input[\"child\"]; }");
    }
    @Test void structuralUnknownKeyDoesNotBecomeCopy() {
        reject("define interface PointLike x: int; y: int; end "
                + "fnc bad(structural PointLike input): int { return input[\"extra\"]; }");
    }
    @Test void borrowedScalarArrayRestCanBeDetached() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "define class Numbers as pub val Array<int> values; end "
                + "fnc snapshot(borrow Numbers input): Array<int> { "
                + "const [head, ...rest] = input.values; return rest; }")));
    }
    @Test void borrowedNonCopyArrayRestCannotBeDetached() {
        reject("define class Leaves as pub val Array<Leaf> values; end "
                + "fnc bad(borrow Leaves input): Array<Leaf> { "
                + "const [head, ...rest] = input.values; return rest; }");
    }
    @Test void borrowedScalarArrayItselfCannotBeReturned() {
        reject("define class Numbers as pub val Array<int> values; end "
                + "fnc bad(borrow Numbers input): Array<int> { return input.values; }");
    }
    @Test void borrowedListProjectionCannotBecomeOwnedBinding() {
        reject("define class TestItems as pub val List<Leaf> items; end "
                + "fnc invalid(borrow TestItems input): int { "
                + "val List<Leaf> alias = input.items; return 0; }");
    }
    @Test void borrowedListCanBeObservedWithoutCreatingOwnedAlias() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse(TYPES
                + "define class TestItems as pub val List<Leaf> items; end "
                + "fnc valid(borrow TestItems input): int { "
                + "let int sum = 0; for const item of input.items do "
                + "sum = sum + item.number; done return sum; }")));
    }
}
