package dev.oreslang.runtime;
import java.util.Objects;
import java.util.function.Consumer;
/** Trusted context-owned physical output routing; not guest descriptor authority. */
final class BufferedStdioOutputs {
    enum Endpoint { OUT, ERR, META }
    private final AsyncStdioLogs out, err, meta;
    BufferedStdioOutputs(AsyncStdioLogs out, AsyncStdioLogs err, AsyncStdioLogs dedicated) {
        this.out=Objects.requireNonNull(out);this.err=Objects.requireNonNull(err);
        if(out==err || dedicated==out)throw new IllegalArgumentException("output sinks must not alias stdout");
        this.meta=dedicated==null?err:dedicated;
    }
    AsyncStdioLogs queue(Endpoint endpoint) {
        return switch(endpoint) {case OUT->out;case ERR->err;case META->meta;};
    }
    void eachPhysical(Consumer<AsyncStdioLogs> action) {
        action.accept(out);action.accept(err);if(meta!=err)action.accept(meta);
    }
}
