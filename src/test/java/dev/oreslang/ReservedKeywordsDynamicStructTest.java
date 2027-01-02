package dev.oreslang;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import dev.oreslang.parser.Token;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class ReservedKeywordsDynamicStructTest {
    @Test
    void reservedWordsRemainCallableNamesAndMapKeysOnly() {
        var tokens = new Lexer("stop do done tuple").scan();
        // Only `stop!` is reserved.
        assertEquals(Token.Type.IDENT, tokens.get(0).type());
        assertEquals(Token.Type.DO, tokens.get(1).type());
        assertEquals(Token.Type.DONE, tokens.get(2).type());
        // Modern tuple syntax is contextual, not a reserved lexer token.
        assertEquals(Token.Type.IDENT, tokens.get(3).type());

        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc stop(): int { return 1; }
                  routine do(): int { return 2; }
                  fnc done(): int { return 3; }

                  pub fnc main(): int {
                    val values = infer struct{stop: 4, 'do': 5, "done": 6};
                    return stop() + do() + done()
                        + values["stop"] + values["do"] + values["done"];
                  }
                end
                """)));

        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                define module app
                  fnc done(): int { return 1; }
                  fnc main(): void {
                    val callback = done;
                    return;
                  }
                end
                """));

        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                define module app
                  fnc main(): void {
                    val done = 1;
                    return;
                  }
                end
                """));

        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc main(): void {
                    val tuple = 1;
                    return;
                  }
                end
                """)));

        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define module app
                  pub fnc main(): int {
                    val values = infer struct{tuple: 4};
                    return values.tuple;
                  }
                end
                """)));
    }

    @Test
    void structKeysSupportQuotedAndReservedFormsButNotComputedKeys() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc make(): int {
                    const made = infer struct{
                      stop: 1,
                      'do': 2,
                      "done": 3,
                      plain: 4
                    };
                    return made.plain;
                  }
                end
                """)));

        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc bad(): void {
                    const key = 42;
                    const value = infer struct{`key`: 1};
                    return;
                  }
                end
                """)));

        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc bad(): void {
                    const value = infer struct{'same': 1, "same": 2};
                    return;
                  }
                end
                """)));
    }

    @Test
    void mapAllowsArbitraryStringKeysWithTypedValuesAtRuntime() throws Exception {
        String program = """
                define module app
                  pub fnc main(): void {
                    val bag = Map.of<string, int>();
                    bag["stop"] = 1;
                    bag["done"] = 2;
                    const key = "do";
                    bag[key] = 3;
                    stdio.println(bag["stop"] + bag["done"] + bag[key]);
                    return;
                  }
                end
                """;

        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(program)));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "string-key-map.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();

        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }

        assertTrue(output.toString(StandardCharsets.UTF_8).contains("6"));
    }

    @Test
    void stringKeyMapRejectsWrongValueAndNonStringIndexTypes() {
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc bad(): void {
                    val bag = Map.of<string, int>();
                    bag["answer"] = "forty-two";
                    return;
                  }
                end
                """)));

        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc bad(): void {
                    val bag = Map.of<string, int>();
                    bag[1] = 42;
                    return;
                  }
                end
                """)));

        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define module app
                  fnc bad(): void {
                    let DynamicStruct<void> bag = new DynamicStruct<void>();
                    return;
                  }
                end
                """)));
    }
}
