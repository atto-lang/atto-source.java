package dev.oreslang.types;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Conservative, closed-world callable effect analysis.
 *
 * This is a compiler building block, not a runtime effect handler. Unknown calls
 * are effects, and a verified trap callable handles only an ordinary THROW, never panic,
 * raise, cancellation, native failure, or an actor supervision event.
 */
public final class EffectContracts {
    private EffectContracts() { }

    public enum Effect {
        AMBIENT_READ, EXTERNAL_WRITE, IO, ENVIRONMENT, CLOCK, RANDOM,
        ACTOR, SCHEDULER, SYNCHRONIZATION, FFI_UNKNOWN, UNKNOWN_CALL,
        THROW, RAISE, PANIC, CANCELLATION,
        // Compiler resource/control effects: separate from observational purity.
        ALLOC, BLOCK, SUSPEND,
        // Internal resumability, never a source-level suspension annotation.
        RUNTIME_PARK
    }

    /** Lowering policy for a checked, overload-resolved effect row.
     * UNKNOWN_CALL and FFI_UNKNOWN never prove that a frame cannot park.
     * This classification grants no host capability and is not a source checker.
     */
    public record ParkingPolicy(boolean explicitSuspend, boolean runtimePark, boolean unresolved) {
        public boolean requiresResumableFrame() {
            return explicitSuspend || runtimePark || unresolved;
        }
        public boolean requiresSuspendAnnotation() { return explicitSuspend; }
        public boolean safeWithExclusiveLoan() {
            return !requiresResumableFrame();
        }
    }

    public static ParkingPolicy parkingPolicy(Set<Effect> inferred) {
        Objects.requireNonNull(inferred, "checked effect row");
        return new ParkingPolicy(inferred.contains(Effect.SUSPEND),
                inferred.contains(Effect.RUNTIME_PARK),
                inferred.contains(Effect.UNKNOWN_CALL) || inferred.contains(Effect.FFI_UNKNOWN)
                        || inferred.contains(Effect.BLOCK));
    }

    /** Pure is an observational guarantee, not a no-throw/no-panic guarantee. */
    public static Set<Effect> pureAllowance() {
        return Set.copyOf(EnumSet.of(Effect.THROW, Effect.RAISE,
                Effect.PANIC, Effect.CANCELLATION,
                Effect.ALLOC));
    }

    /**
     * A callback slot is distinct from a resolved function symbol. In an
     * unspecialized effect graph it is UNKNOWN_CALL, never silently pure.
     */
    public record Call(String target, boolean callbackParameter) {
        public Call {
            Objects.requireNonNull(target, "target");
            if (invalidSymbol(target)) {
                throw new IllegalArgumentException("invalid effect call target");
            }
            if (callbackParameter && !target.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException("invalid callback parameter name");
            }
        }
        public Call(String target) { this(target, false); }
        public static Call direct(String target) { return new Call(target, false); }
        public static Call callback(String parameter) { return new Call(parameter, true); }
    }

    public record Callable(String symbol, Set<Effect> direct, List<Call> calls, Set<Effect> allowed, boolean trapsThrow) {
        public Callable {
            Objects.requireNonNull(symbol, "symbol");
            if (invalidSymbol(symbol)) {
                throw new IllegalArgumentException("invalid callable symbol");
            }
            direct = Set.copyOf(direct);
            calls = List.copyOf(calls);
            allowed = allowed == null ? null : Set.copyOf(allowed);
        }
        public Callable(String symbol, Set<Effect> direct, List<Call> calls, Set<Effect> allowed) {
            this(symbol, direct, calls, allowed, false);
        }
        public static Callable trapping(String symbol, Set<Effect> effects, List<Call> calls) {
            return new Callable(symbol, effects, calls, null, true);
        }
        public static Callable inferred(String symbol, Set<Effect> effects, List<Call> calls) {
            return new Callable(symbol, effects, calls, null);
        }
        public static Callable pure(String symbol, Set<Effect> effects, List<Call> calls) {
            return new Callable(symbol, effects, calls, pureAllowance());
        }
    }

    /** Callers use qualified, overload-resolved symbols, never simple textual names. */
    public static final class Graph {
        private static final int MAX_CALLABLES = 1024;
        private static final int MAX_EDGES = 16384;
        private static final int MAX_EDGES_PER_CALLABLE = 1024;
        private final Map<String, Callable> definitions = new LinkedHashMap<>();
        private int edgeCount;

        public void add(Callable callable) {
            Objects.requireNonNull(callable, "callable");
            if (definitions.containsKey(callable.symbol())) {
                throw new IllegalArgumentException("duplicate effect symbol: " + callable.symbol());
            }
            // Reject pathological graphs before inserting any part of them.
            if (definitions.size() >= MAX_CALLABLES
                    || callable.calls().size() > MAX_EDGES_PER_CALLABLE
                    || callable.calls().size() > MAX_EDGES - edgeCount) {
                throw new IllegalArgumentException("effect graph exceeds admission budget");
            }
            definitions.put(callable.symbol(), callable);
            edgeCount += callable.calls().size();
        }

