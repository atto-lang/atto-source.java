package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PolicyCombinationWaitTest {
    private static final ChannelRuntime.PolicyCombinationProbe.Kind MISS=ChannelRuntime.PolicyCombinationProbe.Kind.MISS;
    private static final ChannelRuntime.PolicyCombinationProbe.Kind VALUE=ChannelRuntime.PolicyCombinationProbe.Kind.VALUE;

    @Test void sharedTimerAndOwnerRescanAcrossCarriers() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        var executor=Executors.newSingleThreadExecutor();
        try(var timers=new OresTimers();
            var wait=new PolicyCombinationWait(List.of(a.output(),b.output()),2,
                new ReadyPolicyState.Config(1,250_000_000L,0,0,0),4,timers)){
            var first=executor.submit(wait::pump).get(5,TimeUnit.SECONDS);
            assertEquals(MISS,first.outcome().kind());assertFalse(first.readiness().isDone());
            assertTrue(a.tryWrite(9L));assertTrue(b.tryWrite(11L));
            first.readiness().get(5,TimeUnit.SECONDS);
            var group=wait.pump();assertEquals(VALUE,group.outcome().kind());
            assertEquals(20L,group.outcome().values().stream().mapToLong(ChannelRuntime.PolicyCombinationProbe.Item::value).sum());
            assertTrue(a.tryWrite(10L));assertTrue(b.tryWrite(12L));
            var delayed=executor.submit(wait::pump).get(5,TimeUnit.SECONDS);
            assertEquals(MISS,delayed.outcome().kind());
            assertTrue(delayed.outcome().nextTick()>=0);
            assertEquals(1,a.size());assertEquals(1,b.size());
            assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
            delayed.readiness().get(5,TimeUnit.SECONDS);
            var last=wait.pump();assertEquals(VALUE,last.outcome().kind());
            assertEquals(22L,last.outcome().values().stream().mapToLong(ChannelRuntime.PolicyCombinationProbe.Item::value).sum());
        }finally{executor.shutdownNow();}
    }

    @Test void closeDetachesPendingReadinessWithoutConsuming() {
        var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
        try(var timers=new OresTimers();
            var wait=new PolicyCombinationWait(List.of(a.output(),b.output()),2,
                new ReadyPolicyState.Config(0,0,0,0,0),2,timers)){
            var parked=wait.pump();
            assertEquals(1,a.pendingRegistrations());wait.close();
            assertTrue(parked.readiness().isCancelled());
            assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
            assertTrue(a.tryWrite(1L));assertTrue(b.tryWrite(2L));
            assertThrows(IllegalStateException.class,wait::pump);
            assertEquals(1,a.size());assertEquals(1,b.size());
        }
    }
}
