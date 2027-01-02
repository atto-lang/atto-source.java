package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A loop over an array of objects lends the array until the loop ends. */
final class ArrayLoopLoanTest {
    private static void check(String body) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse("""
                define class C as
                  pub let int x = 1;
                end
                define class Bag as
                  pub let mut Array<C> items = [new C()];
                  pub let mut Array<C> others = [new C()];
                  pub let int total = 0;
                  pub grow(mut self)(): void { self.items.add(new C()); }
                  pub count(self)(): int { return self.total; }
                  pub sum(mut self)(): int {
                    for (const v of self.items) { self.total = self.total + v.x; }
                    return self.total;
                  }
                end
                fnc size(Array<C> a): int { return a.size; }
                fnc fill(mut Array<C> a): void { a.add(new C()); }
                pub susp fnc main(): int {
                  let int k = 0;
                  let mut Array<C> xs = [new C(), new C()];
                  let mut Array<C> ys = [new C()];
                """ + body + "\nreturn k;\n}\n")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "for (const v of xs) { xs.add(new C()); }",
        "for (const v of xs) { set k <- v.x; xs.set(0, new C()); continue; }",
        "for (const v of xs) { set xs <- [new C()]; }",
        "for (const v of xs) { xs.add(new C()); return v.x; }",
        "for (const v of xs) { if k > 1 then xs.pop(); fi }",
        "for (const v of xs) { xs[0].x = 4; set k <- v.x; }",
        "for (const v of xs) { for (const u of xs) { set k <- u.x; } xs.add(new C()); }",
        "for (const v of xs) { val m = borrow! mut xs; m.add(new C()); }",
        "for (const v of xs) { fill(borrow! mut xs); }",
        // An array in a field: the array itself, its elements and the whole object are lent.
        "let mut Bag b = new Bag(); for (const v of b.items) { b.items.add(new C()); }",
        "let mut Bag b = new Bag(); for (const v of b.items) { b.items = [new C()]; }",
        "let mut Bag b = new Bag(); for (const v of b.items) { b.items[0].x = 3; }",
        "let mut Bag b = new Bag(); for (const v of b.items) { b.grow(); }",
        "let mut Bag b = new Bag(); for (const v of b.items) { set b <- new Bag(); }",
    })
    void theBodyMayNotChangeTheArray(String body) {
        var error = assertThrows(RuntimeException.class, () -> check(body));
        assertTrue(error.getMessage().contains("E_BORROW"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "for (const v of xs) { set k <- k + v.x + xs[0].x + size(xs); } xs.add(new C()); set xs <- [new C()];",
        "for (const v of xs) { ys.add(new C()); set ys <- [new C()]; }",
        "for (const v of xs) { for (const u of xs) { set k <- k + u.x + v.x; } } xs.pop();",
        "for (const v of xs) { if k > 1 then break; fi set k <- k + 1; } xs.add(new C());",
        "try { for (const v of xs) { throw new Error(\"e\"); } } catch (Error e) { xs.add(new C()); }",
        "for (const v of xs) { await process.sleep_async(1); set k <- k + v.x; } xs.add(new C());",
        "let mut Bag b = new Bag(); set k <- b.sum();",
        "let mut Bag b = new Bag(); for (const v of b.items) { b.others.add(new C()); fill(borrow! mut ys); b.total = b.count() + v.x; } b.grow();",
        // Numbers are copied out of an array, so the loop lends nothing.
        "let mut Array<int> ns = [1, 2]; for (const n of ns) { if k < 3 then ns.add(n); fi set k <- k + 1; }",
    })
    void otherArraysAndTheTimeAfterTheLoopAreFree(String body) {
        assertDoesNotThrow(() -> check(body));
    }
}
