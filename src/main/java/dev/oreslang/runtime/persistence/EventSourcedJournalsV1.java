package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Append;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Decision;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.InDoubt;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.JournalError;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Part;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Receipt;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Settled;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Taken;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.TransactionName;
import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Event-sourced actors that live in several journals. One transaction can change actors of
 * different journals: all of them change, or none does, also after a crash. The rules are
 * those of EventSourcedJournalsV1.hpp in atto-source.llvm: change them together, because
 * programs of both compilers can use the same files at the same time.
 *
 * <p>One of the actors is the home, and its receipt is the decision. So there is no separate
 * coordinator that could be lost.
 * <ul>
 * <li>The home is the first actor by journal and then by stream. So two transactions over the
 * same actors have the same home, and do not wait for each other.
 * <li>If an attempt cannot be finished, the home cancels it for good. A repeat with the same
 * operation ID is then the next attempt, with an ID of its own in the journals.
 * <li>An actor that waits for a decision gets it when someone opens it. If the home has not
 * decided, that one becomes the owner of the home and cancels there.
 * <li>Programs also look for actors that wait, and do the same for those that nobody opens.
 * </ul>
 *
 * <p>The actors need not see the change at the same moment. All methods but close() and the
 * constructor run on the thread that the journals share.
 */
final class EventSourcedJournalsV1 implements AutoCloseable {
    private static final int MAX_JOURNALS = 1024, MAX_ATTEMPTS = 1000, TRIES = 3;
    /**
     * Replies of a cancelled transaction. The first is a 4, and the stream and the reason of
     * each actor that said no. After the second, the operation can be tried again.
     */
    private static final byte[] REFUSED = {4}, GIVEN_UP = {5}, OTHER_REFUSED = {3};

    /** Tests stop a transaction at each step. */
    interface Steps { void at(String step, String operation); }

    /**
     * What has become of a transaction.
     *
     * @param replies one for each actor, or null if the actors have the answers
     * @param stored what each actor has to take over, or null
     * @param problems why an actor cannot go on, or null
     */
    record Outcome(Status status, int part, String detail, List<Reply> replies, List<Integer> refusals,
                   Receipt[] stored, JournalError[] problems) {}

    private final List<EventSourcedJournalV2> all;
    private final Steps steps;
    private final List<Look> looks = new ArrayList<>();

    /** The host chooses the files, never the program. Their order must always be the same. */
    EventSourcedJournalsV1(List<Path> files, String tenant) { this(open(files, tenant), (step, operation) -> {}); }

    /** They share one thread, see EventSourcedJournalV2. */
    EventSourcedJournalsV1(List<EventSourcedJournalV2> journals, Steps steps) {
        if (journals.isEmpty() || journals.size() > MAX_JOURNALS) throw new JournalError("INVALID_JOURNALS");
        this.all = List.copyOf(journals);
        this.steps = steps;
        for (int i = 0; i < all.size(); i++) looks.add(new Look());
    }

    private static List<EventSourcedJournalV2> open(List<Path> files, String tenant) {
        List<EventSourcedJournalV2> out = new ArrayList<>();
        for (Path file : files) {
            try { out.add(new EventSourcedJournalV2(file, tenant, out.isEmpty() ? null : out.get(0))); }
            catch (JournalError error) {
                out.forEach(EventSourcedJournalV2::close);
                throw new JournalError("cannot open the journal " + file + ": " + error.getMessage(), error);
            }
        }
        return out;
    }

    int size() { return all.size(); }
    EventSourcedJournalV2 at(int journal) { return all.get(journal); }
    /** -1 if it is not one of these. */
    int indexOf(EventSourcedJournalV2 journal) { return all.indexOf(journal); }

    @Override public void close() { all.forEach(EventSourcedJournalV2::close); }

