package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Source parser admission only: Java has no checked continuous graph or
 * standalone graceful-stop runtime yet. A bang alias must never become
 * scalar fallback, force-stop, or a silently accepted actor operation. */
final class PipelineStopBangAdmissionTest {

    private static IllegalArgumentException rejected(String body) {
        return assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("pub fnc main(): int { " + body + " return 0; }"));
    }

    @Test void forwardAndReverseBangFormsRetainOriginalFailClosedBoundary() {
        for (String source : new String[] {
                "return 42 pipe 41;",
                "return 42 pipe! 41;",
                "return 42 rpipe 41;",
                "return 42 rpipe! 41;",
                "return 42 rpipe! /* boundary */41;",
                "return 42 pipe! spawn Worker();",
                "return 42 pipe! 41 rpipe! 8;",
        }) {
            IllegalArgumentException failure = rejected(source);
            assertTrue(failure.getMessage().contains("E_PIPE_BACKEND_UNSUPPORTED"),
                    () -> source + ": " + failure.getMessage());
        }
    }

    @Test void malformedBangSuffixCannotBeTreatedAsASeparateKeyword() {
        for (String source : new String[] {
                "return 42 pipe!suffix 41;",
                "return 42 rpipe!suffix 41;",
                "return 42 pipe!41;",
                "return 42 rpipe!spawn Worker();",
                "return twice <| 21 rpipe!suffix;",
                "return 42 pipe!! 41;",
                "return 42 rpipe!/* boundary */41;",
        }) {
            IllegalArgumentException failure = rejected(source);
            assertTrue(failure.getMessage().contains("E_BANG_KEYWORD_WHITESPACE"),
                    () -> source + ": " + failure.getMessage());
        }
    }

    @Test void gracefulStopAndStopBangRemainEquallyUnsupported() {
        for (String source : new String[] { "stop worker;", "stop! worker;" }) {
            IllegalArgumentException failure = rejected(source);
            assertTrue(failure.getMessage().contains("E_STOP_BACKEND_UNSUPPORTED"),
                    () -> source + ": " + failure.getMessage());
        }
        for (String source : new String[] { "stop!worker;", "stop!self;", "stop!! worker;", "stop!/* boundary */self;" }) {
            IllegalArgumentException failure = rejected(source);
            assertTrue(failure.getMessage().contains("E_BANG_KEYWORD_WHITESPACE"),
                    () -> source + ": " + failure.getMessage());
        }
    }

    @Test void ordinaryStringsAndCommentsDoNotCreateBangOperations() {
        assertDoesNotThrow(() -> Parser.parse("""
            pub fnc main(): int {
                // stop! pipe! rpipe! are not executable here.
                val ignored = "pipe! rpipe! stop!";
                val pipe = 42;
                val rpipe = pipe;
                return 0;
            }
            """));
    }

    @Test void functionalPipelineCannotHideActorOperator() {
        for (String body : new String[] {
                "return 42 |> twice pipe! 41;",
                "return twice <| 42 rpipe! 41;",
                "return (42 pipe! 41);",
                "return (42 rpipe! 41);"
        }) {
            var failure = rejected(body);
            assertTrue(failure.getMessage().contains("E_PIPE_BACKEND_UNSUPPORTED"),
                    () -> body + ": " + failure.getMessage());
        }
    }

    @Test void stopSelfAndUnderscoreSuffixKeepDistinctAdmissionDiagnostics() {
        for (String body : new String[] { "stop self;", "stop! self;", "stop! /* boundary */self;" }) {
            var failure = rejected(body);
            assertTrue(failure.getMessage().contains("E_STOP_BACKEND_UNSUPPORTED"),
                    () -> body + ": " + failure.getMessage());
        }
        for (String body : new String[] { "stop!_worker;", "stop!41;", "return 42 pipe!_worker;",
                "return 42 rpipe!_worker;" }) {
            var failure = rejected(body);
            String expected = "E_BANG_KEYWORD_WHITESPACE";
            assertTrue(failure.getMessage().contains(expected),
                    () -> body + ": " + failure.getMessage());
        }
    }
}
