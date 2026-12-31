package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PolicyReadProbeTest {
    private static ReadyPolicyState.Config config(long rate,long period,long limit) {
        return new ReadyPolicyState.Config(rate,period,0,0,limit);
    }
    private static ChannelRuntime.PolicyReadProbe.Arm arm(ChannelRuntime.Channel<Long> c,
            ReadyPolicyState.Config cfg) {
        return new ChannelRuntime.PolicyReadProbe.Arm(c.output(),cfg,4);
    }
    @Test void rateBlockedReadPreservesMessageAndRetainsNoWaiter() {
        var c = new ChannelRuntime.Channel<Long>(2);
        var p = new ChannelRuntime.PolicyReadProbe(List.of(arm(c,config(1,10,2))));
        assertTrue(c.tryWrite(1L)); assertTrue(c.tryWrite(2L));
        assertEquals(1L,p.tryRead(0).value());
        var miss=p.tryRead(9);
        assertEquals(ChannelRuntime.PolicyReadProbe.Kind.MISS,miss.kind());
        assertEquals(10,miss.nextTick());
        assertEquals(1,c.size()); assertEquals(0,c.pendingRegistrations());
        assertEquals(2L,p.tryRead(10).value());
        assertEquals(ChannelRuntime.PolicyReadProbe.Kind.EXHAUSTED,p.tryRead(11).kind());
        assertEquals(0,c.pendingRegistrations());
    }
    @Test void sameConfigurationIsIndependentAndFair() {
        var a=new ChannelRuntime.Channel<Long>(2); var b=new ChannelRuntime.Channel<Long>(2);
        var p=new ChannelRuntime.PolicyReadProbe(List.of(arm(a,config(1,2,0)),arm(b,config(1,2,0))));
        a.tryWrite(1L); a.tryWrite(2L); b.tryWrite(3L);
        assertEquals(0,p.tryRead(0).index()); assertEquals(1,p.tryRead(0).index());
        assertEquals(ChannelRuntime.PolicyReadProbe.Kind.MISS,p.tryRead(1).kind());
        assertEquals(2L,p.tryRead(2).value());
        assertEquals(0,a.pendingRegistrations()); assertEquals(0,b.pendingRegistrations());
    }
    @Test void aliasAndBadClockFailClosed() {
        var c=new ChannelRuntime.Channel<Long>(2);
        assertThrows(IllegalArgumentException.class,()->new ChannelRuntime.PolicyReadProbe(
            List.of(arm(c,config(0,0,0)),arm(c,config(0,0,0)))));
        var p=new ChannelRuntime.PolicyReadProbe(List.of(arm(c,config(1,2,0))));
        c.tryWrite(1L);c.tryWrite(2L);
        assertEquals(1L,p.tryRead(Long.MAX_VALUE-1).value());
        assertThrows(IllegalArgumentException.class,()->p.tryRead(Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class,()->p.tryRead(0));
        assertEquals(1,c.size());assertEquals(0,c.pendingRegistrations());
    }
    @Test void competingOnceActivationsKeepLosingCredit() throws Exception {
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int race=0; race<128; race++) {
                var channel = new ChannelRuntime.Channel<Long>(2);
                assertTrue(channel.tryWrite(41L));
                var ready = new java.util.concurrent.CountDownLatch(2);
                var start = new java.util.concurrent.CountDownLatch(1);
                var done = new java.util.concurrent.CountDownLatch(2);
                var again = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.Callable<List<ChannelRuntime.PolicyReadProbe.Outcome>> drive = () -> {
                    var probe = new ChannelRuntime.PolicyReadProbe(List.of(arm(channel,config(0,0,1))));
                    ready.countDown();
                    if (!start.await(5,java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("start timeout");
                    var first = probe.tryRead(0);
                    done.countDown();
                    if (!again.await(5,java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("second read timeout");
                    return List.of(first,probe.tryRead(1));
                };
                var a = executor.submit(drive);
                var b = executor.submit(drive);
                try {
                    assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    start.countDown();
                    assertTrue(done.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertEquals(0,channel.size());
                    assertTrue(channel.tryWrite(42L));
                } finally {
                    start.countDown(); again.countDown();
                }
                var results = List.of(a.get(5,java.util.concurrent.TimeUnit.SECONDS),
                                      b.get(5,java.util.concurrent.TimeUnit.SECONDS));
                var kind = ChannelRuntime.PolicyReadProbe.Kind.VALUE;
                int winner = results.get(0).get(0).kind()==kind ? 0 : 1;
                var won = results.get(winner); var lost = results.get(1-winner);
                assertEquals(kind,won.get(0).kind());
                assertEquals(41L,won.get(0).value());
                assertEquals(ChannelRuntime.PolicyReadProbe.Kind.MISS,lost.get(0).kind());
                assertEquals(ChannelRuntime.PolicyReadProbe.Kind.EXHAUSTED,won.get(1).kind());
                assertEquals(kind,lost.get(1).kind());
                assertEquals(42L,lost.get(1).value());
                assertEquals(0,channel.size()); assertEquals(0,channel.pendingRegistrations());
            }
        } finally { executor.shutdownNow(); }
    }
    @Test void gracefulEofRetiresAndLeavesNoRegistration() {
        var c = new ChannelRuntime.Channel<Long>(2);
        var p = new ChannelRuntime.PolicyReadProbe(List.of(arm(c,config(0,0,1))));
        c.close();
        assertEquals(ChannelRuntime.PolicyReadProbe.Kind.EOF,p.tryRead(0).kind());
        assertEquals(ChannelRuntime.PolicyReadProbe.Kind.EXHAUSTED,p.tryRead(0).kind());
        assertEquals(0,c.pendingRegistrations());
    }
    @Test void boundedTwoArmOracle() {
        long transitions=0;
        for(int seq=0;seq<7776;seq++){
            var a=new ChannelRuntime.Channel<Long>(2);var b=new ChannelRuntime.Channel<Long>(2);
            var p=new ChannelRuntime.PolicyReadProbe(List.of(arm(a,config(1,2,2)),arm(b,config(1,2,2))));
            var qa=new ArrayDeque<Long>();var qb=new ArrayDeque<Long>();
            var channels=List.of(a,b);var queues=List.of(qa,qb);
            long now=0;long[] last={-2,-2};int[] count={0,0};int cursor=0,digits=seq;
            for(int j=0;j<5;j++,digits/=6){
                int action=digits%6;
                if(action==0)now++;
                else if(action==1||action==2){
                    int i=action-1;long v=10L*j+i;var q=queues.get(i);
                    boolean ok=q.size()<2;assertEquals(ok,channels.get(i).tryWrite(v));
                    if(ok)q.add(v);
                }else{
                    int winner=-1;
                    for(int k=0;k<2;k++){
                        int i=(cursor+k)%2;
                        if(count[i]<2&&now-last[i]>=2&&!queues.get(i).isEmpty()){winner=i;break;}
                    }
                    var r=p.tryRead(now);
                    if(winner<0)assertEquals(count[0]==2&&count[1]==2?
                        ChannelRuntime.PolicyReadProbe.Kind.EXHAUSTED:ChannelRuntime.PolicyReadProbe.Kind.MISS,r.kind());
                    else{
                        assertEquals(winner,r.index());assertEquals(queues.get(winner).remove(),r.value());
                        last[winner]=now;count[winner]++;cursor=(winner+1)%2;
                    }
                }
                for(int i=0;i<2;i++){assertEquals(queues.get(i).size(),channels.get(i).size());
                    assertEquals(0,channels.get(i).pendingRegistrations());}
                transitions++;
            }
        }
        assertEquals(38880,transitions);
    }
}
