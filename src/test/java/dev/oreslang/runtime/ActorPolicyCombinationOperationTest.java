package dev.oreslang.runtime;

import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ActorPolicyCombinationOperationTest {
    @Test void realActorReceiveResumesGroupsThroughSharedTimerAndKeepsPermit() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        var armed=new CountDownLatch(1);var done=new CountDownLatch(1);
        var results=new ArrayList<Long>();
        var operation=new AtomicReference<OresFuture<Void>>();
        try(var runtime=new ActorRuntime();var timers=new OresTimers()){
            var actor=runtime.<String>spawnShared(()->(message,ctx)->{
                if(message.equals("start")){
                    operation.set(ActorPolicyCombinationOperation.start(runtime,List.of(a.output(),b.output()),2,
                            new ReadyPolicyState.Config(1,250_000_000L,0,0,0),4,timers,2,group->{
                        assertTrue(runtime.currentThreadOwnsActorExecutionLease());
                        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,group.kind());
                        results.add(group.values().stream().mapToLong(ChannelRuntime.PolicyCombinationProbe.Item::value).sum());
                    }));
                    armed.countDown();
                }else{
                    assertEquals(List.of(20L,22L),results);
                    assertTrue(operation.get().isDone());
                    done.countDown();
                }
            });
            actor.send("start");assertTrue(armed.await(5,TimeUnit.SECONDS));
            assertEquals(1,a.pendingRegistrations());assertEquals(1,b.pendingRegistrations());
            actor.send("after");
            assertTrue(a.tryWrite(9L)&&a.tryWrite(10L)&&b.tryWrite(11L)&&b.tryWrite(12L));
            assertTrue(done.await(5,TimeUnit.SECONDS));
            assertEquals(0,a.size());assertEquals(0,b.size());
            assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
            actor.stop();assertTrue(actor.awaitTermination(5,TimeUnit.SECONDS));
        }
    }

    @Test void stopDetachesPendingRoundWithoutRunningResultOrConsuming() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
        var armed=new CountDownLatch(1);var runs=new AtomicInteger();
        var completion=new AtomicReference<OresFuture<Void>>();
        try(var runtime=new ActorRuntime();var timers=new OresTimers()){
            var actor=runtime.<String>spawnShared(()->(message,ctx)->{
                completion.set(ActorPolicyCombinationOperation.start(runtime,List.of(a.output(),b.output()),2,
                        new ReadyPolicyState.Config(0,0,0,0,0),2,timers,1,group->runs.incrementAndGet()));
                armed.countDown();
            });
            actor.send("start");assertTrue(armed.await(5,TimeUnit.SECONDS));
            assertEquals(1,a.pendingRegistrations());assertEquals(1,b.pendingRegistrations());
            actor.stop();assertTrue(actor.awaitTermination(5,TimeUnit.SECONDS));
            assertTrue(completion.get().isCancelled());
            assertEquals(0,a.pendingRegistrations());assertEquals(0,b.pendingRegistrations());
            assertTrue(a.tryWrite(20L)&&b.tryWrite(22L));
            assertEquals(0,runs.get());assertEquals(1,a.size());assertEquals(1,b.size());
        }
    }
}
