package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Random programs that lend with {@code <-} inside branches, loops, match,
 * try, catch and finally. {@link Paths} walks the paths of each program and
 * tells whether one of them reads a loan that was broken, or uses a value that
 * was moved. The compiler must refuse each of those, and must still accept
 * most of the others. The walk shares no code with OwnershipChecker.
 */
final class ArrowLoanPathsTest {
    private static final int PROGRAMS = 600;

    private enum Shape { ANY, FEW_MOVES, JUMPS }

    @ParameterizedTest @EnumSource(Shape.class)
    void refusesEveryProgramThatBreaksALoan(Shape shape) {
        int broken = 0;
        int valid = 0;
        int accepted = 0;
        for (int seed = 0; seed < PROGRAMS; seed++) {
            List<Step> body = new Generator(seed, shape).program();
            Paths paths = new Paths();
            boolean breaks = paths.breaksALoan(body);
            String source = Text.of(body);
            String refusal = null;
            try {
                OresCompiler.parseAndTypeCheck(source);
            } catch (IllegalArgumentException refused) {
                refusal = refused.getMessage();
                assertTrue(refusal.contains("E_"), () -> "not an ownership error: " + refused.getMessage() + "\n" + source);
            }
            if (breaks) {
                broken++;
                assertTrue(refusal != null, () -> "accepted a broken loan:\n" + source);
            } else if (paths.complete) {
                valid++;
                if (refusal == null) accepted++;
            }
        }
        assertTrue(broken > PROGRAMS / 5 && valid > PROGRAMS / 20, broken + " broken, " + valid + " valid");
        assertTrue(accepted * 4 >= valid * 3, "accepted only " + accepted + " of " + valid + " valid programs");
    }

    /** {@code name} is the binding, or for a branch or loop the one that its condition reads. */
    private record Step(String kind, String name, String from, boolean take,
                        List<Step> first, List<Step> second, List<Step> last) {
        private static Step plain(String kind, String name) { return new Step(kind, name, null, false, null, null, null); }

        private static Step block(String kind, String name, List<Step> first, List<Step> second, List<Step> last) {
            return new Step(kind, name, null, false, first, second, last);
        }

        private boolean jumps() { return List.of("break", "continue", "return").contains(kind); }
    }

    private static final class Generator {
        private static final List<String> OUTER = List.of("a", "b", "c");
        private final SplittableRandom random;
        private final Shape shape;
        private int fresh;

        private Generator(int seed, Shape shape) {
            this.random = new SplittableRandom(seed * 31L + shape.ordinal());
            this.shape = shape;
        }

        private boolean chance(double p) { return random.nextDouble() < p; }
        private <T> T pick(List<T> items) { return items.get(random.nextInt(items.size())); }

        private List<Step> program() {
            List<Step> body = new ArrayList<>();
            for (String name : OUTER) body.add(Step.plain("let", name));
            body.addAll(shape == Shape.JUMPS ? around() : block(OUTER, 3, false, false, 2 + random.nextInt(4)));
            if (chance(.7)) body.add(Step.plain("read", "a"));
            return body;
        }

        private Step give(String kind, String name, List<String> names) {
            List<String> others = names.stream().filter(other -> !other.equals(name)).toList();
            if (others.isEmpty() || chance(.15)) return Step.plain(kind, name);
            return new Step(kind, name, pick(others), chance(shape == Shape.ANY ? .18 : .03), null, null, null);
        }

        private List<Step> block(List<String> outer, int depth, boolean inLoop, boolean inFinally, int size) {
            List<String> names = new ArrayList<>(outer);
            List<Step> body = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                Step step = step(names, depth, inLoop, inFinally);
                if (step.kind().equals("let")) names.add(step.name());
                body.add(step);
                if (step.jumps()) break;
            }
            return body;
        }

        private List<Step> inner(List<String> names, int depth, boolean inLoop, boolean inFinally) {
            return block(names, depth - 1, inLoop, inFinally, 1 + random.nextInt(3));
        }

