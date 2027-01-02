#!/bin/sh
# From repository root with a JDK supporting the project's Java 22 sources.
set -eu
case "${1-}" in
    '') ;;
    --native) command -v native-image >/dev/null ;;
    *) echo "usage: $0 [--native]" >&2; exit 2 ;;
esac
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/Build.java" <<'JAVA'
import dev.oreslang.parser.ByvalPairSource;
import dev.oreslang.parser.Parser;
import java.nio.file.*;
public class Build {
    public static void main(String[] args) throws Exception {
        // Ordinary callable parsing must keep contextual names and fail closed
        // when there is no emitter that can honor a requested direct boundary.
        Parser.parse("fnc ordinary(int byval): int { return byval; }");
        for (String prefix : new String[]{"byval", "rebind byval", "byval borrow!"}) {
            try {
                Parser.parse("fnc ordinary(" + prefix + " Point p): int { return 0; }");
                throw new AssertionError("silently lost direct boundary");
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains("E_BYVAL_LAYOUT")) throw e;
            }
        }
        String s = Files.readString(Path.of(args[0]));
        s += """
                fnc square(u64 n): u64 { return n * n; }
                fnc add(u64 a, u64 b): u64 { return a + b; }
                fnc distance_squared(byval Point p): u64 {
                    return p.x.n * p.x.n + p.y.n * p.y.n;
                }
                fnc relay(u64 flag, Point p, byval Point q): u64 {
                    return pick(flag, p, borrow! q) + square(p.x.n);
                }
                fnc pick(u64 flag, rebind byval Point p, Point q): u64 {
                    if flag eq 1 do set p <- q; fi
                    return add(p.x.n, p.y.n);
                }
                fnc reverse(u64 flag, rebind byval Point p, Point q): u64 {
                    if flag eq 1 do set p <- q; fi
                    return pick(flag, borrow! q, p) + add(q.x.n, p.y.n) + q.y.n + read_x(q);
                }
                fnc alias_read(byval Point p): u64 {
                    return pick(1, p, p) + p.y.n;
                }
                fnc choose_x(u64 flag, rebind byval Point p, byval Point next): u64 {
                    if flag eq 1 do
                        set p <- next;
                    fi
                    return read_x(p);
                }
                fnc choose_y(u64 a, u64 b, rebind Point p, Point q): u64 {
                    if a eq b do set p <- borrow! q; fi
                    return p.y.n;
                }
                fnc replace_sum(rebind byval Point p, Point q): u64 {
                    set p <- q;
                    return sum(p);
                }
                """;
        String code = ByvalPairSource.compile(s);
        String flat = s.substring(s.indexOf("define struct Point"))
                .replace("Cell ", "u64 ").replace(".n", "");
        if (!code.equals(ByvalPairSource.compile(flat)))
            throw new AssertionError("different lowered code for flat pair");
        String deep = s.replace("define struct Cell as", """
                define struct L1 as u64 a; end
                define struct L2 as L1 b; end
                define struct L3 as L2 c; end
                define struct Cell as""").replace("u64 n;", "L3 n;").replace(".n", ".n.c.b.a");
        if (!code.equals(ByvalPairSource.compile(deep)))
            throw new AssertionError("different lowered code at depth four");
        for (String variant : new String[]{s.replace("byval Point", "Point"),
                s.replace("byval Point", "byval borrow! Point"),
                s.replace("): u64", ") -> u64"), s.replace("read_y(p)", "read_y(borrow! p)"),
                s.replace("read_y(p)", "read_y(copy! p)").replace("pick(1, p, p)", "pick(1, copy! p, copy! p)")}) {
            if (variant.equals(s) || !code.equals(ByvalPairSource.compile(variant)))
                throw new AssertionError("loan equivalence");
        }
        for (String bad : new String[]{
                s + "fnc loop(byval Point p): u64 { return loop(p); }",
                s + "fnc first(u64 n): u64 { return second(n); } fnc second(u64 n): u64 { return first(n); }",
                s.replace("return pick(flag", "return missing(flag"),
                s.replace("Point q): u64 {\n    return pick", "Point pick): u64 {\n    return pick").replace("borrow! q)", "borrow! pick)"),
                s.replace("return pick(flag, p, borrow! q)", "return pick(flag, p, borrow! q, p)"),
                s + "fnc unfinished(Point p): u64 { return p.x.n;",
                deep.replace("define struct L1 as u64 a;", "define struct L0 as u64 z; end define struct L1 as L0 a;")
                        .replace(".c.b.a", ".c.b.a.z"),
                flat.replace("u64 y;", "u64 y; u64 a; u64 b; u64 c; u64 d; u64 e; u64 f; u64 g;"),
                flat.replace("u64 y;", ""),
                flat.replace("u64 y;", "u64 y; Handle hidden;"),
                s.replace("u64 n;", "u64 n; Handle nested;"),
                s.replace("Point q)", "rebind Point q)"),
                s.replace("pick(1, p, p)", "pick(1, p, take! p)"),
                s.replace("pick(1, p, p)", "pick(1, p, mut p)"),
                s.replace("pick(1, p, p)", "pick(1, p, share! p)"),
                s.replace("pick(1, p, p)", "pick(1, p, missing)"),
                s.replace("read_x(q)", "read_x(mut q)"),
                s.replace("q.y.n + read_x", "ghost.y.n + read_x"),
                s.replace("square(p.x.n)", "square(p)"),
                s.replace("pick(flag, p, borrow! q)", "pick(flag, p)"),
                s.replace("p.x.n * p.x.n", "p.x.n + ".repeat(65) + "p.x.n"),
                s.replace("rebind byval", "byval"),
                s.replace("flag eq 1 do", "flag eq 1 then"),
                s.replace("flag eq 1", "flag eq 18446744073709551616"),
                s.replace("flag eq 1", "p eq 1"),
                s.replace("set p <- next", "set p < - next"),
                s.replace("set p <- next", "set p <- p"),
                s.replace("set p <- next", "set next <- p"),
                s.replace("set p <- next", "set p.x.n <- next"),
                s.replace("u64 flag", "u64 p"),
                s.replace("u64 a, u64 b", "u64 a, u64 a"),
                s.replace("return sum(p)", "return choose_x(p)"),
                s.replace("u64 flag", "u64 read_x").replace("flag eq 1", "read_x eq 1"),
                s.replace("u64 n;", "Point n;"),
                s.replace("Cell y;", "Cell x;"), s.replace("p.x.n", "p.x"),
                s.replace("p.y.n", "p.y.z"), s.replace("byval Point", "mut byval Point"),
                s.replace("byval Point", "byval mut Point"),
                s.replace("read_y(p)", "read_y(copy ! p)"),
                s.replace("read_y(p)", "read_y(copy!! p)"),
                s.replace("read_y(p)", "read_y(copy! missing)"),
                s.replace("read_y(p)", "read_y(copy! mut p)"),
                s.replace("byval Point", "copy! Point"),
                s.replace("read_y(p)", "read_y(take! p)"),
                s.replace("read_y(p)", "read_y(share! p)"),
                s.replace("read_y(p)", "read_y(borrow ! p)"),
                s.replace("read_y(p)", "read_y(borrow!p)"),
                s.replace("read_y(p)", "sum(p)"), s.replace("p.x.n", "p"),
                s.replace("return p.x.n;", "set p.x.n = 1; return p.x.n;"),
                s + "fnc late(byval Point p): u64 { return p; }"}) {
            if (bad.equals(s)) throw new AssertionError("ineffective mutation");
            try {
                ByvalPairSource.compile(bad);
                throw new AssertionError("accepted invalid input: " + bad);
            } catch (IllegalArgumentException expected) {
                String diagnostic = bad.contains("borrow!p") ?
                        "E_BANG_KEYWORD_WHITESPACE" : "E_BYVAL_";
                if (!expected.getMessage().contains(diagnostic)) throw expected;
            }
        }
        Files.writeString(Path.of(args[1]), code);
        String mixed = """
                define struct Sample as
                    i64 delta;
                    u64 count;
                end

                fnc choose_delta(u64 flag, rebind byval Sample p, Sample q): i64 {
                    if flag eq 1 do set p <- q; fi
                    return read_delta(p);
                }

                fnc read_delta(byval Sample p): i64 { return p.delta; }
                fnc read_count(byval Sample p): u64 { return p.count; }
                fnc sum_delta(byval Sample p, Sample q): i64 { return p.delta + q.delta; }
                fnc product_delta(byval Sample p, Sample q): i64 { return p.delta * q.delta; }
                """;
        Files.writeString(Path.of(args[1]).resolveSibling("WideSigned.java"),
                ByvalPairSource.compile(mixed).replace("class AttoPair", "class WideSigned"));
        for (String invalid : new String[]{"return p.count;", "return read_count(p);",
                "return p.delta + p.count;", "return flag;"}) {
            try {
                ByvalPairSource.compile(mixed.replace("return read_delta(p);", invalid));
                throw new AssertionError("accepted signedness mismatch " + invalid);
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains("E_BYVAL_TYPE")) throw e;
            }
        }
        String narrow = """
                define struct Reading as
                    i32 delta;
                    u32 count;
                end

                define struct Sample as
                    Reading reading;
                    u64 stamp;
                end

                fnc choose_count(u64 flag, rebind byval Sample p, Sample q): u32 {
                    if flag eq 1 do set p <- q; fi
                    return read_count(p);
                }

                fnc read_count(byval Sample p): u32 { return p.reading.count; }
                fnc read_delta(byval Sample p): i32 { return p.reading.delta; }
                fnc read_stamp(byval Sample p): u64 { return p.stamp; }
                fnc add_delta(byval Sample p, Sample q): i32 { return p.reading.delta + q.reading.delta; }
                fnc mul_delta(byval Sample p, Sample q): i32 { return p.reading.delta * q.reading.delta; }
                fnc add_count(byval Sample p, Sample q): u32 { return p.reading.count + q.reading.count; }
                fnc mul_count(byval Sample p, Sample q): u32 { return p.reading.count * q.reading.count; }
                fnc stacked(u64 a, u64 b, u64 c, u64 d, u64 e, byval Sample p): u32 {
                    return read_count(p);
                }
                """;
        Files.writeString(Path.of(args[1]).resolveSibling("Wide32.java"),
                ByvalPairSource.compile(narrow).replace("class AttoPair", "class Wide32"));
        StringBuilder probes = new StringBuilder("class Widths { static void check() {\n");
        for (int width = 3; width <= 8; width++) {
            StringBuilder fields = new StringBuilder();
            StringBuilder left = new StringBuilder(), right = new StringBuilder();
            for (int i = 0; i < width; i++) {
                fields.append("Cell f" + i + "; ");
                left.append("," + (10 + i));
                right.append("," + (80 + i));
            }
            String source = "define struct Cell as u64 n; end define struct Block as " + fields + "end\n"
                    + "fnc relay(u64 flag, rebind byval Block p, Block q): u64 { "
                    + "if flag eq 1 do set p <- q; fi return read(q, p); }\n"
                    + "fnc read(byval Block a, Block b): u64 { return a.f0.n + b.f" + (width-1) + ".n; }";
            String name = "Wide" + width;
            String wide = ByvalPairSource.compile(source);
            if (!wide.equals(ByvalPairSource.compile(source.replace("byval ", ""))))
                throw new AssertionError("different implicit lowering");
            Files.writeString(Path.of(args[1]).resolveSibling(name + ".java"), wide.replace("class AttoPair", "class " + name));
            for (long flag : new long[]{0, 1, 4294967297L}) {
                long expected = 80 + (flag == 1 ? 80 : 10) + width - 1;
                probes.append("if (" + name + ".atto_pair_relay(" + flag + "L" + left + right + ") != "
                        + expected + ") throw new AssertionError(" + width + ");\n");
            }
        }
        Files.writeString(Path.of(args[1]).resolveSibling("Widths.java"), probes.append("} }").toString());
    }
}
JAVA
cat > "$tmp/Peer.java" <<'JAVA'
public class Peer {
    public static void main(String[] args) {
        if (WideSigned.atto_pair_choose_delta(1,7,0,Long.MIN_VALUE,1) != Long.MIN_VALUE ||
                WideSigned.atto_pair_choose_delta(4294967297L,-7,0,11,1) != -7 ||
                WideSigned.atto_pair_read_count(-4,-1) != -1 ||
                WideSigned.atto_pair_sum_delta(-7,0,3,0) != -4 ||
                WideSigned.atto_pair_product_delta(-7,0,3,0) != -21)
            throw new AssertionError("mixed integer layout");
        try {
            WideSigned.atto_pair_sum_delta(Long.MAX_VALUE,0,1,0);
            throw new AssertionError("signed addition wrapped");
        } catch (ArithmeticException expected) { }
        try {
            WideSigned.atto_pair_product_delta(Long.MIN_VALUE,0,-1,0);
            throw new AssertionError("signed product wrapped");
        } catch (ArithmeticException expected) { }
        System.out.println("PASS mixed signed fields, call results and checked overflow");
        if (Wide32.atto_pair_read_delta(Integer.MIN_VALUE,7,9) != Integer.MIN_VALUE ||
                Wide32.atto_pair_choose_count(1,2,3,4,-5,-1,6) != -1 ||
                Wide32.atto_pair_read_stamp(-1,-1,Long.MIN_VALUE) != Long.MIN_VALUE ||
                Wide32.atto_pair_add_count(0,Integer.MAX_VALUE,0,0,1,0) != Integer.MIN_VALUE ||
                Wide32.atto_pair_mul_delta(-7,0,0,3,0,0) != -21)
            throw new AssertionError("mixed width projection or arithmetic");
        for (int i = 0; i < 4; i++) {
            try {
                switch (i) {
                    case 0 -> Wide32.atto_pair_add_delta(Integer.MAX_VALUE,0,0,1,0,0);
                    case 1 -> Wide32.atto_pair_mul_delta(Integer.MIN_VALUE,0,0,-1,0,0);
                    case 2 -> Wide32.atto_pair_add_count(0,-1,0,0,1,0);
                    case 3 -> Wide32.atto_pair_mul_count(0,-1,0,0,-1,0);
                }
                throw new AssertionError("32-bit overflow accepted " + i);
            } catch (ArithmeticException expected) { }
        }
        System.out.println("PASS 32-bit primitive projections and four overflow cases");
        Widths.check();
        System.out.println("PASS 18 nested aggregate calls at widths 3 through 8");
        if (AttoPair.atto_pair_sum(17,23) != 40 ||
            AttoPair.atto_pair_sum(-10,9) != -1 ||
            AttoPair.atto_pair_sum(Long.MAX_VALUE,1) != Long.MIN_VALUE ||
            AttoPair.atto_pair_read_x(4,9) != 4 || AttoPair.atto_pair_read_y(4,9) != 9)
            throw new AssertionError();
        if (AttoPair.atto_pair_choose_x(1,4,9,17,23) != 17 ||
            AttoPair.atto_pair_choose_x(4294967297L,4,9,17,23) != 4 ||
            AttoPair.atto_pair_choose_y(-1,-1,4,9,17,Long.MIN_VALUE) != Long.MIN_VALUE ||
            AttoPair.atto_pair_choose_y(-1,4294967295L,4,9,17,23) != 9 ||
            AttoPair.atto_pair_replace_sum(-1,1,17,23) != 40)
            throw new AssertionError("local selection");
        if (AttoPair.atto_pair_relay(1,3,4,17,23)!=49 ||
            AttoPair.atto_pair_relay(4294967297L,3,4,17,23)!=16 ||
            AttoPair.atto_pair_reverse(0,3,4,17,23)!=101 ||
            AttoPair.atto_pair_reverse(1,3,4,17,23)!=120 ||
            AttoPair.atto_pair_alias_read(3,4)!=11 ||
            AttoPair.atto_pair_distance_squared(3,4)!=25 ||
            AttoPair.atto_pair_distance_squared(4294967295L,0)!=-8589934591L)
            throw new AssertionError("forwarding or checked product");
        for (long[] v : new long[][]{{4294967296L,0},{4294967295L,4294967295L}}) {
            try {
                AttoPair.atto_pair_distance_squared(v[0],v[1]);
                throw new AssertionError("unchecked distance");
            } catch (ArithmeticException e) {
                if (!"u64 overflow".equals(e.getMessage())) throw e;
            }
        }
        System.out.println("PASS two-loan forwarding, scalar helpers and distance overflow");
        System.out.println("PASS flat and nested JVM rebind, both branches, full-width equality");
        try {
            AttoPair.atto_pair_sum(-1,1);
            throw new AssertionError("overflow wrapped");
        } catch (ArithmeticException expected) {
            if (!"u64 overflow".equals(expected.getMessage())) throw expected;
        }
        System.out.println("PASS nested byval JVM primitive calls and u64 overflow");
    }
}
JAVA
# Compile the parser dependency closure on the class path. The full runtime
# module descriptor requires Graal and database dependencies unrelated to it.
mkdir "$tmp/src"
ln -s "$PWD/src/main/java/dev" "$tmp/src/dev"
javac -proc:none -sourcepath "$tmp/src" -d "$tmp" "$tmp/Build.java"
java -cp "$tmp" Build tests/byval_pair_java.atto "$tmp/AttoPair.java"
javac -proc:none -d "$tmp" "$tmp/AttoPair.java" "$tmp/Peer.java" "$tmp"/Wide*.java "$tmp/Widths.java"
javap -classpath "$tmp" -public -s Wide32 > "$tmp/narrow"
grep -F -A1 'atto_pair_choose_count(' "$tmp/narrow" | grep -Fq 'descriptor: (JIIJIIJ)I'
javap -classpath "$tmp" -public -s AttoPair > "$tmp/descriptor"
test "$(grep -Fc 'descriptor: (JJ)J' "$tmp/descriptor")" = 6
test "$(grep -Fc 'descriptor: (JJJJJ)J' "$tmp/descriptor")" = 4
grep -F -A1 'atto_pair_reverse(' "$tmp/descriptor" | grep -Fq 'descriptor: (JJJJJ)J'
for descriptor in '(J)J' '(JJJJ)J' '(JJJJJJ)J'; do
    test "$(grep -Fc "descriptor: $descriptor" "$tmp/descriptor")" = 1
done
java -Xint -cp "$tmp" Peer
java -cp "$tmp" Peer

if [ "${1-}" = --native ]; then
    # Expose only the already generated application classes to image build.
    # A successful host JVM run cannot satisfy this native assertion.
    mkdir "$tmp/image"
    cp "$tmp"/Wide*.class "$tmp/Widths.class" "$tmp/AttoPair.class" "$tmp/Peer.class" "$tmp/image/"
    (
        cd "$tmp/image"
        native-image --no-fallback -O1 -J-Xmx4g -cp . Peer pair-peer
        test -x ./pair-peer
        ./pair-peer
        echo "PASS GraalVM Native Image byval peer"
    )
fi
