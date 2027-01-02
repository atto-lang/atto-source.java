package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;

/**
 * Registered std.fs regular-file cursor. Initial and live records share a
 * decoder so a partial UTF-8 scalar at the snapshot boundary is never lost.
 * A read offer advances the logical cursor only when a selector commits it.
 */
public final class SourceTextTail implements AutoCloseable {
    static final int MAX_LINE = 65_536, MAX_RETAINED = 16 * 1024 * 1024;
    public record IoError(long code, String message) {}
    private record Line(String text, int bytes, int boundary) {}

    private final OresContext context;
    private final Path path;
    private final Object fileKey;
    private final FileChannel file;
    private final byte[] buffer = new byte[MAX_LINE + 2];
    private long offset;
    private int start, scan, end;
    private List<String> initial = List.of();
    private Reservation active;
    private Object planOwner;
    private boolean closed;

    private SourceTextTail(OresContext context, Path path, Object key, FileChannel file) {
        this.context = context;
        this.path = path;
        this.fileKey = key;
        this.file = file;
    }

    public static SourceTextTail open(OresContext context, String rawPath, long window) throws IOException {
        if (window < 1 || window > 10_000) throw new IllegalArgumentException("Invalid tail window");
        Path path = NativeIo.authorizeRegularReadFile(context, rawPath, "fs.open_text_tail");
        Object key = identity(path);
        FileChannel file = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        boolean registered = false;
        try {
            var tail = new SourceTextTail(context, path, key, file);
            tail.seed((int) window);
            try {
                context.nativeIo().register(tail);
            } catch (Exception e) {
                throw new IOException("Cannot register tail", e);
            }
            registered = true;
            return tail;
        } finally {
            if (!registered) file.close();
        }
    }

    private static Object identity(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.fileKey() == null) {
            throw new IOException("Expected an identifiable regular file");
        }
        return attributes.fileKey();
    }

    private long length() throws IOException {
        if (!Objects.equals(fileKey, identity(path))) throw new IOException("Tail file replaced");
        long size = file.size();
        if (size < offset) throw new IOException("Tail file truncated");
        return size;
    }

    private void seed(int window) throws IOException {
        long limit = length();
        var lines = new ArrayDeque<Line>(window);
        int retained = 0;
        while (true) {
            Line line = frame();
            if (line == null) {
                if (offset == limit) break;
                if (Thread.currentThread().isInterrupted()) throw new IOException("Tail cancelled");
                readChunk(limit);
                continue;
            }
            if (lines.size() == window) retained -= lines.removeFirst().bytes();
            if (line.bytes() > MAX_RETAINED - retained) throw new IOException("Tail snapshot exceeds quota");
            lines.addLast(line);
            retained += line.bytes();
            start = scan = line.boundary();
        }
        length();
        initial = lines.stream().map(Line::text).toList();
    }

    private void readChunk(long limit) throws IOException {
        if (start > 0) {
            System.arraycopy(buffer, start, buffer, 0, end - start);
            end -= start;
            scan -= start;
            start = 0;
        }
        int length = (int) Math.min(Math.min(4096, buffer.length - end), limit - offset);
        int n = file.read(ByteBuffer.wrap(buffer, end, length), offset);
        if (n <= 0) throw new IOException("Tail file shortened during read");
        end += n;
        offset += n;
    }

    private Line frame() throws IOException {
        while (scan < end && buffer[scan] != '\n') scan++;
        int bytes = scan - start;
        if (bytes > 0 && buffer[scan - 1] == '\r') bytes--;
        if (bytes > MAX_LINE) throw new IOException("Tail line exceeds quota");
        if (scan == end) return null;
        var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buffer, start, bytes));
        return new Line(text.toString(), bytes, scan + 1);
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Closed text tail");
    }

    public synchronized long initialCount() { requireOpen(); return initial.size(); }
    public synchronized String initialAt(long index) { requireOpen(); return initial.get(Math.toIntExact(index)); }
    public synchronized void releaseInitial() { requireOpen(); initial = List.of(); }

    /** Poll once on a carrier. Null means no complete line as of this snapshot. */
    public synchronized Reservation poll() throws IOException {
        if (planOwner != null) throw new IllegalStateException("Tail is retained by a select plan");
        return pollOwned();
    }

    /** Inert plan authority, separate from the reversible line reservation. */
    public synchronized void retainPlan(Object owner) {
        requireOpen();
        if (planOwner != null || active != null) throw new IllegalStateException("Tail is already in use");
        planOwner = java.util.Objects.requireNonNull(owner);
    }

    public synchronized void releasePlan(Object owner) {
        if (closed && planOwner == null) return;
        if (planOwner != owner || active != null) throw new IllegalStateException("Invalid tail plan release");
        planOwner = null;
    }

    public synchronized Reservation pollPlan(Object owner) throws IOException {
        if (planOwner != owner || owner == null) throw new IllegalStateException("Invalid tail plan owner");
        return pollOwned();
    }

    private Reservation pollOwned() throws IOException {
        requireOpen();
        if (active != null) throw new IllegalStateException("Tail has an outstanding read");
        long limit = length();
        Line line;
        while ((line = frame()) == null) {
            if (offset == limit) return null;
            readChunk(limit);
        }
        return active = new Reservation(line);
    }

    public final class Reservation implements AutoCloseable {
        private final Line line;
        private Reservation(Line line) { this.line = line; }

        public String commit() {
            synchronized (SourceTextTail.this) {
                requireOpen();
                if (active != this) throw new IllegalStateException("Stale tail reservation");
                start = scan = line.boundary();
                active = null;
                return line.text();
            }
        }

        @Override public void close() {
            synchronized (SourceTextTail.this) {
                if (active == this) active = null;
            }
        }
    }

    public synchronized boolean retire() throws IOException {
        if (closed || active != null || planOwner != null) return false;
        close();
        return true;
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        active = null;
        planOwner = null;
        initial = List.of();
        try { file.close(); }
        finally { context.nativeIo().unregister(this); }
    }
}
