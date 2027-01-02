package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.util.stream.Stream;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code take! a.b} takes one field out of a local object. The other fields can still be
 * used, and the object is whole again once the field gets a new value. Every other use of
 * the object or of the taken field is refused, on every path that may have taken it.
 */
final class TakenFieldTest {
    private static final String CLASSES = """
            define class Box as
              pub let int n;
              constructor(int n) { self.n = n; }
              pub get(): int { return self.n; }
            end
            define class Inner as
              pub let Option<Box> item;
              pub let mut Box other;
              pub let int count;
              constructor(int n) { self.item = Some(new Box(n)); self.other = new Box(n + 1); self.count = 1; }
              pub sum(): int { return self.count; }
            end
            define class Outer as
              pub val Inner inner;
              pub let Box side;
              pub let int count;
              constructor(int n) { self.inner = new Inner(n); self.side = new Box(n + 2); self.count = 7; }
            end
            fnc keep(rebind Box b): int { return b.n; }
            fnc look(Box b): int { return b.n; }
            fnc whole(rebind Inner i): int { return i.count; }
            fnc size(Inner i): int { return i.count; }
            fnc open(rebind Option<Box> b): int { return match take! b over on Some(x) -> x.n, on None -> 0 end; }
            fnc flag(): bool { return true; }
            """;

    /** {@code expected} is the result, or a part of the message. */
    private record Case(String name, String expected, String declarations, String main) {
        private String program() {
            return CLASSES + declarations + "\npub fnc main(): int {\n" + main + "\n}\n";
        }

        @Override public String toString() { return name; }
    }

