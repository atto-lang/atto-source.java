package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedTrapOptionNormalizationTest {
    @Test void someNoneAndOuterResultExecuteWithStaticShape() {
        String source = """
            fnc input(bool present): Option<int> {
                return present ? Some(42) : None;
            }
            fnc outer(bool present): Result<Option<int>, Error> {
                return Ok(input(present));
            }
            pub fnc main(): int {
                val Result<int, Error> a = trap! input(true);
                val Result<int, Error> b = trap! input(false);
                val Result<int, Error> c = trap! outer(true);
                val Result<int, Error> d = trap! outer(false);
                val Result<Option<int>, Error> e = trap!? outer(false);
                if a.is_err() || b.is_ok() || c.is_err() || d.is_ok() || e.is_err() then return 1; fi
                if !e.unwrap().is_none() then return 2; fi
                return a.unwrap() + c.unwrap() - 42;
            }
            """;
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(OresLanguage.ID, source).asLong());
        }
    }
}
