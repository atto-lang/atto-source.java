package dev.oreslang.types;

import java.util.*;

/** Restricted parameter loan lifecycle; no source completeness or emitted-code proof. */
public final class BorrowMirLoanReplayV3 {
    public static final String VERSION = "atto-borrow-mir-v3-java-parameter-loan-shadow";
    public record Event(int ordinal, String op, int owner, int loan, boolean copy) { }
    public record Trace(String function, String status, List<Event> events) {
        public Trace { events = List.copyOf(events); }
    }
    public record Report(String version, boolean completeSourceInventory, boolean verifiedEmittedCode, List<Trace> traces) {
        public Report { traces = List.copyOf(traces); }
    }
    public record Result(int modeled, int unavailable, int loans) { }
    private record Loan(int owner, boolean mutable) { }
    private static void require(boolean ok) { if (!ok) throw new IllegalArgumentException("parameter loan replay: invalid trace"); }
    public static Result replay(Report report) {
        require(report != null && VERSION.equals(report.version()) && !report.completeSourceInventory() && !report.verifiedEmittedCode() && report.traces().size() <= 128);
        int modeled = 0, unavailable = 0, total = 0;
        for (Trace t : report.traces()) {
            require(t.function() != null && !t.function().isBlank());
            if ("NOT_PROVEN".equals(t.status())) { require(t.events().isEmpty()); unavailable++; continue; }
            require("SHADOW_MODEL_ONLY".equals(t.status()) && t.events().size() <= 1024);
            Map<Integer, Boolean> owners = new HashMap<>();
            Map<Integer, Loan> live = new HashMap<>();
            int ordinal = 0, nextLoan = 1;
            boolean started = false, wrote = false, selected = false, ended = false;
            for (Event e : t.events()) {
                require(!ended && e.ordinal() == ++ordinal);
                switch (e.op()) {
                    case "INIT" -> { require(!started && e.loan() == 0 && e.owner() == owners.size()+1 && e.owner() <= 64); owners.put(e.owner(), e.copy()); }
                    case "BORROW_SHARED", "BORROW_MUT" -> {
                        started = true;
                        boolean mut = e.op().equals("BORROW_MUT");
                        require(!wrote && !selected && !e.copy() && Boolean.FALSE.equals(owners.get(e.owner())) && e.loan() == nextLoan++);
                        require(live.values().stream().noneMatch(x -> x.owner() == e.owner() && (mut || x.mutable())));
                        live.put(e.loan(), new Loan(e.owner(), mut)); total++;
                    }
                    case "WRITE_LOAN" -> {
                        require(!selected && e.copy() && live.containsKey(e.loan()) && live.get(e.loan()).owner() == e.owner() && live.get(e.loan()).mutable());
                        wrote = true;
                    }
                    case "READ_RETURN" -> { require(!selected && nextLoan > 1 && e.loan() == 0 && e.copy() && Boolean.TRUE.equals(owners.get(e.owner()))); selected = true; }
                    case "READ_OWNER_RETURN" -> {
                        require(!selected && nextLoan > 1 && e.loan() == 0 && e.copy() && Boolean.FALSE.equals(owners.get(e.owner())));
                        require(live.values().stream().noneMatch(x -> x.owner() == e.owner() && x.mutable()));
                        selected = true;
                    }
                    case "READ_LOAN_RETURN" -> {
                        require(!selected && e.copy() && live.containsKey(e.loan()) && live.get(e.loan()).owner() == e.owner());
                        selected = true;
                    }
                    case "END_BORROW" -> { require(selected && !e.copy() && live.containsKey(e.loan()) && live.get(e.loan()).owner() == e.owner()); live.remove(e.loan()); }
                    case "RETURN" -> { require(selected && live.isEmpty() && e.owner() == 0 && e.loan() == 0 && !e.copy()); ended = true; }
                    default -> throw new IllegalArgumentException("parameter loan replay: unknown event");
                }
            }
            require(ended); modeled++;
        }
        return new Result(modeled, unavailable, total);
    }

    /** Records only successful production checks; object identity is compiler-local. */
    static final class Collector {
        private final List<Trace> traces = new ArrayList<>();
        private final IdentityHashMap<Object,Integer> roots = new IdentityHashMap<>();
        private final IdentityHashMap<Object,Integer> binders = new IdentityHashMap<>();
        private final List<Event> events = new ArrayList<>();
        private String name;
        private boolean supported;
        void begin(String function, boolean admitted) {
            if (name != null || traces.size() >= 128) throw new IllegalArgumentException("parameter loan observer budget");
            name = function; supported = admitted; roots.clear(); binders.clear(); events.clear();
        }
        void unsupported() { supported = false; }
        boolean active() { return name != null && supported; }
        private void add(String op, int owner, int loan, boolean copy) {
            if (events.size() >= 1024) { unsupported(); return; }
            events.add(new Event(events.size()+1, op, owner, loan, copy));
        }
        void parameter(Object root, boolean copy) {
            if (!active()) return;
            if (root == null || roots.containsKey(root) || roots.size() >= 64) { unsupported(); return; }
            int id = roots.size()+1; roots.put(root,id); add("INIT",id,0,copy);
        }
        void borrow(Object root, Object binder, boolean mutable) {
            if (!active()) return;
            Integer owner = roots.get(root);
            if (owner == null || binder == null || binders.containsKey(binder)) { unsupported(); return; }
            int id = binders.size()+1; binders.put(binder,id); add(mutable ? "BORROW_MUT" : "BORROW_SHARED",owner,id,false);
        }
        void writeField(Object root, Object binder) {
            if (!active()) return;
            Integer owner = roots.get(root), loan = binders.get(binder);
            if (owner == null || loan == null) { unsupported(); return; }
            add("WRITE_LOAN",owner,loan,true);
        }
        void selected(Object root) {
            if (!active()) return;
            Integer owner = roots.get(root);
            if (owner == null) { unsupported(); return; }
            add("READ_RETURN",owner,0,true);
        }
        void selectedField(Object root, Object binder) {
            if (!active()) return;
            Integer owner = roots.get(root), loan = binder == null ? Integer.valueOf(0) : binders.get(binder);
            if (owner == null || loan == null) { unsupported(); return; }
            add(binder == null ? "READ_OWNER_RETURN" : "READ_LOAN_RETURN", owner, loan, true);
        }
        void released(Object root, Object binder) {
            if (!active()) return;
            Integer owner = roots.get(root), loan = binders.get(binder);
            if (owner == null || loan == null) { unsupported(); return; }
            add("END_BORROW",owner,loan,false);
        }
        void finish() {
            if (name == null) return;
            if (active()) add("RETURN",0,0,false);
            traces.add(new Trace(name,supported ? "SHADOW_MODEL_ONLY" : "NOT_PROVEN", supported ? events : List.of()));
            name = null;
        }
        Report report() { require(name == null); return new Report(VERSION,false,false,traces); }
    }
}
