import dev.oreslang.runtime.OresAsyncTrace;
import java.lang.reflect.Field;
import java.util.Locale;

public final class AsyncTraceBoundedAudit {
    private static void require(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    private static OresAsyncTrace.SourceSite site(int line) {
        return new OresAsyncTrace.SourceSite("audit.atto", line, 1, "7");
    }
    public static void main(String[] args) throws Exception {
        var frame = new OresAsyncTrace.Frame("walk", site(1));
        var trace = OresAsyncTrace.root(frame);
        for (int i = 0; i < 100_000; i++) trace.tailAwait(frame, site(2));
        require(trace.retainedEventCount() == 1, "tail compression");
        require(trace.render().contains("repeated 100000 times"), "tail count");
        var failure = new IllegalStateException("original");
        require(OresAsyncTrace.attach(failure, trace) == failure, "failure identity");
        var snapshot = (OresAsyncTrace.LogicalAsyncStackTrace) failure.getSuppressed()[0];
        String before = snapshot.logicalTrace();
        for (int i = 0; i < 400; i++) trace.awaitAt(site(i + 3));
        require(trace.retainedEventCount() == 96, "bounded history");
        require(trace.elidedEvents() == 305, "evicted record count");
        require(snapshot.logicalTrace().equals(before), "immutable snapshot");
        OresAsyncTrace.attach(failure, trace);
        require(failure.getSuppressed().length == 1, "identity dedup");
        for (Field f : snapshot.getClass().getDeclaredFields())
            require(f.getType() != OresAsyncTrace.Trace.class, "snapshot retains live trace");
        Field elided = trace.getClass().getDeclaredField("elidedEvents");
        elided.setAccessible(true);
        elided.setLong(trace, Long.MAX_VALUE - 1);
        trace.awaitAt(site(501));
        trace.awaitAt(site(502));
        require(trace.elidedEvents() == Long.MAX_VALUE, "saturating eviction");
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            trace.boundary(OresAsyncTrace.BoundaryKind.IO_COMPLETION, site(503));
            require(trace.render().contains("io-completion"), "locale invariant text");
            require(trace.toJavaStackTrace()[1].getMethodName().equals("<io-completion>"),
                    "locale invariant stack element");
        } finally { Locale.setDefault(previous); }
        for (int i = 0; i < 100; i++) {
            OresAsyncTrace.attach(failure, OresAsyncTrace.root(
                    new OresAsyncTrace.Frame("parent" + i, site(1))));
        }
        int retained = 0, markers = 0;
        long discarded = 0;
        for (Throwable t : failure.getSuppressed()) {
            if (t instanceof OresAsyncTrace.LogicalAsyncStackTrace) retained++;
            if (t instanceof OresAsyncTrace.LogicalAsyncTraceElision e) {
                markers++; discarded = e.elidedTraces();
            }
        }
        require(retained == 32 && markers == 1 && discarded == 69, "causal attachment cap");
        System.out.println("ATTO_ASYNC_TRACE_AUDIT_PASS compression=100000 cap=96 attachments=32");
    }
}
