package dev.oreslang;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import dev.oreslang.parser.Token;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class TypedExceptionalEffectAdmissionTest {
    @Test
    void exceptionalEffectNamesHaveDedicatedTokens() {
        List<Token.Type> tokens = new Lexer("throw raise panic recover").scan().stream()
                .map(Token::type).toList();
        assertEquals(List.of(Token.Type.THROW, Token.Type.RAISE,
                Token.Type.PANIC, Token.Type.RECOVER, Token.Type.EOF), tokens);
    }

    @Test
    void illTypedEffectOperandsRejectBeforeSourceExecution() {
        // Effects are executable (defer-recover-unwind-v1); a non-Error
        // throw/raise/panic operand or a non-handler recover is still rejected
        // by the checker before any guest code runs.
        for (String effect : List.of("throw", "raise", "panic", "recover")) {
            String source = "pub fnc main(): int { " + effect + " 1; return 0; }";
            assertDoesNotThrow(() -> Parser.parse(source), effect);
            IllegalArgumentException failure = assertThrows(
                    IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)), effect);
            assertTrue(failure.getMessage().contains("requires an Error value")
                    || failure.getMessage().contains("|err, cursor|"), failure::getMessage);
        }
    }

    @Test
    void reservedKeywordsCannotMasqueradeAsOrdinaryIdentifiers() {
        for (String effect : List.of("throw", "raise", "panic", "recover")) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse("pub fnc " + effect + "(): int { return 1; }"),
                    effect);
        }
    }

    @Test
    void UnrelatedFunctionNamesRemainValid() {
        assertDoesNotThrow(() -> Parser.parse("""
                fnc throwable(): int { return 42; }
                fnc recovery(): int { return throwable(); }
                """));
    }
    @Test
    void injectedErrorRootAndLocalDescendantsAreAdmitted() {
        for (String effect : List.of("throw!", "raise!", "panic!")) {
            // A typed parameter isolates nominal admission from constructor-field validation.
            String root = "fnc fail(rebind Error payload): void { " + effect + " payload; }";
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(root)), root);
            String child = """
                    define class ChildError extends Error as end
                    define class LeafError extends ChildError as end
                    fnc fail(rebind LeafError payload): void { %s payload; }
                    """.formatted(effect);
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(child)), child);
        }
    }

    @Test
    void userErrorSpellingCannotAuthorizeExceptionalPayloads() {
        String fake = """
                define class Error as end
                define class ChildError extends Error as end
                """;
        for (String effect : List.of("throw!", "raise!", "panic!")) {
            for (String payload : List.of("Error", "ChildError")) {
                String source = fake + "fnc fail(" + payload + " payload): void { " + effect + " payload; }";
                var error = assertThrows(IllegalArgumentException.class,
                        () -> TypeChecker.check(Parser.parse(source)), source);
                assertTrue(error.getMessage().contains("requires an Error value"), error::getMessage);
            }
        }
        // This patch is an exceptional-operation gate, not a reserved-name ban.
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(fake
                + "fnc identity(rebind Error value): Error { return value; }")));
    }

    @Test
    void nonErrorShapeAndGenericPayloadCannotAcquireExceptionalAuthority() {
        String shape = """
                define class Lookalike as
                    pub let string message;
                end
                fnc fail(Lookalike payload): void { throw! payload; }
                """;
        var error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(shape)));
        assertTrue(error.getMessage().contains("requires an Error value"), error::getMessage);
        String generic = """
                define class GenericError<T> extends Error as end
                fnc fail(GenericError<int> payload): void { throw! payload; }
                """;
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(generic)));
    }

    @Test
    void sourceCannotSpellInternalPreludeMarker() {
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("@$Prelude define class Error as end"));
    }

}
