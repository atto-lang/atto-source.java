package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PolicyCombinationProbeTest {
    private static ReadyPolicyState.Config config(long rate,long period,long limit) {
        return new ReadyPolicyState.Config(rate,period,0,0,limit);
    }
    private static ChannelRuntime.PolicyCombinationProbe probe(
            List<ChannelRuntime.Channel<Long>> channels,int quorum,ReadyPolicyState.Config cfg) {
        return new ChannelRuntime.PolicyCombinationProbe(channels.stream().map(c->c.output()).toList(),quorum,cfg,4);
    }
    @Test void partialAndTerminalGroupsNeverConsume() {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        var p=probe(List.of(a,b),2,config(0,0,1));
        a.tryWrite(11L);
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.MISS,p.tryRead(0).kind());
        assertEquals(1,a.size());
        b.close();
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.EXHAUSTED,p.tryRead(0).kind());
        assertEquals(1,a.size());assertEquals(0,a.pendingRegistrations());
        assertThrows(IllegalArgumentException.class,()->probe(List.of(a,a),2,config(0,0,0)));
    }
    @Test void deferredWriterAdmissionAfterGroupCharge() {
        var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
        var p=probe(List.of(a,b),2,config(0,0,1));
        assertTrue(a.tryWrite(1L));assertTrue(b.tryWrite(2L));
        var pending=a.writeAsync(3L);
        assertFalse(pending.isDone());
        var r=p.tryRead(0);
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,r.kind());
        assertEquals(List.of(new ChannelRuntime.PolicyCombinationProbe.Item(0,1),
                             new ChannelRuntime.PolicyCombinationProbe.Item(1,2)),r.values());
        assertTrue(pending.isDone());pending.join();
        assertEquals(1,a.size());assertEquals(0,b.size());
        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.EXHAUSTED,p.tryRead(0).kind());
        assertEquals(3L,a.tryRead().orElseThrow());
    }
    @Test void exceptionalCloseIsNotAQuorumPayload() {
        var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
        var p=probe(List.of(a,b),2,config(0,0,1));
        a.tryWrite(1L);b.close(new IllegalStateException("terminal"));
        assertThrows(RuntimeException.class,()->p.tryRead(0));
        assertEquals(1,a.size());
    }
    @Test void boundedQuorumOracle() {
        long transitions=0,traces=0;
        for(int need=1;need<=3;need++)for(int seq=0;seq<32768;seq++){
            var channels=List.of(new ChannelRuntime.Channel<Long>(2),new ChannelRuntime.Channel<Long>(2),
                                 new ChannelRuntime.Channel<Long>(2));
            var queues=List.of(new ArrayDeque<Long>(),new ArrayDeque<Long>(),new ArrayDeque<Long>());
            var p=probe(channels,need,config(1,2,2));
            boolean[] closed={false,false,false};
            long now=0,last=-2;int count=0,digits=seq;
            for(int j=0;j<5;j++,digits/=8){
                int action=digits%8;
                if(action==0)now++;
                else if(action<=3){
                    int i=action-1;long v=3L*j+i;
                    boolean ok=!closed[i]&&queues.get(i).size()<2;
                    if(!closed[i])assertEquals(ok,channels.get(i).tryWrite(v));
                    if(ok)queues.get(i).add(v);
                }else if(action<=6){
                    int i=action-4;if(!closed[i])channels.get(i).close();closed[i]=true;
                }else{
                    var chosen=new java.util.ArrayList<Integer>();int possible=0;
                    for(int i=0;i<3;i++){
                        var q=queues.get(i);if(!q.isEmpty()||!closed[i])possible++;
                        if(!q.isEmpty()&&chosen.size()<need)chosen.add(i);
                    }
                    var r=p.tryRead(now);
                    if(count==2)assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.EXHAUSTED,r.kind());
                    else if(now-last<2){
                        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.MISS,r.kind());
                        assertEquals(last+2,r.nextTick());
                    }else if(chosen.size()<need)assertEquals(possible<need?
                        ChannelRuntime.PolicyCombinationProbe.Kind.EXHAUSTED:ChannelRuntime.PolicyCombinationProbe.Kind.MISS,r.kind());
                    else{
                        assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,r.kind());
                        assertEquals(need,r.values().size());
                        for(int k=0;k<need;k++){
                            int i=chosen.get(k);assertEquals(i,r.values().get(k).index());
                            assertEquals(queues.get(i).remove().longValue(),r.values().get(k).value());
                        }
                        last=now;count++;
                    }
                }
                for(int i=0;i<3;i++){
                    assertEquals(queues.get(i).size(),channels.get(i).size());
                    assertEquals(0,channels.get(i).pendingRegistrations());
                }
                transitions++;
            }
            traces++;
        }
        assertEquals(98304,traces);assertEquals(491520,transitions);
    }
    @Test void serializedCarrierMigrationRetainsPublicationAuthority() throws Exception {
        var a=new ChannelRuntime.Channel<Long>(1);var b=new ChannelRuntime.Channel<Long>(1);
        var p=new ChannelRuntime.PolicyCombinationProbe(List.of(a.output(),b.output()),2,config(0,0,0),4,true);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        try {
            assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.MISS,
                executor.submit(()->p.tryRead(0)).get(5,java.util.concurrent.TimeUnit.SECONDS).kind());
            assertTrue(a.tryWrite(1L));assertTrue(b.tryWrite(2L));
            var writer=a.writeAsync(3L);
            var reentry=new java.util.concurrent.atomic.AtomicBoolean();
            writer.whenCompleteRuntime((v,e)->{
                try { p.tryRead(0); } catch(IllegalStateException expected){reentry.set(true);}
                entered.countDown();
                try {
                    if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("release timeout");
                }catch(InterruptedException x){Thread.currentThread().interrupt();throw new AssertionError(x);}
            });
            var result=executor.submit(()->p.tryRead(0));
            try{
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class,()->p.tryRead(0));
            }finally{release.countDown();}
            assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,result.get(5,java.util.concurrent.TimeUnit.SECONDS).kind());
            assertTrue(reentry.get());
            assertTrue(b.tryWrite(4L));
            assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.VALUE,p.tryRead(1).kind());
            assertThrows(IllegalArgumentException.class,()->p.tryRead(0));
            assertEquals(ChannelRuntime.PolicyCombinationProbe.Kind.MISS,p.tryRead(1).kind());
            var affine=probe(List.of(a,b),2,config(0,0,0));
            assertThrows(java.util.concurrent.ExecutionException.class,()->executor.submit(()->affine.tryRead(0)).get(5,java.util.concurrent.TimeUnit.SECONDS));
        }finally{release.countDown();executor.shutdownNow();}
    }
}