    /**
     * The journal of an actor. It depends on the number of journals, so an actor would get
     * lost if that changed. number() checks that it has not.
     */
    int place(String namespace, String actorType, String key) {
        byte[] name = EventSourcedJournalV2.digest("atto-journal-place-v1", namespace, actorType, key);
        return (int) Long.remainderUnsigned(ByteBuffer.wrap(name).getLong(), all.size());
    }

    /**
     * Writes into each journal which one it is, and of how many. Throws JOURNAL_ORDER if it
     * was another one before. STALE_EPOCH means that another program did this at the same moment.
     */
    void number() {
        if (all.size() > 1) all.forEach(EventSourcedJournalV2::oneOfSeveral);
        for (int i = 0; i < all.size(); i++) {
            EventSourcedJournalV2 journal = all.get(i);
            byte[] stream = journal.stream("atto.journals", "Place", "place");
            String place = (i + 1) + " of " + all.size();
            long epoch = journal.take(stream).epoch();
            try {
                journal.append(stream, epoch, new Append("place", place.getBytes(StandardCharsets.UTF_8), 0, List.of(), new byte[] {1}, List.of(), null));
            } catch (JournalError error) {
                throw error.getMessage().equals("OPERATION_CONFLICT") ? new JournalError("JOURNAL_ORDER: this is not journal " + place) : error;
            }
            // A group of computers needs this, see atto-source.llvm. All journals are numbered alike.
            sure(() -> journal.cancel(stream, epoch, new TransactionName("no transaction", new byte[32]), new byte[] {1}));
        }
    }

    /** Becomes the owner of an actor. If it waits for a transaction, that ends first. */
    Taken take(EventSourcedJournalV2 journal, byte[] stream) {
        for (int tries = 0; tries < TRIES; tries++) {
            Taken owner = journal.take(stream);
            if (!settle(journal, stream, owner.epoch())) return owner;
        }
        throw new JournalError("STREAM_RESERVED");
    }

    /** What one journal knew at the last look. */
    private static final class Look {
        byte[] after = {};
        final TreeMap<byte[], TransactionName> seen = new TreeMap<>(Arrays::compareUnsigned);
        int rest;
    }

    /**
     * Ends transactions that a program has left open. Call it every few seconds: an actor that
     * still waits for the same transaction as in the last call is taken, and gets its decision.
     * So a program that is still working on one has the time in between. If it needs longer, it
     * loses its actors, and can repeat the transaction.
     *
     * <p>Each call looks at some actors of each journal, and the next call goes on after them. A
     * journal that does not answer is left alone for a few calls. Returns how many actors it
     * finished.
     */
    int finishOpen(int most) {
        if (all.size() < 2) return 0;
        int finished = 0;
        for (int i = 0; i < all.size(); i++) {
            Look look = looks.get(i);
            if (look.rest > 0) { look.rest--; continue; }
            try { finished += finishOpen(all.get(i), look, most); }
            catch (JournalError error) { look.rest = 5; }
        }
        return finished;
    }

    private int finishOpen(EventSourcedJournalV2 journal, Look look, int most) {
        List<byte[]> streams = journal.waiting(look.after, most);
        boolean last = streams.size() < most;
        // Forget those that no longer wait.
        var looked = last ? look.seen.tailMap(look.after, false)
            : look.seen.subMap(look.after, false, streams.get(streams.size() - 1), true);
        looked.keySet().removeIf(old -> Collections.binarySearch(streams, old, Arrays::compareUnsigned) < 0);
        int finished = 0;
        for (byte[] stream : streams) {
            look.after = stream;
            InDoubt waits = journal.inDoubt(stream);
            TransactionName old = look.seen.get(stream);
            if (waits != null && (old == null || !old.same(waits.name()))) {
                look.seen.put(stream, waits.name());
                continue;
            }
            if (waits != null && !finish(journal, stream)) continue;
            if (waits != null) finished++;
            look.seen.remove(stream);
        }
        if (last) look.after = new byte[0];
        return finished;
    }

