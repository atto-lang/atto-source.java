package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class ConditionalDelimiterAuditTest {
    @Test
    void bracesEndAnIfOnTheirOwn() {
        assertEquals("123", run("""
                pub fnc main(): void {
                  if true { stdio.stdout.write(1); }
                  if false { stdio.stdout.write(9);
                  } elif true { stdio.stdout.write(2); }
                  if false { stdio.stdout.write(9);
                  } elif false { stdio.stdout.write(9);
                  } else { stdio.stdout.write(3); }
                  return;
                }
                """));
    }

    @Test
    void nestedConditionalsDoNotConsumeFunctionLoopOrLambdaBraces() {
        assertEquals("12", run("""
                fnc answer(): int {
                  if true {
                    if true { return 1; } else { return 9; }
                  } else { return 9; }
                }
                pub fnc main(): void {
                  const callback = || -> {
                    if true { return 2; } else { return 9; }
                  };
                  while true {
                    if true { stdio.stdout.write(answer()); break; }
                  }
                  stdio.stdout.write(callback());
                  return;
                }
                """));
    }

    @Test
    void keywordAndBracedFormsHaveTheSameBindingSemantics() {
        assertEquals("42", run("""
                pub fnc main(): void {
                  if 4 as let value when value > 0 then
                    stdio.stdout.write(value);
                  fi
                  if 2 as let value when value > 0 {
                    stdio.stdout.write(value);
                  }
                  return;
                }
                """));
    }

    @Test
    void anOldFiAfterABraceIsOnlyDiagnosed() {
        var old = Parser.parseWithWarnings("fnc f():void{if true {return;} fi}");
        assertEquals(1, old.warnings().size());
        assertTrue(old.warnings().getFirst().message().contains("redundant 'fi'"));
        var canonical = Parser.parseWithWarnings("fnc f():void{if true {return;} }");
        assertTrue(canonical.warnings().isEmpty());
    }

    @Test
    void aBracedBranchMustCloseWithABrace() {
        for (String source : new String[] {
                "fnc f():void{if true {return; fi}",
                "fnc f():void{if true {return;} else {return; fi}",
                "fnc f():void{if true {return; elif false {return;} }",
                "fnc f():void{do if true {return;} }",
        }) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source);
        }
    }

    @Test
    void aFiAfterABraceBelongsToTheEnclosingKeywordIf() {
        assertEquals("1234", run("""
                pub fnc main(): void {
                  if true do if true { stdio.stdout.write(1); } fi
                  if true do
                    if false { stdio.stdout.write(9); }
                  elif true do
                    stdio.stdout.write(9);
                  fi
                  if false do
                    if true { stdio.stdout.write(9); }
                  elif true do
                    if true { stdio.stdout.write(2); }
                  else
                    stdio.stdout.write(9);
                  fi
                  if true do
                    while true { if true { break; } }
                    if false { stdio.stdout.write(9); } else { stdio.stdout.write(3); }
                  fi
                  do if false then
                    if true { stdio.stdout.write(9); }
                  else
                    stdio.stdout.write(4);
                  fi
                  return;
                }
                """));
    }

    @Test
    void elseMayRepeatDo() {
        assertEquals("12", run("""
                pub fnc main(): void {
                  if false do stdio.stdout.write(9); else do stdio.stdout.write(1); fi
                  if false do
                    stdio.stdout.write(9);
                  else do if true then
                    stdio.stdout.write(2);
                  fi
                  fi
                  return;
                }
                """));
    }

    @Test
    void aValueIfMayBindAndDiscardBeforeItsValue() {
        assertEquals("23 4 0 300 42", run("""
                fnc pick(int x): int {
                  const int y = if x > 10 then
                    const int twice = x * 2;
                    twice + 1;
                  elif x > 0 then
                    x
                  else
                    0
                  fi;
                  return y;
                }
                pub fnc main(): void {
                  const int last = if true then 200; 300; else 500, 400 fi;
                  const int held = if last > 0 then val Array<int> own = Array.of(last, 42); own[1]; else 0 fi;
                  stdio.stdout.write(to_string(pick(11)) + " " + to_string(pick(4)) + " "
                      + to_string(pick(0)) + " " + to_string(last) + " " + to_string(held));
                  return;
                }
                """));
    }

    private static String run(String source) {
        var parsed = Parser.parseWithWarnings(source);
        assertTrue(parsed.warnings().isEmpty(), parsed.warnings().toString());
        OwnershipChecker.check(TypeChecker.check(parsed.program()));
        var output = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).out(output).allowAllAccess(false).build()) {
            context.eval(OresLanguage.ID, source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