        public Map<String, Set<Effect>> infer() {
            Map<String, Set<Effect>> results = new LinkedHashMap<>();
            for (Callable def : definitions.values()) {
                results.put(def.symbol(), enumCopy(def.direct()));
            }
            // Traverse reverse edges only when a callee has new facts.
            // Seed all local unknowns before scheduling the first wave.
            Map<String, List<String>> callers = new LinkedHashMap<>();
            for (Callable def : definitions.values()) {
                for (Call call : def.calls()) {
                    if (call.callbackParameter() || !definitions.containsKey(call.target())) {
                        results.get(def.symbol()).add(Effect.UNKNOWN_CALL);
                    } else {
                        callers.computeIfAbsent(call.target(), key -> new ArrayList<>()).add(def.symbol());
                    }
                }
            }
            var pending = new java.util.ArrayDeque<String>();
            var queued = new java.util.HashSet<String>();
            results.forEach((symbol, row) -> {
                if (!row.isEmpty()) {
                    pending.addLast(symbol);
                    queued.add(symbol);
                }
            });
            while (!pending.isEmpty()) {
                String symbol = pending.removeFirst();
                queued.remove(symbol);
                Set<Effect> exported = results.get(symbol);
                if (definitions.get(symbol).trapsThrow() && exported.contains(Effect.THROW)) {
                    // Keep the local row intact for validation and diagnostics.
                    exported = enumCopy(exported);
                    exported.remove(Effect.THROW);
                }
                for (String caller : callers.getOrDefault(symbol, List.of())) {
                    if (results.get(caller).addAll(exported) && queued.add(caller)) {
                        pending.addLast(caller);
                    }
                }
            }
            Map<String, Set<Effect>> immutable = new LinkedHashMap<>();
            results.forEach((key, value) -> immutable.put(key, Collections.unmodifiableSet(enumCopy(value))));
            return Collections.unmodifiableMap(immutable);
        }

        /**
         * Bind the callback slots of a specific higher-order callable to
         * overload-resolved target symbols. Other callables remain unbound and
         * fail closed; this does not globally assume a callback is pure.
         *
         * The compiler must provide real resolved symbols after type checking.
         * This API does not infer callback targets from source text.
         */
        private Graph specializedForInvocation(String symbol, Map<String, String> callbacks) {
            Objects.requireNonNull(symbol, "symbol");
            if (invalidSymbol(symbol)) {
                throw new IllegalArgumentException("invalid invocation symbol");
            }
            Callable root = definitions.get(symbol);
            if (root == null) {
                throw new IllegalArgumentException("unknown effect callable: " + symbol);
            }
            Objects.requireNonNull(callbacks, "callbacks");
            // Resolve once: caller-owned mutable maps cannot alter the target
            // between validation and graph construction (effect laundering).
            Map<String, String> fixed = Map.copyOf(callbacks);
            Set<String> slots = new java.util.HashSet<>();
            for (Call call : root.calls()) {
                if (call.callbackParameter()) slots.add(call.target());
            }
            if (fixed.size() > slots.size()) {
                throw new IllegalArgumentException("too many callback bindings");
            }
            for (Map.Entry<String, String> entry : fixed.entrySet()) {
                if (!entry.getKey().matches("[A-Za-z_][A-Za-z0-9_]*")
                        || entry.getKey().length() > 256) {
                    throw new IllegalArgumentException("invalid callback binding name");
                }
                if (!slots.contains(entry.getKey())) {
                    throw new IllegalArgumentException("undeclared callback slot: " + entry.getKey());
                }
                // A missing symbol remains an UNKNOWN_CALL after inference.
                Call.direct(entry.getValue());
            }

            Graph specialized = new Graph();
            for (Callable def : definitions.values()) {
                if (!def.symbol().equals(symbol)) {
                    specialized.add(def);
                    continue;
                }
                List<Call> bound = new ArrayList<>(def.calls().size());
                for (Call call : def.calls()) {
                    if (call.callbackParameter() && fixed.containsKey(call.target())) {
                        bound.add(Call.direct(fixed.get(call.target())));
                    } else {
                        bound.add(call);
                    }
                }
                specialized.add(new Callable(def.symbol(), def.direct(), bound,
                        def.allowed(), def.trapsThrow()));
            }
            // A binding belongs to this entry invocation only. A direct or
            // indirect recursive call may supply a different callback. This
            // graph has no call-site binding provenance for that re-entry.
            // Retain known effects but make the missing context explicit.
            if (!fixed.isEmpty() && specialized.reachesEntryAgain(symbol)) {
                Callable entry = specialized.definitions.get(symbol);
                EnumSet<Effect> direct = enumCopy(entry.direct());
                direct.add(Effect.UNKNOWN_CALL);
                specialized.definitions.put(symbol, new Callable(entry.symbol(),
                        direct, entry.calls(), entry.allowed(), entry.trapsThrow()));
            }
            return specialized;
        }

