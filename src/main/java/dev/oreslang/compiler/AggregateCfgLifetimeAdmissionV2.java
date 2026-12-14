package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Bounded explicit event verifier with reusable static owner and loan slots.
 * A slot denotes the currently live activation, not a runtime identity.
 * Requires a complete compiler-proven event inventory with no hidden aliases,
 * stale handles, or cross-generation references. Not source extraction,
 * runtime generation authentication, or permission to allocate storage.
 */
final class AggregateCfgLifetimeAdmissionV2 {
    private AggregateCfgLifetimeAdmissionV2() {}
    static final int MAX_OWNERS = 8, MAX_LOANS = 16, MAX_NODES = 256,
            MAX_EDGES = 1024, MAX_STATES = 32768;
    enum Op { NOP, CREATE, READ, BORROW, READ_LOAN, RELEASE, DROP, ESCAPE, SUSPEND }
    enum Kind { SHARED, EXCLUSIVE }
    enum Exit { NONE, NORMAL, EXCEPTIONAL }
    enum Storage { UNUSED, STACK, CONTINUATION, ACTOR_HEAP }
    record Loan(int owner, Kind kind) {}
    record Node(Op op, int owner, int loan, Exit exit, List<Integer> successors) {}
    record Plan(List<Storage> storage, int reachableStates) {
        Plan { storage = List.copyOf(storage); }
    }
    private record Work(int node, int owners, int loans) {}

    static Plan verify(List<Boolean> dynamicInput, List<Loan> loanInput,
                       List<Node> input, boolean complete) {
        if (!complete || dynamicInput == null || loanInput == null || input == null
                || dynamicInput.size() > MAX_OWNERS || loanInput.size() > MAX_LOANS
                || input.isEmpty() || input.size() > MAX_NODES) throw deny("inventory");
        final List<Boolean> dynamic;
        final List<Loan> loans;
        final List<Node> original;
        try {
            dynamic = List.copyOf(dynamicInput);
            loans = List.copyOf(loanInput);
            original = List.copyOf(input);
        } catch (NullPointerException e) { throw deny("null inventory entry"); }
        int n = dynamic.size();
        if (n > MAX_OWNERS || loans.size() > MAX_LOANS
                || original.isEmpty() || original.size() > MAX_NODES) throw deny("inventory");
        int[] all = new int[n], exclusive = new int[n];
        for (int i = 0; i < loans.size(); i++) {
            Loan l = loans.get(i);
            if (l.owner() < 0 || l.owner() >= n || l.kind() == null) throw deny("loan descriptor");
            all[l.owner()] |= 1 << i;
            if (l.kind() == Kind.EXCLUSIVE) exclusive[l.owner()] |= 1 << i;
        }
        var nodes = new ArrayList<Node>();
        int edges = 0;
        for (Node x : original) {
            if (x.op() == null || x.exit() == null || x.successors() == null
                    || x.successors().size() > MAX_EDGES - edges) throw deny("node inventory");
            final List<Integer> next;
            try { next = List.copyOf(x.successors()); }
            catch (NullPointerException e) { throw deny("null successor"); }
            if (next.size() > MAX_EDGES - edges) throw deny("edge budget");
            edges += next.size();
            if ((x.exit() != Exit.NONE) != next.isEmpty()
                    || new HashSet<>(next).size() != next.size()) throw deny("edge shape");
            for (int target : next) if (target < 0 || target >= original.size()) throw deny("edge target");
            switch (x.op()) {
                case NOP, SUSPEND -> {
                    if (x.owner() != -1 || x.loan() != -1) throw deny("event fields");
                }
                case BORROW, READ_LOAN, RELEASE -> {
                    if (x.loan() < 0 || x.loan() >= loans.size()
                            || x.owner() != loans.get(x.loan()).owner()) throw deny("loan identity");
                }
                default -> {
                    if (x.owner() < 0 || x.owner() >= n || x.loan() != -1) throw deny("owner identity");
                }
            }
            nodes.add(new Node(x.op(), x.owner(), x.loan(), x.exit(), next));
        }
        Storage[] storage = new Storage[n];
        java.util.Arrays.fill(storage, Storage.UNUSED);
        var queue = new ArrayDeque<Work>();
        var seen = new HashSet<Work>();
        Work initial = new Work(0, 0, 0);
        queue.add(initial); seen.add(initial);
        boolean[] reached = new boolean[nodes.size()];
        boolean exit = false;
        while (!queue.isEmpty()) {
            Work w = queue.remove();
            Node x = nodes.get(w.node());
            reached[w.node()] = true;
            int own = w.owners(), held = w.loans(), i = x.owner();
            int ownerBit = i < 0 ? 0 : 1 << i;
            int loanBit = x.loan() < 0 ? 0 : 1 << x.loan();
            boolean live = (own & ownerBit) != 0;
            switch (x.op()) {
                case NOP -> {}
                case CREATE -> {
                    if (live || (held & all[i]) != 0) throw deny("duplicate owner activation");
                    own |= ownerBit;
                    promote(storage, i, dynamic.get(i) ? Storage.ACTOR_HEAP : Storage.STACK);
                }
                case READ -> {
                    if (!live || (held & exclusive[i]) != 0) throw deny("invalid direct read");
                }
                case BORROW -> {
                    if (!live || (held & loanBit) != 0 || (held & exclusive[i]) != 0
                            || (loans.get(x.loan()).kind() == Kind.EXCLUSIVE && (held & all[i]) != 0))
                        throw deny("incompatible loan");
                    held |= loanBit;
                }
                case READ_LOAN -> {
                    if (!live || (held & loanBit) == 0) throw deny("inactive loan read");
                }
                case RELEASE -> {
                    if (!live || (held & loanBit) == 0) throw deny("unmatched release");
                    held &= ~loanBit;
                }
                case DROP, ESCAPE -> {
                    if (!live || (held & all[i]) != 0) throw deny("invalid retirement");
                    own &= ~ownerBit;
                    if (x.op() == Op.ESCAPE) promote(storage, i, Storage.ACTOR_HEAP);
                }
                case SUSPEND -> {
                    if (held != 0) throw deny("loan across suspension");
                    for (int j = 0; j < n; j++)
                        if ((own & (1 << j)) != 0) promote(storage, j, Storage.CONTINUATION);
                }
            }
            if (x.exit() != Exit.NONE) {
                if (own != 0 || held != 0) throw deny("live resource at exit");
                exit = true;
            }
            for (int target : x.successors()) {
                Work next = new Work(target, own, held);
                if (!seen.contains(next)) {
                    if (seen.size() >= MAX_STATES) throw deny("state budget");
                    seen.add(next); queue.add(next);
                }
            }
        }
        if (!exit) throw deny("no reachable exit");
        for (boolean b : reached) if (!b) throw deny("unreachable node");
        return new Plan(List.of(storage), seen.size());
    }
    private static void promote(Storage[] values, int i, Storage next) {
        if (values[i].ordinal() < next.ordinal()) values[i] = next;
    }
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_AGGREGATE_CFG_LIFETIME_V2: " + why);
    }
}