    private static Stream<Case> allowed() {
        return Stream.of(
            new Case("take class field", "6", "", "val inner = new Inner(4);\nval b = take! inner.other; return keep(take! b) + inner.count;"),
            new Case("pass taken", "6", "", "val inner = new Inner(4);\nval int a = keep(take! inner.other); return a + inner.count;"),
            new Case("other borrowed", "14", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + look(inner.other) + inner.other.n;"),
            new Case("other method", "9", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + inner.other.get();"),
            new Case("other arrow", "9", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); let o <- inner.other; return a + o.n;"),
            new Case("take both", "9", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + keep(take! inner.other);"),
            new Case("match other", "9", "", "val inner = new Inner(4);\nval int a = keep(take! inner.other); return a + (match inner.item over on Some(x) -> x.n, on None -> 0 end);"),
            new Case("refill then whole", "5", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); set inner.item <- None; return a + whole(take! inner);"),
            new Case("refill both", "10", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); val int b = keep(take! inner.other); set inner.item <- None; set inner.other <- new Box(2); return a + b + size(inner);"),
            new Case("set scalar after", "9", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); set inner.count <- 5; return a + inner.count;"),
            new Case("change other", "13", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); set inner.other.n <- 9; return a + inner.other.n;"),
            new Case("replace other", "12", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); set inner.other <- new Box(8); return a + inner.other.n;"),
            new Case("branch", "9", "", "val inner = new Inner(4);\nlet int a = 0; if flag() { set a <- open(take! inner.item); } return a + inner.other.n;"),
            new Case("branches differ", "5", "", "val inner = new Inner(4);\nlet int a = 0; if flag() { set a <- open(take! inner.item); } else { set a <- keep(take! inner.other); } return a + inner.count;"),
            new Case("loop refill", "6", "", "val inner = new Inner(4);\nlet int a = 0; for (let int i = 0; i < 3; set i <- i + 1) { set a <- a + open(take! inner.item); set inner.item <- Some(new Box(i)); } return a + size(inner);"),
            new Case("loop break", "9", "", "val inner = new Inner(4);\nlet int a = 0; while true { set a <- open(take! inner.item); break; } return a + inner.other.n;"),
            new Case("try other", "9", "", "val inner = new Inner(4);\nlet int a = 0; try { set a <- open(take! inner.item); } catch (e) { set a <- inner.other.n; } return a + inner.other.n;"),
            new Case("finally other", "9", "", "val inner = new Inner(4);\nlet int a = 0; try { set a <- open(take! inner.item); } finally { set a <- a + inner.other.n; } return a;"),
            new Case("param", "4", "fnc f(rebind Inner i): int { val int a = open(take! i.item); return a + i.count; }", "return f(new Inner(3));"),
            new Case("deep other", "11", "", "val outer = new Outer(1); val int a = open(take! outer.inner.item); return a + outer.side.n + outer.count;"),
            new Case("rebind whole", "5", "", "let inner = new Inner(4); val int a = open(take! inner.item); set inner <- new Inner(5); return a + size(inner);"),
            new Case("match arm uses other", "10", "", "val inner = new Inner(4);\nreturn match take! inner.item over on Some(x) -> x.n + inner.count + inner.other.n, on None -> 0 end;"),
            new Case("loop over outside", "14", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); let int t = 0; for (let int i = 0; i < 2; set i <- i + 1) { set t <- t + inner.other.n; } return a + t;"),
            new Case("take val field", "8", "", "val outer = new Outer(1); val i = take! outer.inner; return i.count + outer.count;"),
            new Case("defer reads other", "5", "", "val inner = new Inner(4);\ndefer stdio.println(to_string(inner.count)); val int a = keep(take! inner.other); return a;"),
            new Case("nested loops break", "6", "", "val inner = new Inner(4);\nlet int a = 0; while flag() { while flag() { set a <- keep(take! inner.other); break; } break; } return a + inner.count;"));
    }

    private static Stream<Case> refused() {
        return Stream.of(
            new Case("take val field twice", "E_MOVED: use of moved value 'outer.inner'", "", "val outer = new Outer(1); val i = take! outer.inner; val j = take! outer.inner; return i.count + j.count;"),
            new Case("set val field again", "cannot reassign fixed class field", "", "val outer = new Outer(1); val i = take! outer.inner; set outer.inner <- new Inner(3); return i.count;"),
            new Case("take twice", "E_MOVED: use of moved value 'inner.item'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + open(take! inner.item);"),
            new Case("read taken", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nval int a = keep(take! inner.other); return a + inner.other.n;"),
            new Case("borrow taken", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nval int a = keep(take! inner.other); return a + look(inner.other);"),
            new Case("match taken", "E_MOVED: use of moved value 'inner.item'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + (match inner.item over on Some(x) -> x.n, on None -> 0 end);"),
            new Case("change inside taken", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nval int a = keep(take! inner.other); set inner.other.n <- 3; return a;"),
            new Case("whole borrow", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + size(inner);"),
            new Case("whole take", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + whole(take! inner);"),
            new Case("whole method", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); return a + inner.sum();"),
            new Case("whole arrow", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); let o <- inner; return a + o.count;"),
            new Case("whole bind", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); val o = take! inner; return a + o.count;"),
            new Case("lambda after", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); val f = || -> inner.item.is_none() ? 1 : 2; return a + f();"),
            new Case("lambda whole", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval int a = open(take! inner.item); val f = || -> size(inner); return a + f();"),
            new Case("loop", "E_MOVED: cannot move outer value 'inner'", "", "val inner = new Inner(4);\nlet int a = 0; for (let int i = 0; i < 2; set i <- i + 1) { set a <- a + open(take! inner.item); } return a;"),
            new Case("loop second field", "E_MOVED: cannot move outer value 'inner'", "", "val inner = new Inner(4);\nlet int a = open(take! inner.item); for (let int i = 0; i < 2; set i <- i + 1) { set a <- a + keep(take! inner.other); } return a;"),
            new Case("loop swap", "E_MOVED: cannot move outer value 'inner'", "", "val inner = new Inner(4);\nlet int a = open(take! inner.item); for (let int i = 0; i < 2; set i <- i + 1) { set inner.item <- None; set a <- a + keep(take! inner.other); } return a;"),
            new Case("loop whole after refill", "E_MOVED: cannot move outer value 'inner'", "", "val inner = new Inner(4);\nlet int a = open(take! inner.item); for (let int i = 0; i < 2; set i <- i + 1) { set a <- a + inner.other.n; set inner.item <- None; set a <- a + whole(take! inner); } return a;"),
            new Case("loop continue", "E_MOVED: cannot move outer value 'inner'", "", "val inner = new Inner(4);\nlet int a = 0; for (let int i = 0; i < 2; set i <- i + 1) { set a <- a + open(take! inner.item); if flag() { continue; } set inner.item <- None; } return a;"),
            new Case("after break", "E_MOVED: use of moved value 'inner.item'", "", "val inner = new Inner(4);\nlet int a = 0; while true { set a <- open(take! inner.item); break; } return a + open(take! inner.item);"),
            new Case("after loop refill unrun", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nlet int a = open(take! inner.item); for (let int i = 0; i < 0; set i <- i + 1) { set inner.item <- None; } return a + size(inner);"),
            new Case("after branch", "E_MOVED: use of moved value 'inner.item'", "", "val inner = new Inner(4);\nlet int a = 0; if flag() { set a <- open(take! inner.item); } return a + open(take! inner.item);"),
            new Case("after branches differ", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nlet int a = 0; if flag() { set a <- open(take! inner.item); } else { set a <- keep(take! inner.other); } return a + inner.other.n;"),
            new Case("refill one branch", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nlet int a = open(take! inner.item); if flag() { set inner.item <- None; } return a + size(inner);"),
            new Case("catch", "E_MOVED: use of moved value 'inner.item'", "", "val inner = new Inner(4);\nlet int a = 0; try { set a <- open(take! inner.item); } catch (e) { set a <- open(take! inner.item); } return a;"),
            new Case("finally", "E_MOVED: use of moved value 'inner.item'", "", "val inner = new Inner(4);\nlet int a = 0; try { set a <- open(take! inner.item); } finally { set a <- a + open(take! inner.item); } return a;"),
            new Case("finally leaves", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nlet int a = 0; try { if flag() { return keep(take! inner.other); } } finally { set a <- a + inner.other.n; } return a;"),
            new Case("take while lent", "E_BORROW", "", "val inner = new Inner(4);\nval o = borrow! inner.other; val int a = open(take! inner.item); return a + o.n;"),
            new Case("take while same lent", "E_BORROW", "", "val inner = new Inner(4);\nval o = borrow! inner.other; val int a = keep(take! inner.other); return a + o.n;"),
            new Case("take in args", "E_BORROW", "fnc two(Box a, rebind Box b): int { return a.n + b.n; }", "val inner = new Inner(4);\nreturn two(inner.other, take! inner.other);"),
            new Case("take in args rev", "E_MOVED: use of moved value 'inner.other'", "fnc two(rebind Box a, Box b): int { return a.n + b.n; }", "val inner = new Inner(4);\nreturn two(take! inner.other, inner.other);"),
            new Case("take in match", "E_BORROW", "", "val inner = new Inner(4);\nreturn match inner.item over on Some(x) -> x.n + open(take! inner.item), on None -> 0 end;"),
            new Case("lent param", "E_MOVE_UNPROVEN", "fnc f(Inner i): int { return open(take! i.item); }", "return f(new Inner(3));"),
            new Case("mut param", "E_MOVE_UNPROVEN", "fnc f(mut Inner i): int { return open(take! i.item); }", "val i = new Inner(3); return f(borrow! i);"),
            new Case("deep inner used", "E_MOVED: use of moved value 'outer.inner'", "", "val outer = new Outer(1); val int a = open(take! outer.inner.item); return a + outer.inner.count;"),
            new Case("deep take sibling", "E_MOVED: use of moved value 'outer.inner'", "", "val outer = new Outer(1); val int a = open(take! outer.inner.item); return a + keep(take! outer.inner.other);"),
            new Case("capture", "E_MOVE_UNPROVEN", "", "val inner = new Inner(4);\nval f = || -> open(take! inner.item); return f() + f();"),
            new Case("self", "E_MOVE_UNPROVEN", "define class T as\n pub let Box b;\n constructor(int n) { self.b = new Box(n); }\n pub go(): int { return keep(take! self.b); }\nend", "val i = new T(3); return i.go();"),
            new Case("shared array", "E_MOVE_UNPROVEN", "", "val inner = new Inner(4);\nval xs = [new Box(1)]; return keep(take! xs[0]);"),
            new Case("let binding second name", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nval b = take! inner.other; val c = take! inner.other; return b.n + c.n;"),
            new Case("lambda before", "E_MOVED: use of moved value 'inner'", "", "val inner = new Inner(4);\nval f = || -> inner.other.n; val int a = keep(take! inner.other); return a + f();"),
            new Case("ternary", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nval int a = flag() ? keep(take! inner.other) : 0; return a + inner.other.n;"),
            new Case("and", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nval bool a = flag() && keep(take! inner.other) > 0; return inner.other.n;"),
            new Case("inner loop", "E_MOVED: cannot move outer value 'inner'", "", "val inner = new Inner(4);\nlet int a = 0; while flag() { while flag() { set a <- keep(take! inner.other); break; } } return a;"),
            new Case("outer break", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nlet int a = 0; while flag() { while flag() { set a <- keep(take! inner.other); break; } break; } return a + inner.other.n;"),
            new Case("guard", "E_MOVED: use of moved value 'inner.other'", "", "val inner = new Inner(4);\nreturn match Some(3) over on Some(x) when keep(take! inner.other) > 9 -> x, on Some(y) -> inner.other.n, on None -> 0 end;"));
    }

    @ParameterizedTest
    @MethodSource("allowed")
    void theOtherFieldsStay(Case test) {
        OresCompiler.parseAndTypeCheck(test.program());
        try (Context context = Context.create(OresLanguage.ID)) {
            assertEquals(Integer.parseInt(test.expected()), context.eval(OresLanguage.ID, test.program()).asInt());
        }
    }

    @ParameterizedTest
    @MethodSource("refused")
    void nothingUsesATakenField(Case test) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(test.program())).getMessage();
        assertTrue(message.contains(test.expected()), message);
    }
}
