package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.IncrementalCompiler;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The type arguments of an imported generic function follow from the arguments, also for the ownership rules. */
final class CrossFileInferredGenericTest {
    private static final String PARTS = """
        define pub module parts as
          define pub class Part<T> as
            pub val String text;
            pub val (fnc(String) => T) made;
          end
          define pub enum Found<T> { All { states: Array<T> }, None { reason: String } }
          pub susp fnc read<T: Sendable>(Array<Part<T>> parts): Found<T> {
            val Array<T> all = [];
            for (let int i = 0; i < parts.size; set i <- i + 1) {
              const made = parts.get(i).made;
              all.add(made(parts.get(i).text));
            }
            return Found.All { states: all };
          }
          pub fnc keep<T>(rebind Part<T> part): Part<T> { return take! part; }
          pub fnc length<T>(Part<T> part): int { return part.text.length; }
        end
        """;
    // It has another name for the module than main.atto.
    private static final String BANK = """
        import module parts as others from "./parts.atto";
        define pub class Account as
          pub val String owner;
          pub val int balance;
        end
        fnc account(String text): Account { return new Account(text, text.length); }
        define pub class Bank as
          val String key;
          pub static fnc ref_for(String key): Bank { return new Bank(key); }
          pub fnc state(): others.Part<Account> { return new others.Part<Account>(self.key, account); }
          pub fnc twice(): others.Part<Account> { return self.state(); }
          pub fnc twice(int times): int { return times; }
        end
        """;
    private static final String READ = """
        pub susp fnc main(): int {
          const ada = Bank.ref_for("ada");
          const found = await parts.read([ada.state(), Bank.ref_for("bob").state()]);
          do match found over
            on All { states } -> { return states.get(0).balance + states.get(1).owner.length; }
            on None { reason } -> { return reason.length; }
          end
        }
        """;

    private static void compile(String body) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("parts.atto", PARTS);
        sources.put("bank.atto", BANK);
        sources.put("main.atto", """
            import class Bank from "./bank.atto";
            import class Account from "./bank.atto";
            import module parts from "./parts.atto";
            """ + body);
        new IncrementalCompiler().compile(sources);
    }

    private static void refused(String body, String expected) {
        Throwable failure = assertThrows(IllegalArgumentException.class, () -> compile(body), body);
        StringBuilder all = new StringBuilder();
        for (Throwable one = failure; one != null; one = one.getCause()) all.append(one.getMessage()).append('\n');
        assertTrue(all.toString().contains(expected), () -> "expected '" + expected + "' in: " + all);
    }

    @Test
    void theResultOfAMethodGivesTheType() {
        assertDoesNotThrow(() -> compile(READ));
        assertDoesNotThrow(() -> compile(READ.replace("parts.read(", "parts.read<Account>(")));
    }

    @Test
    void theInferredTypeIsNotAnyType() {
        refused(READ.replace("states.get(0).balance", "states.get(0).wrong"), "operator '+'");
        refused(READ.replace("parts.read(", "parts.read<int>("), "read");
    }

    @Test
    void aKnownSignatureStillTakesItsArguments() {
        String use = """
            pub fnc main(): int {
              const part = Bank.ref_for("ada").state();
              const first = parts.length(part);
              const kept = parts.keep(take! part);
              return first + parts.length(%s);
            }
            """;
        assertDoesNotThrow(() -> compile(use.formatted("kept")));
        refused(use.formatted("part"), "part");
    }
}
