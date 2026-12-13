package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.channels.Channel;
import java.util.Objects;

/**
 * Trusted synchronous NIO close adapter. Enroll before publishing a channel
 * to an actor; the caller retains ownership if enrollment fails.
 * The driver must separately join all outstanding reads, callbacks and
 * native loans before close. Not an automatic STOP close or OS unmap proof.
 */
final class ActorPhysicalChannelLease implements AutoCloseable {
    private final ActorRuntime runtime;
    private final ActorRuntime.ActorRef<?> owner;
    private final ActorPhysicalRetirementRegistry.Receipt receipt;
    private final Channel channel;
    private enum State { OPEN, CLOSING, RELEASED, FAILED }
    private State state = State.OPEN;
    private Throwable failure;

    private ActorPhysicalChannelLease(ActorRuntime runtime, ActorRuntime.ActorRef<?> owner,
            Channel channel) {
        this.runtime = Objects.requireNonNull(runtime);
        this.owner = Objects.requireNonNull(owner);
        this.channel = Objects.requireNonNull(channel);
        if (!channel.isOpen()) throw new IllegalArgumentException("channel not open");
        this.receipt = runtime.registerHostPhysicalResource(owner,
                ActorPhysicalRetirementRegistry.Kind.CHANNEL);
    }

    static ActorPhysicalChannelLease enroll(ActorRuntime runtime,
            ActorRuntime.ActorRef<?> owner, Channel channel) {
        return new ActorPhysicalChannelLease(runtime, owner, channel);
    }

    /**
     * A single trusted closer owns the transition. Concurrent/reentrant
     * callers must not infer settlement from a close still in progress.
     * Never hold the lease monitor when invoking a driver or ActorRuntime.
     */
    @Override public void close() throws IOException {
        // Deny an invalid caller before claiming the close transition or
        // mutating the driver. A valid host can still retry this OPEN lease.
        runtime.requirePhysicalResourceSettlementContext();
        synchronized (this) {
            if (state == State.RELEASED) return;
            if (state == State.CLOSING) throw new IOException("physical channel close in progress");
            if (state == State.FAILED) throw new IOException("prior physical channel close failed", failure);
            state = State.CLOSING;
        }
        try {
            channel.close();
            if (channel.isOpen()) throw new IOException("physical channel closure not confirmed");
        } catch (IOException | RuntimeException | Error ex) {
            synchronized (this) { failure = ex; state = State.FAILED; }
            try { runtime.settleHostPhysicalResource(owner, receipt, ex); }
            catch (RuntimeException | Error reportFailure) {
                if (reportFailure != ex) ex.addSuppressed(reportFailure);
            }
            throw ex;
        }
        // Physical closure is complete. Registry settlement may synchronously
        // notify DONE observers. Never invoke it with this monitor held.
        try {
            if (!runtime.settleHostPhysicalResource(owner, receipt, null))
                throw new IOException("physical channel receipt not accepted");
            synchronized (this) { state = State.RELEASED; }
        } catch (IOException | RuntimeException | Error ex) {
            synchronized (this) { failure = ex; state = State.FAILED; }
            throw ex;
        }
    }
}