    /** Ends the transaction that an actor waits for. False if another program has just taken one of the actors. */
    private boolean finish(EventSourcedJournalV2 journal, byte[] stream) {
        try {
            settle(journal, stream, journal.take(stream).epoch());
            return true;
        } catch (JournalError error) {
            if (error.getMessage().equals("STALE_EPOCH") || error.getMessage().equals("STREAM_RESERVED")) return false;
            throw error;
        }
    }

    /**
     * Ends the transaction that an actor waits for. False if there is none. The caller owns the
     * actor. The home can be open in this program. It is then opened again for its next command.
     */
    private boolean settle(EventSourcedJournalV2 journal, byte[] stream, long epoch) {
        InDoubt waits = journal.inDoubt(stream);
        if (waits == null) return false;
        byte[] where = waits.home();
        long number = where.length < 5 ? -1 : Integer.toUnsignedLong(ByteBuffer.wrap(where).getInt());
        if (number < 0 || number >= all.size()) throw new JournalError("UNKNOWN_HOME");
        byte[] home = Arrays.copyOfRange(where, 4, where.length);
        EventSourcedJournalV2 decides = all.get((int) number);
        Settled end = decides.decision(home, waits.name());
        if (end.decision() == Decision.NONE) {
            long owner = decides.take(home).epoch();
            try { end = new Settled(Decision.CANCELLED, sure(() -> decides.cancel(home, owner, waits.name(), GIVEN_UP))); }
            catch (JournalError error) {
                // Someone was faster. The next question gets the answer.
                throw error.getMessage().equals("OPERATION_CONFLICT") ? new JournalError("STALE_EPOCH", error) : error;
            }
        }
        if (end.decision() == Decision.COMMITTED) sure(() -> journal.commitPrepared(stream, epoch, waits.name()));
        else {
            // What the others store when the home has cancelled.
            byte[] reply = Arrays.equals(end.receipt().reply(), GIVEN_UP) ? GIVEN_UP : OTHER_REFUSED;
            sure(() -> journal.cancel(stream, epoch, waits.name(), reply));
        }
        return true;
    }

    /** Repeats what can be stored or not, until that is known. */
    private static <T> T sure(Supplier<T> work) {
        for (int attempt = 1;; attempt++) {
            try { return work.get(); }
            catch (JournalError error) { if (attempt == TRIES || !error.unknown) throw error; }
        }
    }

