package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The {@code state { }} fields of one source actor, held in its own 32-bit
 * native heap (atto-spec chapter 27 section 1).
 *
 * <p>Layout: one exact-size {@link ActorNativeArena.Region} with a little-endian
 * 8-byte cell per field in declaration order. An int or bool is its cell. A
 * String cell is {@code (byteLength << 1) | wide}, and its characters sit in
 * that field's own text region: one byte each, or two when {@code wide}.</p>
 *
 * <p>A text region is reused and replaced only by a larger one, because the
 * heap never reissues an actor offset: allocating on every write would use up
 * the 32-bit range of a long-lived actor.</p>
 *
 * <p>An actor that can be restarted also tracks its steps (atto-spec chapter 18,
 * "Commit"). The first write of a step copies the cells to a second region, and
 * a text field that changes moves to a second text region, so that {@link
 * #rollbackStep} finds the last committed values untouched. Both stay in this
 * heap and are reused by later steps.</p>
 *
 * <p>Not synchronized. {@link SealedActorStateRegion} serializes access, and the
 * heap itself refuses every access outside the owning actor's turn.</p>
 */
final class AttoSealedStateCells implements AutoCloseable {
    static final int MAX_TEXT_CHARS = 65_536;
    private static final int MIN_TEXT_BYTES = 16;

    private final int maxTextChars;

    private final ActorNativeArena heap;
    private final ActorNativeArena.Region cells;
    private final ActorNativeArena.Region[] text;
    /** The committed cells of a step that has written; null until steps are tracked. */
    private ActorNativeArena.Region committed;
    /** By field: the committed text that the running step has replaced. */
    private ActorNativeArena.Region[] committedText;
    /** By field: a text region that holds nothing, for the next step that writes the field. */
    private ActorNativeArena.Region[] spareText;
    private boolean stepWrote;

    /** Each value is a Long, Boolean, String or byte[]. Leaves nothing charged if it throws. */
    AttoSealedStateCells(ActorNativeArena heap, Object[] initial) {
        this(heap, initial, MAX_TEXT_CHARS);
    }

    AttoSealedStateCells(ActorNativeArena heap, Object[] initial, int maxTextChars) {
        this.maxTextChars = maxTextChars;
        this.heap = Objects.requireNonNull(heap, "actor heap");
        this.cells = heap.region(Math.multiplyExact(initial.length, Long.BYTES));
        this.text = new ActorNativeArena.Region[initial.length];
        int[] all = new int[initial.length];
        for (int i = 0; i < all.length; i++) all[i] = i;
        try {
            store(all, initial);
        } catch (RuntimeException | Error failure) {
            close(cells, failure);
            throw failure;
        }
    }

    long readInt(int field) { return cells.readLong(field * Long.BYTES); }
    boolean readBool(int field) { return readInt(field) != 0; }
    /** One int or bool field, without the staging that text needs. */
    void writeInt(int field, long value) {
        beforeWrite();
        cells.writeLong(field * Long.BYTES, value);
    }

    /** From now on {@link #rollbackStep} undoes every write since the last {@link #commitStep}. */
    void trackSteps() {
        if (committed != null) return;
        committedText = new ActorNativeArena.Region[text.length];
        spareText = new ActorNativeArena.Region[text.length];
        committed = heap.region(cells.capacity());
    }

    private void beforeWrite() {
        if (committed == null || stepWrote) return;
        for (int at = 0; at < cells.capacity(); at += Long.BYTES) committed.writeLong(at, cells.readLong(at));
        stepWrote = true;
    }

    /** Whether the running step has written anything. */
    boolean stepChanged() { return stepWrote; }

    void commitStep() {
        if (!stepWrote) return;
        stepWrote = false;
        for (int i = 0; i < text.length; i++) {
            if (committedText[i] == null) continue;
            spareText[i] = committedText[i];
            committedText[i] = null;
        }
    }

    void rollbackStep() {
        if (!stepWrote) return;
        for (int at = 0; at < cells.capacity(); at += Long.BYTES) cells.writeLong(at, committed.readLong(at));
        for (int i = 0; i < text.length; i++) {
            if (committedText[i] == null) continue;
            spareText[i] = text[i];
            text[i] = committedText[i];
            committedText[i] = null;
        }
        stepWrote = false;
    }

    /** Whether the field's current region holds text that the running step must not overwrite. */
    private boolean keepsCommittedText(int field) {
        return committed != null && text[field] != null && committedText[field] == null;
    }

    /** What {@link #store} kept for a {@code byte[]}. */
    byte[] readBytes(int field) {
        byte[] bytes = new byte[Math.toIntExact(readInt(field) >>> 1)];
        if (bytes.length != 0) text[field].readBytes(0, bytes);
        return bytes;
    }

    String readText(int field) {
        long cell = readInt(field);
        byte[] bytes = new byte[Math.toIntExact(cell >>> 1)];
        if (bytes.length == 0) return "";
        text[field].readBytes(0, bytes);
        if ((cell & 1) == 0) return new String(bytes, StandardCharsets.ISO_8859_1);
        // Not a charset decoder: that would replace an unpaired surrogate.
        char[] chars = new char[bytes.length / Character.BYTES];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().get(chars);
        return new String(chars);
    }

    /**
     * Stores all values or none: every allocation, the only step that can be
     * refused, happens before the first byte changes. Fields must be distinct.
     */
    void store(int[] fields, Object[] values) {
        cells.assertWritable();
        byte[][] encoded = new byte[values.length][];
        long[] words = new long[values.length];
        ActorNativeArena.Region[] grown = new ActorNativeArena.Region[values.length];
        try {
            for (int i = 0; i < values.length; i++) {
                switch (values[i]) {
                    case Long number -> words[i] = number;
                    case Boolean flag -> words[i] = flag ? 1 : 0;
                    case byte[] raw -> {
                        encoded[i] = raw;
                        words[i] = (long) raw.length << 1;
                        grown[i] = grownFor(raw.length, fields[i]);
                    }
                    case String string -> {
                        if (string.length() > maxTextChars) {
                            throw new IllegalArgumentException("actor state String exceeds its field bound");
                        }
                        byte[] narrow = string.getBytes(StandardCharsets.ISO_8859_1);
                        // Comparing the round trip is much faster than testing each character.
                        boolean wide = !new String(narrow, StandardCharsets.ISO_8859_1).equals(string);
                        encoded[i] = wide ? twoBytesEach(string) : narrow;
                        words[i] = ((long) encoded[i].length << 1) | (wide ? 1 : 0);
                        grown[i] = grownFor(encoded[i].length, fields[i]);
                    }
                    default -> throw new IllegalArgumentException("sealed state holds only int, bool or String");
                }
            }
        } catch (RuntimeException | Error failure) {
            for (ActorNativeArena.Region region : grown) if (region != null) close(region, failure);
            throw failure;
        }
        beforeWrite();
        for (int i = 0; i < values.length; i++) {
            ActorNativeArena.Region replaced = grown[i];
            if (encoded[i] != null && encoded[i].length != 0 && keepsCommittedText(fields[i])) {
                ActorNativeArena.Region spare = spareText[fields[i]];
                committedText[fields[i]] = text[fields[i]];
                spareText[fields[i]] = null;
                text[fields[i]] = replaced != null ? replaced : spare;
                grown[i] = replaced != null ? spare : null;
            } else if (replaced != null) {
                grown[i] = text[fields[i]];
                text[fields[i]] = replaced;
            }
            if (encoded[i] != null && encoded[i].length != 0) text[fields[i]].writeBytes(0, encoded[i]);
            cells.writeLong(fields[i] * Long.BYTES, words[i]);
        }
        // Only the outgrown regions are left here; closing one wipes it.
        for (ActorNativeArena.Region outgrown : grown) if (outgrown != null) outgrown.close();
    }

    /** A larger region for the field, or null when its current one is large enough. */
    private ActorNativeArena.Region grownFor(int bytes, int field) {
        ActorNativeArena.Region current = keepsCommittedText(field) ? spareText[field] : text[field];
        return bytes > (current == null ? 0 : current.capacity()) ? heap.region(capacityFor(bytes)) : null;
    }

    private static byte[] twoBytesEach(String value) {
        byte[] bytes = new byte[value.length() * Character.BYTES];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().put(value);
        return bytes;
    }

    private static int capacityFor(int bytes) {
        return bytes <= MIN_TEXT_BYTES ? MIN_TEXT_BYTES : Integer.highestOneBit(bytes - 1) << 1;
    }

    private static void close(ActorNativeArena.Region region, Throwable failure) {
        try {
            region.close();
        } catch (RuntimeException | Error cleanup) {
            if (cleanup != failure) failure.addSuppressed(cleanup);
        }
    }

    boolean closed() { return cells.closed(); }

    /** Wipes, frees and refunds every region. Owning turn only, unless the heap already did it. */
    @Override public void close() {
        for (ActorNativeArena.Region[] regions : new ActorNativeArena.Region[][] {text, committedText, spareText}) {
            if (regions == null) continue;
            for (ActorNativeArena.Region region : regions) if (region != null && !region.closed()) region.close();
        }
        if (committed != null && !committed.closed()) committed.close();
        if (!cells.closed()) cells.close();
    }
}