        private Step step(List<String> names, int depth, boolean inLoop, boolean inFinally) {
            String read = chance(.2) ? pick(names) : null;
            if (depth > 0 && chance(.34)) {
                switch (random.nextInt(6)) {
                    case 0, 1: return Step.block("if", read, inner(names, depth, inLoop, inFinally),
                            chance(.5) ? inner(names, depth, inLoop, inFinally) : null, null);
                    case 2: return Step.block("while", read, inner(names, depth, true, inFinally), null, null);
                    case 3: return Step.block(chance(.5) ? "loop" : "for", null, inner(names, depth, true, inFinally), null, null);
                    case 4: return Step.block("match", null, inner(names, depth, inLoop, inFinally),
                            inner(names, depth, inLoop, inFinally), null);
                    default:
                        boolean cleanup = chance(.55);
                        return Step.block("try", null, inner(names, depth, inLoop, inFinally),
                                !cleanup || chance(.6) ? inner(names, depth, inLoop, inFinally) : null,
                                cleanup ? inner(names, depth, false, true) : null);
                }
            }
            double kind = random.nextDouble();
            if (kind < .42) return give("set", pick(names), names);
            if (kind < .64) return Step.plain("read", pick(names));
            if (kind < .78) return Step.plain("write", pick(names));
            if (kind < .86) return give("let", "v" + fresh++, names);
            if (kind < .92) return Step.plain("stop", null);
            if (inLoop) return Step.plain(chance(.55) ? "break" : "continue", null);
            return inFinally || chance(.6) ? Step.plain("read", pick(names)) : Step.plain("return", null);
        }

        private List<Step> few() {
            List<Step> body = new ArrayList<>();
            for (int i = random.nextInt(3); i > 0; i--) {
                double kind = random.nextDouble();
                body.add(kind < .55 ? give("set", pick(OUTER), OUTER) : kind < .9
                        ? Step.plain(kind < .72 ? "read" : "write", pick(OUTER)) : Step.plain("stop", null));
            }
            return body;
        }

        private static List<Step> join(List<Step> first, Step step, List<Step> last) {
            List<Step> all = new ArrayList<>(first);
            all.add(step);
            all.addAll(last);
            return all;
        }