    /**
     * Stores what the actors have decided, in all of their journals or in none. They do nothing
     * else until they get their part of the outcome.
     *
     * @param request what the transaction asks of whom, see transactionRequest()
     * @param parts one for each actor, in the order of the commands
     * @param places the journal of each actor
     * @param faults why an actor could not decide, or null
     */
    Outcome commit(String operation, byte[] request, List<Part> parts, int[] places, RuntimeException[] faults) {
        Run run = new Run(operation, request, parts, places, faults);
        try {
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                Outcome end = run.attempt(attempt);
                if (end != null) return end;
            }
            return run.nothing(Status.FAULT, -1, "TOO_MANY_ATTEMPTS");
        } catch (JournalError error) { return run.stop(error.getMessage()); }
    }

    /** What an actor knows about an operation ID. OTHER: it has used it for something else. */
    private enum Use { NEW, SAME, OTHER }

    /** One transaction on its way. */
    private final class Run {
        final String operation;
        final byte[] asked;
        final List<Part> proposed;
        final int[] places;
        final RuntimeException[] faults;
        final int home;
        final Receipt[] stored;
        final JournalError[] problems;
        // Of this attempt.
        List<Part> parts;
        TransactionName name;

        Run(String operation, byte[] asked, List<Part> proposed, int[] places, RuntimeException[] faults) {
            this.operation = operation;
            this.asked = asked;
            this.proposed = proposed;
            this.places = places;
            this.faults = faults;
            this.stored = new Receipt[places.length];
            this.problems = new JournalError[places.length];
            int first = 0;
            for (int i = 1; i < places.length; i++)
                if (places[i] != places[first] ? places[i] < places[first]
                        : Arrays.compareUnsigned(proposed.get(i).stream(), proposed.get(first).stream()) < 0) first = i;
            this.home = first;
        }

        EventSourcedJournalV2 journal(int i) { return all.get(places[i]); }
        byte[] stream(int i) { return proposed.get(i).stream(); }
        long epoch(int i) { return proposed.get(i).epoch(); }

        Outcome outcome(Status status, int part, String detail, List<Reply> replies, List<Integer> refusals) {
            return new Outcome(status, part, detail, replies, refusals, stored, problems);
        }
        /** Nothing is stored now, and the actors without a problem go on. */
        Outcome nothing(Status status, int part, String detail) { return outcome(status, part, detail, List.of(), List.of()); }
        Outcome conflict(int part) { return nothing(Status.CONFLICT, part, "OPERATION_CONFLICT"); }
        /** The actors take no more commands, and the next owners find out what is stored. */
        Outcome stop(String code) {
            Arrays.fill(problems, new JournalError(code));
            return nothing(EventSourcedActorV1.status(problems[0]), -1, code);
        }

        /** Null if an earlier run gave this attempt up. */
        Outcome attempt(int number) {
            // The first attempt has the ID of the operation. The others have a digest, because the
            // ID can already have the greatest length. A program can also use such a name as an
            // operation ID, so they have different requests.
            String id = number == 1 ? operation : "attempt " + java.util.HexFormat.of().formatHex(
                EventSourcedJournalV2.digest("atto-transaction-attempt-v1", operation, (long) number));
            byte[] request = number == 1 ? asked : EventSourcedJournalV2.digest("atto-transaction-attempt-v1", asked, operation, (long) number);
            name = TransactionName.of(id, request);
            parts = new ArrayList<>();
            int fault = -1;
            boolean refused = false;
            for (int i = 0; i < places.length; i++) {
                Append mine = proposed.get(i).append();
                parts.add(new Part(stream(i), epoch(i), new Append(id, request, mine.expected(), mine.events(), mine.reply(), mine.outbox(), mine.snapshot())));
                if (fault < 0 && faults[i] != null) fault = i;
                refused |= EventSourcedActorV1.refused(mine.reply());
            }

            // Only the owner of the home gets an answer that cannot be old.
            try {
                if (journal(home).find(stream(home), epoch(home), id, request) != null)
                    return outcome(Status.COMMITTED, -1, "", Collections.nCopies(places.length, new Reply(Status.COMMITTED, null, 0, true, "")), List.of());
            } catch (JournalError error) {
                if (!error.getMessage().equals("OPERATION_CONFLICT")) throw error;
                Settled old;
                try { old = journal(home).decision(stream(home), name); }
                catch (JournalError other) {
                    if (!other.getMessage().equals("OPERATION_CONFLICT")) throw other;
                    return conflict(-1);
                }
                if (old.decision() != Decision.CANCELLED) throw new JournalError("STALE_EPOCH", error);
                if (Arrays.equals(old.receipt().reply(), GIVEN_UP)) return null;
                // The program that stored it can have ended before the others knew.
                Outcome conflict = tell(OTHER_REFUSED);
                return conflict != null ? conflict : refusal(old.receipt().reply());
            }
            // The home has cancelled the first attempt, but another actor may not have heard of it.
            // This one has another name, so that actor would accept the operation ID again.
            if (number > 1) {
                Outcome conflict = tell(GIVEN_UP);
                if (conflict != null) return conflict;
            } else if (fault >= 0 || refused || places.length > 2) {
                // If only one actor has to promise, that also finds out if it knows the ID.
                // Otherwise ask before anything is stored.
                for (int i = 0; i < places.length; i++) if (i != home && use(i) == Use.OTHER) return conflict(i);
            }
            if (fault >= 0) return nothing(Status.FAULT, fault, EventSourcedActorV1.code(faults[fault]));
            if (refused) return refuse();

            // All others promise.
            JournalError[] failed = prepare();
            for (int i = 0; i < places.length; i++) {
                if (failed[i] == null) continue;
                giveUp(failed);
                return ended(i, failed[i].getMessage());
            }
            steps.at("before-decision", id);
            Receipt decision;
            try { decision = journal(home).append(stream(home), epoch(home), parts.get(home).append()); }
            catch (JournalError error) {
                if (error.unknown) {
                    Arrays.fill(problems, error);
                    return nothing(Status.OUTCOME_UNKNOWN, home, error.getMessage());
                }
                giveUp(failed);
                return ended(home, error.getMessage());
            }
            steps.at("after-decision", id);

            // From here on it is committed, whatever happens.
            stored[home] = decision;
            for (int i = 0; i < places.length; i++) {
                if (i == home) continue;
                int one = i;
                try {
                    Receipt mine = sure(() -> journal(one).commitPrepared(stream(one), epoch(one), name));
                    stored[i] = new Receipt(mine.version(), mine.reply(), false); // A try before this one can have stored it.
                } catch (JournalError error) { problems[i] = new JournalError(error.getMessage(), error); } // It follows when it is opened again.
            }
            steps.at("after-follow", id);
            return outcome(Status.COMMITTED, -1, "", null, List.of());
        }

        Use use(int i) {
            TransactionName first = TransactionName.of(operation, asked);
            try {
                journal(i).find(stream(i), epoch(i), operation, asked);
                return Use.NEW;
            } catch (JournalError error) { if (!error.getMessage().equals("OPERATION_CONFLICT")) throw error; }
            try {
                return switch (journal(i).decision(stream(i), first).decision()) {
                    case NONE -> Use.NEW;
                    case CANCELLED -> Use.SAME;
                    case COMMITTED -> Use.OTHER;
                };
            } catch (JournalError error) {
                if (!error.getMessage().equals("OPERATION_CONFLICT")) throw error;
                return Use.OTHER;
            }
        }

        /**
         * Every other actor stores that the operation ID is used. Only after the home has
         * cancelled the first attempt. An actor that has used the ID for something else came
         * first, and then the operation is a conflict, which nobody has heard otherwise: an
         * answer that is for good waits for this.
         */
        Outcome tell(byte[] reply) {
            TransactionName first = TransactionName.of(operation, asked);
            for (int i = 0; i < places.length; i++) {
                if (i == home) continue;
                Use before = use(i);
                if (before == Use.OTHER) return conflict(i);
                int one = i;
                if (before == Use.NEW) sure(() -> journal(one).cancel(stream(one), epoch(one), first, reply));
            }
            return null;
        }

        /** Why an actor could not promise, or null. */
        JournalError[] prepare() {
            JournalError[] failed = new JournalError[places.length];
            ByteArrayOutputStream where = new ByteArrayOutputStream();
            EventSourcedJournalV2.put(where, places[home]);
            where.writeBytes(stream(home));
            byte[] decides = where.toByteArray();
            IntConsumer promise = i -> {
                failed[i] = null;
                try {
                    // It is the only owner, so an answer that is final came from the last try.
                    if (journal(i).prepare(parts.get(i), decides).decision() != Decision.NONE) failed[i] = new JournalError("OPERATION_CONFLICT");
                } catch (JournalError error) { failed[i] = error; }
            };
            steps.at("before-prepare", name.operation());
            // One disk write in each journal.
            Map<Integer, List<Integer>> groups = new TreeMap<>();
            for (int i = 0; i < places.length; i++) if (i != home) groups.computeIfAbsent(places[i], none -> new ArrayList<>()).add(i);
            groups.forEach((journal, members) -> {
                if (members.size() > 1) {
                    try {
                        all.get(journal).together(members.stream().<Runnable>map(i -> () -> promise.accept(i)).toList());
                        return;
                    } catch (JournalError error) { /* Each of them finds out alone. */ }
                }
                members.forEach(promise::accept);
            });
            for (int i = 0; i < places.length; i++)
                for (int again = 1; again < TRIES && failed[i] != null && failed[i].unknown; again++) promise.accept(i);
            steps.at("after-prepare", name.operation());
            return failed;
        }

        /**
         * Cancels the attempt. Nobody can commit it: only the owner of the home could, and the
         * next owner would first cancel it too. If the home does not answer now, the others have
         * to wait until someone opens them again.
         */
        void giveUp(JournalError[] failed) {
            List<Integer> waits = new ArrayList<>(); // They have promised, or nobody knows.
            for (int i = 0; i < places.length; i++) if (i != home && (failed[i] == null || failed[i].unknown)) waits.add(i);
            if (waits.isEmpty()) return;
            JournalError undecided = null;
            try { sure(() -> journal(home).cancel(stream(home), epoch(home), name, GIVEN_UP)); }
            catch (JournalError error) { undecided = error; }
            for (int i : waits) {
                try {
                    if (undecided != null) throw new JournalError("STREAM_RESERVED", undecided);
                    sure(() -> journal(i).cancel(stream(i), epoch(i), name, GIVEN_UP));
                } catch (JournalError error) { problems[i] = new JournalError(error.getMessage(), error); }
            }
        }

        /** The answer after giveUp(). */
        Outcome ended(int part, String code) {
            if (code.equals("OPERATION_CONFLICT")) return conflict(part);
            if (code.equals("TOO_LARGE")) return nothing(Status.FAULT, part, code);
            Outcome end = stop(code);
            return end.status() == Status.STALE ? end : nothing(end.status(), part, code);
        }

        /** At least one actor said no. That is the answer for good. */
        Outcome refuse() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(REFUSED);
            for (Part part : parts) {
                byte[] reply = part.append().reply();
                if (!EventSourcedActorV1.refused(reply)) continue;
                EventSourcedJournalV2.put(out, part.stream());
                out.write(reply, 1, reply.length - 1); // Its length and its text.
            }
            steps.at("before-decision", name.operation());
            byte[] reply;
            try { reply = sure(() -> journal(home).cancel(stream(home), epoch(home), name, out.toByteArray())).reply(); }
            catch (JournalError error) { return ended(home, error.getMessage()); }
            steps.at("after-decision", name.operation());
            Outcome conflict = tell(OTHER_REFUSED);
            return conflict != null ? conflict : refusal(reply);
        }

        Outcome refusal(byte[] stored) {
            Map<byte[], String> reasons = new TreeMap<>(Arrays::compareUnsigned);
            try {
                ByteBuffer in = ByteBuffer.wrap(stored);
                if (in.get() != REFUSED[0]) throw new JournalError("CORRUPT_JOURNAL");
                while (in.hasRemaining()) reasons.put(EventSourcedJournalV2.item(in), new String(EventSourcedJournalV2.item(in), StandardCharsets.UTF_8));
            } catch (BufferUnderflowException error) { throw new JournalError("CORRUPT_JOURNAL", error); }
            List<Reply> replies = new ArrayList<>();
            List<Integer> refusals = new ArrayList<>();
            for (int i = 0; i < places.length; i++) {
                String reason = reasons.get(stream(i));
                replies.add(new Reply(Status.REFUSED, null, 0, false, reason == null ? "" : reason));
                if (reason != null) refusals.add(i);
            }
            if (refusals.isEmpty()) throw new JournalError("CORRUPT_JOURNAL");
            return outcome(Status.REFUSED, refusals.get(0), replies.get(refusals.get(0)).detail(), replies, refusals);
        }
    }
}
