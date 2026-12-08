package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.ReturnCleanupChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ScalarValueSwitchReturnTest {
    private static void check(String source) {
        var typed = TypeChecker.check(Parser.parse(source));
        OwnershipChecker.check(typed);
        ReturnCleanupChecker.check(typed);
    }

    private static String run(String source) throws Exception {
        check(source);
        var out = new ByteArrayOutputStream();
        var guest = Source.newBuilder(OresLanguage.ID, source, "scalar-switch-return.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(out).build()) {
            context.eval(guest);
        }
        return out.toString(StandardCharsets.UTF_8).trim().replace("\r", "");
    }

    @Test
    void valueReturnJoinsAndProceduralReturnExitsCallable() throws Exception {
        assertEquals("42\n43\n7\n8\n42", run("""
                fnc value(int n): int {
                    val int result = switch n over
                        case 1 -> { return 7; }
                        default -> 8
                    end;
                    return result + 35;
                }
                fnc procedural(int n): int {
                    do switch n over
                        case 1: return 7;
                        default: return 8;
                    end
                }
                fnc nested(): int {
                    do match 1 over
                        on _ -> {
                            val int result = switch<int> 1 over {
                                case 1 -> { return 7; }
                                default -> 0
                            };
                            return result + 35;
                        }
                    end
                }
                pub fnc main(): void {
                    stdio.println(value(1));
                    stdio.println(value(2));
                    stdio.println(procedural(1));
                    stdio.println(procedural(2));
                    stdio.println(nested());
                    return;
                }
                """));
    }

    @Test
    void selectedArmAndSubjectExecuteOnce() throws Exception {
        assertEquals("subject:selected:42", run("""
                fnc subject(): int {
                    stdio.stdout.write("subject:");
                    return -1;
                }
                fnc selected(): int {
                    stdio.stdout.write("selected:");
                    return 7;
                }
                fnc unselected(): int {
                    stdio.stdout.write("WRONG:");
                    return 0;
                }
                pub fnc main(): void {
                    val int n = switch subject() over
                        case -1 -> selected()
                        case 2 -> unselected()
                        default -> unselected()
                    end;
                    stdio.stdout.write(n + 35);
                    return;
                }
                """));
    }

    @Test
    void strictSourceRetainsLexicalArmJoin() {
        var program = Parser.parseStrictAtto("""
                fnc value(int n): int {
                    const int result = switch<int> n over
                        case 1 -> { return 7; }
                        default -> 8
                    end;
                    return result + 35;
                }
                """);
        var callable = (Ast.FunctionDecl) program.modules().getFirst().declarations().getFirst();
        var binding = (Ast.BindingStmt) callable.body().getFirst();
        assertInstanceOf(Ast.MatchExpr.class, binding.initializer());
    }

    @Test
    void rejectMissingDefaultDuplicateLabelsAndUnsupportedCaseDomains() {
        for (String arms : new String[] {
                "case 1 -> 7",
                "case 1 -> 7 case 1 -> 8 default -> 0",
                "case 0 -> 7 case -0 -> 8 default -> 0",
                "default -> 7 case 1 -> 8",
                "case 1 + 1 -> 7 default -> 0",
                "case 1, 2 -> 7 default -> 0",
                "case true -> 7 default -> 0",
                "case 1 -> {} default -> 0",
                "case 1 -> { return; } default -> 0",
                "case 1 -> 7 on _ -> 0"
        }) {
            String source = "fnc f(int n): int { return switch n over " + arms + " end; }";
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), arms);
        }
    }

    @Test
    void rejectWrongArmOrDeclaredResultTypes() {
        for (String expression : new String[] {
                "switch n over case 1 -> true default -> 0 end",
                "switch<int> n over case 1 -> true default -> false end",
                "switch<int> n over case 1 : bool -> 7 default -> 0 end"
        }) {
            String source = "fnc f(int n): int { return " + expression + "; }";
            assertThrows(IllegalArgumentException.class, () -> check(source), expression);
        }
    }
}
