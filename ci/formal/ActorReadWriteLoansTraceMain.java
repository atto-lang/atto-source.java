package dev.oreslang.runtime;

/** Differential host test of actual arbiter; no guest or region reclamation claim. */
public final class ActorReadWriteLoansTraceMain {
    private static final int ACTIONS = 7, DEPTH = 5;
    private static long histories, transitions;
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void replay(int[] actions) {
        try (var gate = new ActorReadWriteLoans()) {
            Object[] owner = {new Object(), new Object()};
            var tickets = new ActorReadWriteLoans.Ticket[2];
            var stale = new ActorReadWriteLoans.Ticket[2];
            int[] mode = {0, 0};
            boolean stopped = false;
            long lastEpoch = 0;
            for (int action : actions) {
                int i = action % 2, op = action / 2;
                if (action == 6) {
                    gate.close();
                    stopped = true;
                } else if (op == 2) {
                    if (tickets[i] != null) {
                        stale[i] = tickets[i];
                        tickets[i].close();
                        tickets[i].close();
                        tickets[i] = null;
                        mode[i] = 0;
                    }
                } else {
                    boolean write = op == 1;
                    boolean allowed = !stopped && mode[i] == 0 && mode[1-i] != 2
                            && (!write || mode[1-i] == 0);
                    ActorReadWriteLoans.Ticket acquired = null;
                    try {
                        acquired = write ? gate.tryWrite(owner[i]) : gate.tryRead(owner[i]);
                    } catch (IllegalStateException denied) {
                        require(stopped || mode[i] != 0, "unexpected admission exception");
                    }
                    require((acquired != null) == allowed, "admission mismatch");
                    if (allowed) {
                        require(acquired.epoch() > lastEpoch, "epoch reuse");
                        lastEpoch = acquired.epoch();
                        tickets[i] = acquired;
                        mode[i] = write ? 2 : 1;
                    }
                }
                int readers = 0, active = 0;
                boolean writer = false;
                for (int j = 0; j < 2; j++) {
                    if (mode[j] == 1) readers++;
                    if (mode[j] != 0) active++;
                    if (mode[j] == 2) writer = true;
                    if (tickets[j] != null) {
                        require(tickets[j].heldBy(owner[j]) == !stopped, "owner/STOP mismatch");
                        require(!tickets[j].heldBy(owner[1-j]), "foreign owner accepted");
                        require(tickets[j].writable() == (mode[j] == 2), "mode mismatch");
                    }
                    if (stale[j] != null) require(!stale[j].heldBy(owner[j]), "stale ticket accepted");
                }
                require(gate.activeCount() == active, "active mismatch");
                require(gate.readerCount() == readers, "reader count mismatch");
                require(gate.hasWriter() == writer, "writer mismatch");
                transitions++;
            }
            for (var ticket : tickets) if (ticket != null) ticket.close();
            require(gate.activeCount() == 0 && gate.readerCount() == 0 && !gate.hasWriter(), "cleanup mismatch");
        }
        histories++;
    }
    private static void enumerate(int[] actions, int at) {
        if (at == actions.length) { replay(actions); return; }
        for (int action = 0; action < ACTIONS; action++) {
            actions[at] = action;
            enumerate(actions, at + 1);
        }
    }
    public static void main(String[] args) {
        enumerate(new int[DEPTH], 0);
        require(histories == 16807 && transitions == 84035, "incomplete exploration");
        System.out.println("ACTUAL_LOAN_TRACE_HISTORIES=" + histories + " TRANSITIONS=" + transitions);
    }
}
