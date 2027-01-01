import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

/** Host reference aligned with Rust #1656. Explicit close, staged values, one queue monitor.
 *  No guest ownership, zero-allocation, or production ActorRuntime claim. */
public final class MailboxWriterGuardV1 {
    private static final int CAP = 8;
    private static final long END = -1L;
    private enum Phase { FREE, RESERVED, WRITING, READY, CANCELLED }
    public enum Denial { CLOSED, EXHAUSTED, FULL }
    public enum Revoke { DENIED, SETTLED, PENDING }
    public enum Kind { BLOCKED, DONE, DELIVERED, CANCELLED }
    public record Drain(Kind kind, long ticket, long value) {}
    public record Admission(Reservation reservation, Denial denial) {}
    public static final class Ticket {
        private final Queue queue;
        private final long sequence;
        private final int owner;
        private Ticket(Queue queue, long sequence, int owner) {
            this.queue = queue; this.sequence = sequence; this.owner = owner;
        }
        public long sequence() { return sequence; }
    }
    private static final class Slot {
        Phase phase = Phase.FREE;
        long ticket, value;
        int owner;
        boolean pending;
        void clear() { phase = Phase.FREE; ticket = value = 0; owner = 0; pending = false; }
    }
    public static final class Queue {
        private final Slot[] slots = new Slot[CAP];
        private long head, tail;
        private boolean closed;
        public Queue() { this(0); }
        private Queue(long start) {
            head = tail = start;
            for (int i = 0; i < CAP; i++) slots[i] = new Slot();
        }
        private Slot slot(long t) { return slots[(int)(t & (CAP - 1))]; }
        private boolean exact(Ticket t, Slot x) {
            return t.queue == this && x.phase != Phase.FREE && x.ticket == t.sequence && x.owner == t.owner;
        }
        public synchronized Admission reserve(int owner) {
            if (closed) return new Admission(null, Denial.CLOSED);
            if (tail == END) return new Admission(null, Denial.EXHAUSTED);
            if (tail - head == CAP) return new Admission(null, Denial.FULL);
            Slot x = slot(tail); require(x.phase == Phase.FREE, "free slot");
            // Prepare all allocations before changing the slot or advancing the ticket.
            var result = new Admission(new Reservation(new Ticket(this, tail, owner)), null);
            x.ticket = tail; x.owner = owner; x.phase = Phase.RESERVED; tail++;
            return result;
        }
        public synchronized Revoke revoke(Ticket t) {
            Slot x = slot(t.sequence);
            if (!exact(t, x)) return Revoke.DENIED;
            if (x.phase == Phase.RESERVED) { x.phase = Phase.CANCELLED; return Revoke.SETTLED; }
            if (x.phase == Phase.WRITING) { x.pending = true; return Revoke.PENDING; }
            return Revoke.DENIED;
        }
        private boolean finish(Ticket t, boolean present, long value) {
            Slot x = slot(t.sequence);
            if (!exact(t, x) || x.phase != Phase.WRITING) return false;
            if (present && !x.pending) { x.value = value; x.phase = Phase.READY; }
            else { x.phase = Phase.CANCELLED; }
            x.pending = false;
            return true;
        }
        public synchronized void close() { closed = true; }
        public synchronized Drain drain() {
            if (head == tail) return new Drain(closed ? Kind.DONE : Kind.BLOCKED, 0, 0);
            Slot x = slot(head);
            require(x.ticket == head, "head ticket");
            if (x.phase != Phase.READY && x.phase != Phase.CANCELLED)
                return new Drain(Kind.BLOCKED, 0, 0);
            // Allocate receipt before reclamation.
            var result = new Drain(x.phase == Phase.READY ? Kind.DELIVERED : Kind.CANCELLED, head, x.value);
            x.clear(); head++;
            return result;
        }
    }
    public static final class Reservation implements AutoCloseable {
        private final Ticket ticket;
        private boolean active = true;
        private Reservation(Ticket t) { ticket = t; }
        public Ticket ticket() { return ticket; }
        public Writer begin() {
            synchronized (ticket.queue) {
                if (!active) return null;
                Slot x = ticket.queue.slot(ticket.sequence);
                if (!ticket.queue.exact(ticket, x) || x.phase != Phase.RESERVED) {
                    active = false; return null;
                }
                Writer writer = new Writer(ticket);
                x.phase = Phase.WRITING; active = false;
                return writer;
            }
        }
        @Override public void close() {
            synchronized (ticket.queue) {
                if (active) { active = false; ticket.queue.revoke(ticket); }
            }
        }
    }
    public static final class Writer implements AutoCloseable {
        private final Ticket ticket;
        private boolean active = true, present;
        private long value;
        private Writer(Ticket t) { ticket = t; }
        public boolean write(long next) {
            synchronized (ticket.queue) {
                if (!active) return false;
                value = next; present = true; return true;
            }
        }
        public boolean finish() {
            synchronized (ticket.queue) {
                if (!active) return false;
                boolean result = ticket.queue.finish(ticket, present, value);
                active = false; present = false; value = 0; return result;
            }
        }
        @Override public void close() {
            synchronized (ticket.queue) {
                if (active) {
                    ticket.queue.finish(ticket, false, 0);
                    active = false; present = false; value = 0;
                }
            }
        }
    }
    private static void require(boolean ok, String label) { if (!ok) throw new AssertionError(label); }
    private static Reservation reserve(Queue q, int owner) {
        var r = q.reserve(owner); require(r.reservation != null && r.denial == null, "reserve"); return r.reservation;
    }
    private static void receipt(Queue q, Kind k, long ticket, long value) {
        var d = q.drain(); require(d.kind == k && d.ticket == ticket && d.value == value, "receipt " + d);
    }
    private static void boundaries() {
        for (long start : new long[]{0, Long.MAX_VALUE - 3, END - CAP})
            for (boolean cancel : new boolean[]{false, true}) {
                Queue q = new Queue(start);
                var writers = new Writer[CAP]; var tickets = new Ticket[CAP];
                for (int i = 0; i < CAP; i++) {
                    var r = reserve(q, i); tickets[i] = r.ticket();
                    require(tickets[i].sequence == start + i, "sequence");
                    writers[i] = r.begin(); require(writers[i] != null && r.begin() == null, "affine begin");
                    r.close(); require(writers[i].write(i), "write");
                }
                require(q.reserve(99).denial == (start == END - CAP ? Denial.EXHAUSTED : Denial.FULL), "bound");
                for (int i = CAP - 1; i > 0; i--) require(writers[i].finish(), "finish tail");
                if (cancel) require(q.revoke(tickets[0]) == Revoke.PENDING && q.revoke(tickets[0]) == Revoke.PENDING, "pending");
                q.close(); require(q.reserve(99).denial == Denial.CLOSED, "closed admission");
                receipt(q, Kind.BLOCKED, 0, 0);
                require(q.revoke(tickets[1]) == Revoke.DENIED, "settled denial");
                require(writers[0].finish(), "head finish");
                require(!writers[0].finish() && !writers[0].write(99), "moved writer");
                for (int i = 0; i < CAP; i++) {
                    receipt(q, cancel && i == 0 ? Kind.CANCELLED : Kind.DELIVERED, start + i, i);
                    require(q.revoke(tickets[i]) == Revoke.DENIED, "stale");
                }
                receipt(q, Kind.DONE, 0, 0); receipt(q, Kind.DONE, 0, 0);
                for (Slot x : q.slots) require(x.phase == Phase.FREE && !x.pending, "reclaimed");
            }
    }
    private static void lifecycle() {
        Queue q = new Queue(), other = new Queue();
        var r = reserve(q, 7); var t = r.ticket();
        try (var foreign = reserve(other, 7)) {
            require(other.revoke(t) == Revoke.DENIED, "foreign");
            require(foreign.ticket().sequence() == t.sequence(), "foreign same sequence");
        }
        receipt(other, Kind.CANCELLED, 0, 0);
        r.close(); r.close(); require(r.begin() == null, "closed reservation");
        receipt(q, Kind.CANCELLED, 0, 0);
        var w = reserve(q, 7).begin(); require(w.write(42), "stage");
        w.close(); w.close(); require(!w.finish(), "closed writer"); receipt(q, Kind.CANCELLED, 1, 0);
        require(reserve(q, 7).begin().finish(), "empty finish"); receipt(q, Kind.CANCELLED, 2, 0);
        for (int i = 3; i < 20; i++) {
            var a = reserve(q, 7); var b = a.begin(); require(b.write(i) && b.finish(), "reuse");
            require(q.revoke(t) == Revoke.DENIED, "stale alias");
            receipt(q, Kind.DELIVERED, i, i);
        }
    }
    private static void concurrent() throws InterruptedException {
        Queue q = new Queue(); var failure = new AtomicReference<Throwable>();
        var producers = new ArrayList<Thread>();
        var consumer = new Thread(() -> {
            try {
                long next = 0; int delivered = 0, cancelled = 0; boolean[] seen = new boolean[4000];
                while (failure.get() == null) {
                    var d = q.drain();
                    if (d.kind == Kind.DONE) break;
                    if (d.kind == Kind.BLOCKED) { Thread.yield(); continue; }
                    require(d.ticket == next++, "FIFO");
                    if (d.kind == Kind.DELIVERED) {
                        int v = Math.toIntExact(d.value);
                        require(v >= 0 && v < 4000 && (v % 1000) % 7 != 0 && !seen[v], "payload");
                        seen[v] = true; delivered++;
                    } else cancelled++;
                }
                if (failure.get() == null) {
                    require(next == 4000 && delivered == 3428 && cancelled == 572, "conservation");
                    for (int i = 0; i < seen.length; i++) require(seen[i] == ((i % 1000) % 7 != 0), "payload set");
                }
            } catch (Throwable ex) { failure.compareAndSet(null, ex); }
        });
        consumer.start();
        for (int p = 0; p < 4; p++) {
            final int owner = p;
            var thread = new Thread(() -> {
                try {
                    for (int i = 0; i < 1000 && failure.get() == null; i++) {
                        Admission a;
                        do { a = q.reserve(owner); if (a.denial == Denial.FULL) Thread.yield(); }
                        while (a.denial == Denial.FULL && failure.get() == null);
                        if (failure.get() != null) return;
                        require(a.reservation != null, "admission");
                        try (var r = a.reservation; var w = r.begin()) {
                            require(w.write(owner * 1000L + i), "stage");
                            if (i % 7 == 0) require(q.revoke(r.ticket()) == Revoke.PENDING, "revoke writer");
                            require(w.finish(), "finish");
                        }
                    }
                } catch (Throwable ex) { failure.compareAndSet(null, ex); }
            });
            producers.add(thread); thread.start();
        }
        for (var thread : producers) thread.join();
        q.close(); consumer.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    public static void main(String[] args) throws InterruptedException {
        boundaries(); lifecycle(); concurrent();
        System.out.println("ATTO_JAVA_MAILBOX_WRITER_GUARD_PASS schedules=6 tickets=4000 delivered=3428 cancelled=572");
    }
}