        /** A loan before, in and after a loop or try that is left by a jump or an error. */
        private List<Step> around() {
            Step jump = Step.plain(chance(.6) ? "break" : "continue", null);
            Step maybe = Step.block("if", null, join(few(), jump, List.of()), null, null);
            Step left = chance(.5) ? maybe : Step.block("try", null,
                    join(few(), chance(.5) ? jump : maybe, List.of()),
                    chance(.4) ? few() : null, few());
            Step loop = Step.block(pick(List.of("while", "loop", "for")), null, join(few(), left, few()), null, null);
            Step fails = Step.block("try", null, join(few(), Step.plain("stop", null), few()), few(), chance(.5) ? few() : null);
            return join(few(), chance(.7) ? loop : fails, few());
        }
    }

    private static final class Text {
        private final StringBuilder out = new StringBuilder();
        private int fresh;

        private static String of(List<Step> body) {
            Text text = new Text();
            text.out.append("""
                    define class P as
                      pub let mut int v = 1;
                    end
                    fnc stop(int n): void { if n > 0 do throw new Error("stop"); fi }
                    pub fnc main(): int {
                    let n = 0;
                    """);
            text.add(body);
            if (body.stream().noneMatch(Step::jumps)) text.out.append("return n;\n");
            return text.out.append("}\n").toString();
        }

        private void add(List<Step> body) {
            for (Step step : body) add(step);
        }

        private void add(Step step) {
            String value = step.from() == null ? "new P()" : (step.take() ? "take! " : "") + step.from();
            String read = step.name() == null ? "n" : step.name() + ".v";
            switch (step.kind()) {
                case "let" -> line("let mut " + step.name() + (step.from() == null || step.take() ? " = " : " <- ") + value + ";");
                case "set" -> line("set " + step.name() + " <- " + value + ";");
                case "read" -> line("set n <- n + " + read + ";");
                case "write" -> line(read + " = n;");
                case "stop" -> line("stop(n);");
                case "return" -> line("return n;");
                case "if" -> {
                    line("if " + read + " > 1 do");
                    add(step.first());
                    if (step.second() != null) { line("else"); add(step.second()); }
                    line("fi");
                }
                case "while" -> { line("while " + read + " < 3 do"); add(step.first()); line("done"); }
                case "loop" -> { line("loop {"); add(step.first()); line("}"); }
                case "for" -> {
                    String i = "i" + fresh++;
                    line("for let " + i + " = 0; " + i + " < 2; set " + i + " <- " + i + " + 1 do");
                    add(step.first());
                    line("done");
                }
                case "match" -> {
                    line("match n over on 1 -> {");
                    add(step.first());
                    line("} on _ -> {");
                    add(step.second());
                    line("} end");
                }
                case "try" -> {
                    line("try {");
                    add(step.first());
                    if (step.second() != null) { line("} catch (Error e" + fresh++ + ") {"); add(step.second()); }
                    if (step.last() != null) { line("} finally {"); add(step.last()); }
                    line("}");
                }
                default -> line(step.kind() + ";");
            }
        }

        private void line(String text) { out.append(text).append('\n'); }
    }

    /** Runs a program once for every choice of its conditions, as far as the limits below. */
    private static final class Paths {
        private static final class Broken extends RuntimeException {
            private Broken() { super(null, null, false, false); }
        }

        private static final class TooLong extends RuntimeException {
            private TooLong() { super(null, null, false, false); }
        }

        private static final class Value {
            private boolean moved;
            /** The owner this binding borrows from; null when it owns. */
            private Value lender;
            private boolean ended;
        }

        private boolean complete = true;
        private final List<Integer> choices = new ArrayList<>();
        private int position;
        private int steps;
        private List<Value> all;

        private boolean breaksALoan(List<Step> body) {
            for (int run = 0; ; run++) {
                position = 0;
                steps = 0;
                all = new ArrayList<>();
                try {
                    block(body, Map.of());
                } catch (Broken broken) {
                    return true;
                } catch (TooLong cut) {
                    // Only the rest of this path is unknown; its rounds repeat.
                }
                while (choices.size() > position) choices.removeLast();
                while (!choices.isEmpty() && choices.getLast() == 1) choices.removeLast();
                if (choices.isEmpty()) return false;
                choices.set(choices.size() - 1, 1);
                if (run == 2_000) {
                    complete = false;
                    return false;
                }
            }
        }

        private boolean choose() {
            if (position == choices.size()) choices.add(0);
            return choices.get(position++) == 1;
        }

        private static void use(Value value) {
            if (value.moved || value.ended) throw new Broken();
        }

        /** The owner changes, moves or goes away: whoever borrows it may not read it again. */
        private void change(Value owner) {
            for (Value value : all) if (value.lender == owner) value.ended = true;
        }

        private void give(Value target, Step step, Map<String, Value> names) {
            Value lender = null;
            if (step.from() != null) {
                Value source = names.get(step.from());
                use(source);
                if (step.take()) {
                    if (source.lender != null) throw new Broken();
                    change(source);
                    source.moved = true;
                } else {
                    lender = source.lender == null ? source : source.lender;
                }
            }
            change(target);
            target.moved = false;
            target.lender = lender;
            target.ended = lender == target;
        }

        /** Returns how the block was left, or null at its end. */
        private String block(List<Step> body, Map<String, Value> outer) {
            if (body == null) return null;
            Map<String, Value> names = new HashMap<>(outer);
            List<Value> own = new ArrayList<>();
            String left = null;
            for (Step step : body) {
                if (step.kind().equals("let")) {
                    Value value = new Value();
                    all.add(value);
                    give(value, step, names);
                    names.put(step.name(), value);
                    own.add(value);
                } else {
                    left = run(step, names);
                }
                if (left != null) break;
            }
            for (Value value : own) {
                change(value);
                value.lender = null;
            }
            return left;
        }

        private String run(Step step, Map<String, Value> names) {
            if (++steps > 300) throw new TooLong();
            Value value = step.name() == null ? null : names.get(step.name());
            switch (step.kind()) {
                case "set" -> give(value, step, names);
                case "read" -> use(value);
                case "write" -> {
                    use(value);
                    if (value.lender != null) throw new Broken();
                    change(value);
                }
                case "stop" -> { return choose() ? "error" : null; }
                case "if", "match" -> {
                    if (value != null) use(value);
                    return block(choose() ? step.first() : step.second(), names);
                }
                case "while", "for", "loop" -> {
                    for (int round = 0; ; round++) {
                        if (value != null) use(value);
                        if (!step.kind().equals("loop") && !choose()) return null;
                        if (round == 3) throw new TooLong();
                        String left = block(step.first(), names);
                        if ("break".equals(left)) return null;
                        if (left != null && !left.equals("continue")) return left;
                    }
                }
                case "try" -> {
                    String left = block(step.first(), names);
                    if ("error".equals(left) && step.second() != null) left = block(step.second(), names);
                    String cleanup = block(step.last(), names);
                    return cleanup != null ? cleanup : left;
                }
                default -> { return step.kind(); }
            }
            return null;
        }
    }
}
