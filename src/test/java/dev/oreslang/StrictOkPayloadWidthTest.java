package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.*;

final class StrictOkPayloadWidthTest {
    static void check(String body) {
        var program = Parser.parse("pub fnc main(): int { " + body + " }");
        var typed = TypeChecker.checkTypesWithDiagnostics(program, true);
        OwnershipChecker.check(typed.program(), typed.shortInferredAliases());
        ReturnCleanupChecker.check(typed.program());
    }

    static void reject(String body, String diagnostic) {
        try {
            check(body);
        } catch (IllegalArgumentException e) {
            if (e.getMessage().contains(diagnostic)) return;
            throw e;
        }
        throw new AssertionError("unexpected acceptance of " + body);
    }

    @org.junit.jupiter.api.Test
    void preserveExactIntOnlyForProvenOkBindings() {
        for (String kind : new String[]{"val", "const"}) {
            for (String prefix : new String[]{"", "trap "}) {
                for (String value : new String[]{"42", "-7", "40 + 2", "Integer.div_trunc(84, 2)", "-9223372036854775808"}) {
                    String bind = kind + " r = " + prefix + "Ok(" + value + "); ";
                    check(bind + "return r.unwrap();");
                    check(bind + "return r.is_ok() ? r.unwrap() : 1;");
                }
            }
        }
        String width = "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH";
        reject("let r = trap Ok(42); return r.unwrap();", width);
        reject("val a = Ok(42); val r = a; return r.unwrap();", width);
        reject("val r = trap Ok(42.5); return r.unwrap();", "FLOAT but expected INT");
        reject("val r = trap Ok(true); return r.unwrap();", "BOOL but expected INT");
        reject("val r = trap Ok(Ok(42)); return r.unwrap();", "but expected INT");
        reject("val r = trap Ok(42); set r <- Ok(7); return r.unwrap();", "E_IMMUTABLE_REBIND");
        reject("val r = trap Ok(42); val x = r.unwrap(); return r.unwrap();", "E_MOVED");
    }

    static void checkMatch(String source) {
        var typed = TypeChecker.checkTypesWithDiagnostics(Parser.parse(source), true);
        OwnershipChecker.check(typed.program(), typed.shortInferredAliases());
        ReturnCleanupChecker.check(typed.program());
    }

    static void rejectMatch(String source) {
        try {
            checkMatch(source);
        } catch (IllegalArgumentException e) {
            if (e.getMessage().startsWith("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH")) return;
            throw e;
        }
        throw new AssertionError(source);
    }

    /** Refused for a known different width, which has its own message. */
    static void refuseMatch(String source) {
        var refusal = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> checkMatch(source));
        if (!refusal.getMessage().startsWith("ATTO_STRICT_")) throw refusal;
    }

    @org.junit.jupiter.api.Test
    void directTrappedMatchIntPayload() {
        for (String op : new String[]{"trap", "trap!"}) {
            for (String init : new String[]{"Option<int> item = Some(n)", "Option<int> item = None",
                    "Result<int,int> item = Ok(n)", "Result<int,int> item = Err(n)"}) {
                String source = "pub fnc main(int n):int { val " + init + "; return " + op
                        + " item.unwrap() |> match<int> over on Ok(x):int -> x, on Err():int -> 7 end; }";
                checkMatch(source);
                rejectMatch(source.replace("val ", "let "));
                // n is declared int, so returning it proves the match's width.
                String outer = "pub fnc main(int n, int m):int { val " + init + "; return " + op
                        + " item.unwrap() |> match<int> over on Ok(x):int -> m, on Err():int -> 7 end; }";
                checkMatch(outer);
                refuseMatch(outer.replace("int m", "i32 m"));
                refuseMatch(outer.replace("int m", "u64 m"));
                checkMatch(outer.replace("int m", "i64 m"));
                if (init.contains("Some(") || init.contains("Ok(")) {
                    rejectMatch(source.replace("int n", "i32 n"));
                    rejectMatch(source.replace("int n", "u64 n"));
                    checkMatch(source.replace("int n", "i64 n"));
                    rejectMatch(source.replace("int n", "i32 n").replace("Option<int>", "Option<i32>")
                            .replace("Result<int,int>", "Result<i32,int>"));
                }
            }
        }
    }

    @org.junit.jupiter.api.Test
    void conditionalPayloads() {
        for (String op : new String[]{"trap", "trap!"}) {
            for (boolean option : new boolean[]{true, false}) {
                String type = option ? "Option<int>" : "Result<int,int>";
                String success = option ? "Some(Integer.div_trunc(42, n))" : "Ok(Integer.div_trunc(42, n))";
                String failure = option ? "None" : "Err(7)";
                String prefix = "pub fnc main(int n):int { val " + type + " item = ";
                String tail = "; return " + op
                        + " item.unwrap() |> match<int> over on Ok(x):int -> x, on Err():int -> 7 end; }";
                for (String left : new String[]{success, failure}) {
                    for (String right : new String[]{success, failure}) {
                        checkMatch(prefix + "n eq 0 ? " + left + " : " + right + tail);
                    }
                }
                String nested = "n eq 0 ? " + failure + " : " + success;
                checkMatch(prefix + "true ? (" + nested + ") : " + success + tail);
                for (String width : new String[]{"i32", "u64"}) {
                    String head = prefix.replace("int n", "int n, " + width + " other");
                    String mixed = option ? "Some(other)" : "Ok(other)";
                    rejectMatch(head + "true ? " + success + " : " + mixed + tail);
                    rejectMatch(head + "false ? " + mixed + " : " + success + tail);
                    rejectMatch(head + "n eq 0 ? " + failure + " : (true ? " + success + " : " + mixed + ")" + tail);
                }
            }
        }
    }
}
