package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PolicyCombinationReadinessTest {
    private static ChannelRuntime.PolicyCombinationProbe probe(ChannelRuntime.Channel<Long> a,
            ChannelRuntime.Channel<Long> b) {
        return new ChannelRuntime.PolicyCombinationProbe(List.of(a.output(),b.output()),2,
                new ReadyPolicyState.Config(0,0,0,0,0),4,true);
    }

    @Test void readinessIsNonConsumingAndRevalidated() {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        var p=probe(a,b);
        var wake=p.awaitReadiness();
        assertFalse(wake.isDone());assertEquals(1,a.pendingRegistrations());
        assertTrue(a.tryWrite(1L));assertFalse(wake.isDone());
        assertTrue(b.tryWrite(2L));assertTrue(wake.isDone());wake.join();
        assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
        assertEquals(1,a.size());assertEquals(1,b.size());
        assertEquals(1L,a.tryRead().orElseThrow());
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.MISS,p.tryRead(0).kind());
        var next=p.awaitReadiness();assertFalse(next.isDone());
        assertTrue(a.tryWrite(3L));next.join();
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,p.tryRead(0).kind());
    }

    @Test void cancellationClosureAndQuotaShareExistingCoordinator() {
        var a=new ChannelRuntime.Channel<Long>(1,1);var b=new ChannelRuntime.Channel<Long>(1,1);
        var p=probe(a,b);var wake=p.awaitReadiness();
        assertEquals(1,a.pendingRegistrations());assertEquals(1,b.pendingRegistrations());
        assertThrows(RuntimeException.class,()->p.awaitReadiness().join());
        assertThrows(RuntimeException.class,()->a.readAsync().join());
        assertEquals(1,a.pendingRegistrations());assertTrue(wake.cancel(false));
        assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
        var terminal=p.awaitReadiness();b.close();terminal.join();
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.EXHAUSTED,p.tryRead(0).kind());
        assertEquals(0,a.pendingRegistrations());
        var c=new ChannelRuntime.Channel<Long>(1);var d=new ChannelRuntime.Channel<Long>(1);
        var q=probe(c,d);var failure=q.awaitReadiness();d.close(new IllegalStateException("closed"));
        failure.join();assertThrows(RuntimeException.class,()->q.tryRead(0));
    }

    @Test void registrationAgainstConcurrentWriteCannotLoseWake() throws Exception {
        var executor=Executors.newSingleThreadExecutor();
        try{
            for(int i=0;i<256;i++){
                var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
                var p=probe(a,b);assertTrue(a.tryWrite(1L));
                var offered=executor.submit(()->b.tryWrite(2L));
                var wake=p.awaitReadiness();
                assertTrue(offered.get(5,TimeUnit.SECONDS));
                assertTrue(wake.isDone());wake.join();
                assertEquals(1,a.size());assertEquals(1,b.size());
                assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
            }
        }finally{executor.shutdownNow();}
    }

    @Test void callbackPublicationOutsideCoordinator() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
        var p=probe(a,b);var wake=p.awaitReadiness();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var executor=Executors.newSingleThreadExecutor();
        try{
            wake.whenCompleteRuntime((v,e)->{
                entered.countDown();
                try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("timeout");}
                catch(InterruptedException x){Thread.currentThread().interrupt();throw new AssertionError(x);}
            });
            assertTrue(a.tryWrite(1L));
            var write=executor.submit(()->b.tryWrite(2L));
            try{
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,p.tryRead(0).kind());
                assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
            }finally{release.countDown();}
            assertTrue(write.get(5,TimeUnit.SECONDS));
        }finally{release.countDown();executor.shutdownNow();}
    }
}
