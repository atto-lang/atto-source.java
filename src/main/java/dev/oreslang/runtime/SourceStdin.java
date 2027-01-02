package dev.oreslang.runtime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** One bounded line cursor per admitted input. No dedicated input worker. */
public final class SourceStdin {
    private static final int MAX_LINE = 65_536;
    private InputStream input;
    private Object streamOwner;
    private Reader reader;
    private byte[] data;
    private int start, end, scan;
    private boolean eof;
    private SourceTextTail.IoError failure;

    synchronized void bind(InputStream input) {
        if (this.input != null || reader != null || streamOwner != null)
            throw new IllegalStateException("stdin already bound");
        this.input = Objects.requireNonNull(input);
    }

    public synchronized void beginStream(Object task) {
        if (streamOwner != null || reader != null) throw new IllegalStateException("stdin already in use");
        streamOwner = Objects.requireNonNull(task);
    }

    public synchronized void endStream(Object task) {
        if (streamOwner != Objects.requireNonNull(task) || reader != null)
            throw new IllegalStateException("invalid stdin stream release");
        streamOwner = null;
    }

    public synchronized Reader beginRead(Object task) {
        Objects.requireNonNull(task);
        if (reader != null || streamOwner != null && streamOwner != task)
            throw new IllegalStateException("stdin already has a reader");
        if (data == null) data = new byte[MAX_LINE + 2];
        return reader = new Reader();
    }

    /** Null text with no error represents EOF. A null offer represents pending input. */
    public record Offer(String text, SourceTextTail.IoError error) {}

    public final class Reader implements AutoCloseable {
        private Offer ready;
        private int boundary;
        private Reader() {}

        public Offer poll() {
            synchronized (SourceStdin.this) {
                requireActive();
                if (ready != null) return ready;
                if (failure != null) return ready = new Offer(null, failure);
                try {
                    // Bound work per visit even when a pipe trickles one byte per read.
                    for (int round = 0; ; round++) {
                        while (scan < end && data[scan] != '\n') scan++;
                        int bytes = scan - start;
                        if (bytes > 0 && data[scan - 1] == '\r' && (scan < end || !eof)) bytes--;
                        if (bytes > MAX_LINE) throw new IOException("stdin line quota");
                        if (scan < end || eof) {
                            boolean exhausted = eof && scan == start && scan == end;
                            String text = exhausted ? null : StandardCharsets.UTF_8.newDecoder()
                                    .decode(ByteBuffer.wrap(data, start, bytes)).toString();
                            boundary = scan < end ? scan + 1 : scan;
                            return ready = new Offer(text, null);
                        }
                        if (round == 16 || !readReadyBytes()) return null;
                    }
                } catch (IOException ex) {
                    failure = new SourceTextTail.IoError(3, "Invalid or unreadable stdin line");
                    return ready = new Offer(null, failure);
                }
            }
        }

        private void requireActive() {
            if (reader != this) throw new IllegalStateException("stale stdin reader");
        }

        public Offer commit() {
            synchronized (SourceStdin.this) {
                requireActive();
                if (ready == null) throw new IllegalStateException("stdin read not ready");
                if (ready.error() == null) start = scan = boundary;
                reader = null;
                return ready;
            }
        }

        @Override public void close() {
            synchronized (SourceStdin.this) {
                if (reader == this) reader = null;
            }
        }
    }

    private boolean readReadyBytes() throws IOException {
        if (input == null) { eof = true; return true; }
        int available = input.available();
        if (available == 0) {
            if (input instanceof ByteArrayInputStream) { eof = true; return true; }
            if (input != System.in) throw new IOException("stdin requires a nonblocking host provider");
            // With no buffered bytes a pipe may be idle or at EOF.
            if (!PosixPipe.ready()) return false;
        }
        if (start > 0) {
            System.arraycopy(data, start, data, 0, end - start);
            end -= start;
            scan -= start;
            start = 0;
        }
        int count = input.read(data, end, Math.min(data.length - end, Math.max(1, Math.min(4096, available))));
        if (count == -1) eof = true;
        else end += count;
        return count != 0;
    }

    private static final class PosixPipe {
        private static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");
        private static final MethodHandle POLL = createPoll();
        private static MethodHandle createPoll() {
            if (!MAC && !System.getProperty("os.name", "").equals("Linux")) return null;
            var linker = Linker.nativeLinker();
            return linker.defaultLookup().find("poll").map(symbol -> linker.downcallHandle(symbol,
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            MAC ? ValueLayout.JAVA_INT : ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT))).orElse(null);
        }

        static boolean ready() throws IOException {
            if (POLL == null) throw new IOException("stdin poll unsupported");
            try (var arena = Arena.ofConfined()) {
                var fd = arena.allocate(8, 4);
                fd.set(ValueLayout.JAVA_INT, 0, 0);
                fd.set(ValueLayout.JAVA_SHORT, 4, (short) 1);
                int count = MAC ? (int) POLL.invokeExact(fd, 1, 0) : (int) POLL.invokeExact(fd, 1L, 0);
                if (count < 0) throw new IOException("stdin poll failed");
                return count > 0;
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable failure) {
                throw new IOException("stdin poll failed", failure);
            }
        }
    }
}
