package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A method call lends its object before it evaluates the arguments (atto-spec
 * language/implicit-argument-borrow-v1.md). If the method writes, no argument may
 * read the object, whether it has a name, is a field, or is {@code self}.
 */
class MethodReceiverLoanInArgumentsTest {
    private static void check(String body) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse("""
                define class D as
                  pub let mut int n = 1;
                  pub put(mut self)(int v): int { set self.n <- self.n + v; return self.n; }
                  pub get(): int { return self.n; }
                end
                define class C as
                  pub let mut int n = 1;
                  pub let mut D d = new D();
                  pub let mut D e = new D();
                  pub part(mut self)(): int { return self.d.put(self.n + self.e.n); }
                  pub put(mut self)(int v): int { set self.n <- self.n + v; return self.n; }
                  pub quiet(int v): int { set self.n <- self.n + v; return self.n; }
                  pub get(): int { return self.n; }
                  pub sum(C o, int v): int { return self.n + o.n + v; }
                  pub twice(mut self)(): int { let int v = self.n; return self.put(v); }
                end
                fnc look(C c): int { return c.n; }
                fnc see(D d): int { return d.n; }
                fnc both(mut D d, int v): int { return d.put(v); }
                fnc pair(mut D d, mut D e): int { return d.put(e.put(1)); }
                fnc call(Fnc<int, (int)> f): int { return f(1); }
                pub fnc main(): int {
                  let mut C a = new C(); let mut C b = new C(); let mut Array<int> xs = [1, 2];
                """ + body + "\n}\n")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "return a.put(a.n);",
        "return a.put(a.get());",
        "return a.put(look(a));",
        "return a.put(a.put(1));",
        "return a.quiet(a.n);",
        "return a.quiet(a.get());",
        "return b.put(a.put(a.n));",
        "return a.d.put(a.d.n);",
        "return a.d.put(a.d.get());",
        "return a.d.put(a.d.put(1));",
        "return a.d.put(see(a.d));",
        "return a.d.put(a.get());",
        "return a.d.put(a.put(1));",
        "return a.d.put(look(a));",
        "return a.d.put(call(|int v| -> a.d.n + v));",
        "return a.put(a.d.n);",
        "return both(borrow! a.d, a.d.n);",
        "return both(borrow! a.d, a.get());",
        "return pair(borrow! a.d, borrow! a.d);",
    })
    void anArgumentMayNotReadTheObjectThatTheMethodWrites(String body) {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> check(body));
        assertTrue(refused.getMessage().contains("E_BORROW"), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "let int v = a.n; return a.put(v);",
        "return a.put(b.n) + a.put(b.put(2));",
        "return a.sum(a, a.get());",
        "return a.twice() + a.n;",
        // Different fields of one object do not overlap.
        "return a.d.put(a.n);",
        "return a.d.put(a.e.n + a.e.get());",
        "return a.d.put(see(a.e));",
        "return both(borrow! a.d, a.n + a.e.put(1));",
        "return pair(borrow! a.d, borrow! a.e);",
        "return a.d.put(a.e.put(a.n)) + a.part();",
        // The elements are copied before the array changes.
        "xs.add(xs.size); xs.add(xs[0]); return xs.size;",
    })
    void otherArgumentsStay(String body) {
        assertDoesNotThrow(() -> check(body));
    }
}