        private boolean reachesEntryAgain(String entry) {
            java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>();
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            pending.add(entry);
            seen.add(entry);
            while (!pending.isEmpty()) {
                Callable current = definitions.get(pending.removeFirst());
                for (Call call : current.calls()) {
                    if (call.callbackParameter()) continue;
                    String target = call.target();
                    if (target.equals(entry)) return true;
                    if (definitions.containsKey(target) && seen.add(target)) {
                        pending.addLast(target);
                    }
                }
            }
            return false;
        }

        /** Effect row of one higher-order invocation; not source-language execution proof. */
        public Set<Effect> inferInvocation(String symbol, Map<String, String> callbacks) {
            Graph specialized = specializedForInvocation(symbol, callbacks);
            return specialized.infer().get(symbol);
        }

        /** Check the declared upper bound for this particular callback binding. */
        public Set<Effect> validateInvocation(String symbol, Map<String, String> callbacks) {
            Graph specialized = specializedForInvocation(symbol, callbacks);
            Map<String, Set<Effect>> inferred = specialized.infer();
            Callable root = specialized.definitions.get(symbol);
            if (root.allowed() != null) {
                requireVerifiableAllowance(root);
                EnumSet<Effect> forbidden = enumCopy(inferred.get(symbol));
                forbidden.removeAll(root.allowed());
                if (!forbidden.isEmpty()) {
                    Effect first = forbidden.iterator().next();
                    throw new IllegalArgumentException("effect contract violation in "
                            + symbol + ": " + first
                            + specialized.explainPath(symbol, first, inferred));
                }
            }
            return inferred.get(symbol);
        }

        public Map<String, Set<Effect>> validate() {
            Map<String, Set<Effect>> inferred = infer();
            for (Callable def : definitions.values()) {
                if (def.allowed() == null) continue;
                requireVerifiableAllowance(def);
                EnumSet<Effect> forbidden = enumCopy(inferred.get(def.symbol()));
                forbidden.removeAll(def.allowed());
                if (!forbidden.isEmpty()) {
                    Effect first = forbidden.iterator().next();
                    throw new IllegalArgumentException("effect contract violation in "
                            + def.symbol() + ": " + first + explainPath(def.symbol(), first, inferred));
                }
            }
            return inferred;
        }

        // An unknown effect is evidence of missing resolution, not authority.
        // Keep inferred open-world reports available, but never let an explicit
        // contract (including a specialized callback invocation) authorize it.
        private static void requireVerifiableAllowance(Callable def) {
            if (def.allowed().contains(Effect.UNKNOWN_CALL)
                    || def.allowed().contains(Effect.FFI_UNKNOWN)) {
                throw new IllegalArgumentException(
                        "unverifiable effect allowance in " + def.symbol());
            }
        }

        private String explainPath(String from, Effect wanted, Map<String, Set<Effect>> inferred) {
            // Parent links avoid quadratic path cloning in wide/deep call graphs.
            java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>();
            Map<String, String> parent = new LinkedHashMap<>();
            parent.put(from, null);
            pending.add(from);
            while (!pending.isEmpty()) {
                String symbol = pending.removeFirst();
                Callable def = definitions.get(symbol);
                if (def == null || def.direct().contains(wanted)) {
                    return " via " + formatPath(symbol, parent);
                }
                for (Call call : def.calls()) {
                    if (call.callbackParameter()) {
                        if (wanted == Effect.UNKNOWN_CALL) {
                            return " via " + formatPath(symbol, parent)
                                    + " -> callback(" + call.target() + ")";
                        }
                        continue;
                    }
                    String target = call.target();
                    if (wanted == Effect.THROW && definitions.containsKey(target)
                            && definitions.get(target).trapsThrow()) continue;
                    if (wanted == Effect.UNKNOWN_CALL && !definitions.containsKey(target)) {
                        return " via " + formatPath(symbol, parent) + " -> " + target;
                    }
                    if (inferred.getOrDefault(target, Set.of()).contains(wanted)
                            && !parent.containsKey(target)) {
                        parent.put(target, symbol);
                        pending.addLast(target);
                    }
                }
            }
            return "";
        }

        private static String formatPath(String last, Map<String, String> parent) {
            java.util.ArrayDeque<String> reversed = new java.util.ArrayDeque<>();
            for (String cursor = last; cursor != null; cursor = parent.get(cursor)) {
                reversed.addFirst(cursor);
            }
            return String.join(" -> ", reversed);
        }

    }

    // Prevent multiline and invisible-control spoofing in diagnostic routes.
    private static boolean invalidSymbol(String symbol) {
        return symbol.isBlank() || symbol.length() > 256
                || symbol.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                        || Character.getType(cp) == Character.FORMAT
                        || Character.getType(cp) == Character.LINE_SEPARATOR
                        || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                        || Character.getType(cp) == Character.SURROGATE);
    }

    private static EnumSet<Effect> enumCopy(Set<Effect> source) {
        EnumSet<Effect> copy = EnumSet.noneOf(Effect.class);
        copy.addAll(source);
        return copy;
    }
}
