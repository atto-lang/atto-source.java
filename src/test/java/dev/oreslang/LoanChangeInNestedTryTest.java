package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A {@code <-} loan may start or end in a try value that is a part of a larger expression. */
class LoanChangeInNestedTryTest {
    private static void check(String body) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse("""
                define class C as
                  pub let mut int x = 1;
                  pub plus(int v): int { return self.x + v; }
                end
                fnc beside(C c, int n): int { return c.x + n; }
                fnc eat(rebind C c): int { return c.x; }
                pub fnc main(): int {
                  let mut C a = new C(); let mut C b = new C(); let int k = 0;
                  let mut C c <- a;
                """ + body.replace("END", "catch (Error e) 2 end") + "\n}\n")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "return k + (try set c <- b; c.x END);",
        "set k <- k + beside(borrow! a, try set c <- b; c.x END); return k + c.x;",
        "set k <- c.x + (try set c <- b; c.x END); return k;",
        "set k <- k + (try set c <- b; set a <- new C(); c.x END); return k + a.x;",
        "set k <- (try set c <- b; c.x END) + (try set c <- a; c.x END); return k + c.x;",
        "set k <- k + (try if k > 4 do throw new Error(\"s\"); fi 1 catch (Error e) set c <- b; c.x end); return k + c.x;",
    })
    void mayChangeALoan(String body) {
        assertDoesNotThrow(() -> check(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // The call still holds the object that c had before.
        "return beside(c, try set a <- new C(); 1 END);",
        "return beside(c, try set a.x <- 5; 1 END);",
        "return beside(c, try eat(take! a) END);",
        "return beside(c, try set c <- new C(); 1 END);",
        "return beside(c, try set c <- b; set a <- new C(); 1 END);",
        "return beside(borrow! c, try set c <- b; set a <- new C(); 1 END);",
        "return c.plus(try set c <- b; eat(take! a) END);",
        // c is read later and may still borrow the object.
        "return (try set a <- new C(); 1 END) + c.x;",
        "return (try set c <- b; 1 END) + (try set b <- new C(); 1 END) + c.x;",
        "set k <- k + (try set c <- b; c.x END); set b <- new C(); return k + c.x;",
        "set k <- k + (try if k > 3 do throw new Error(\"s\"); fi set c <- b; c.x END); set a <- new C(); return k + c.x;",
        "set k <- k + (try set c <- b; set b <- new C(); c.x END); return k;",
    })
    void mayNotEndALoanThatIsInUse(String body) {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> check(body));
        assertTrue(refused.getMessage().contains("E_BORROW"), refused.getMessage());
    }
}
