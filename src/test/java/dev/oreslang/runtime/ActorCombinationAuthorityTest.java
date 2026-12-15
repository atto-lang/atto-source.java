package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ActorCombinationAuthorityTest {
    private static ChannelRuntime.PolicyCombinationProbe probe(ChannelRuntime.Channel<Long> a, ChannelRuntime.Channel<Long> b) {
        return new ChannelRuntime.PolicyCombinationProbe(List.of(a.output(),b.output()),2,new ReadyPolicyState.Config(0,0,0,0,0),2,true);
    }

    @Test void staleAndForeignReceiveCannotCommit() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        assertTrue(a.tryWrite(20L)&&b.tryWrite(22L));
        var p=probe(a,b);var saved=new AtomicReference<ActorRuntime.CombinationTurnAuthority>();
        var captured=new CountDownLatch(1);var verified=new CountDownLatch(1);
        try(var runtime=new ActorRuntime()){
            var actor=runtime.<String>spawnShared(()->(message,ctx)->{
                if(message.equals("capture")){
                    saved.set(runtime.captureCombinationTurnAuthority());captured.countDown();
                }else{
                    assertThrows(IllegalStateException.class,()->p.tryRead(0,saved.get()));
                    assertEquals(1,a.size());assertEquals(1,b.size());
                    var fresh=runtime.captureCombinationTurnAuthority();
                    assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,p.tryRead(0,fresh).kind());
                    verified.countDown();
                }
            });
            actor.send("capture");assertTrue(captured.await(5,TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class,()->p.tryRead(0,saved.get()));
            actor.send("verify");assertTrue(verified.await(5,TimeUnit.SECONDS));
            actor.stop();assertTrue(actor.awaitTermination(5,TimeUnit.SECONDS));
        }
    }

    @Test void stopWinsBeforeCommitWithoutConsuming() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        assertTrue(a.tryWrite(20L)&&b.tryWrite(22L));var p=probe(a,b);
        var captured=new CountDownLatch(1);var release=new CountDownLatch(1);var denied=new CountDownLatch(1);
        try(var runtime=new ActorRuntime()){
            var actor=runtime.<String>spawnShared(()->(message,ctx)->{
                var authority=runtime.captureCombinationTurnAuthority();captured.countDown();
                try{assertTrue(release.await(5,TimeUnit.SECONDS));}catch(InterruptedException e){throw new AssertionError(e);}
                assertThrows(CancellationException.class,()->p.tryRead(0,authority));denied.countDown();
            });
            actor.send("start");assertTrue(captured.await(5,TimeUnit.SECONDS));
            try{assertTrue(runtime.cancel(actor));}finally{release.countDown();}
            assertTrue(denied.await(5,TimeUnit.SECONDS));assertTrue(actor.awaitTermination(5,TimeUnit.SECONDS));
            assertEquals(1,a.size());assertEquals(1,b.size());
        }
    }

    @Test void committedPublicationDoesNotHoldLifecycleMonitor() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
        assertTrue(a.tryWrite(20L)&&b.tryWrite(22L));var p=probe(a,b);
        var writer=a.writeAsync(99L);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        writer.whenCompleteRuntime((v,e)->{
            entered.countDown();
            try{assertTrue(release.await(5,TimeUnit.SECONDS));}catch(InterruptedException ex){throw new AssertionError(ex);}
        });
        var stopped=new CountDownLatch(1);
        try(var runtime=new ActorRuntime()){
            var actor=runtime.<String>spawnShared(()->(message,ctx)->{
                var authority=runtime.captureCombinationTurnAuthority();
                assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,p.tryRead(0,authority).kind());
            });
            actor.send("start");assertTrue(entered.await(5,TimeUnit.SECONDS));
            var executor=Executors.newSingleThreadExecutor();
            try{
                executor.submit(()->{assertTrue(runtime.cancel(actor));stopped.countDown();});
                assertTrue(stopped.await(5,TimeUnit.SECONDS),"structured STOP admission cannot wait for lifecycle-held callback");
                assertEquals(1,a.size());assertEquals(0,b.size());
            }finally{release.countDown();executor.shutdownNow();}
            assertTrue(actor.awaitTermination(5,TimeUnit.SECONDS));
        }
    }
}
