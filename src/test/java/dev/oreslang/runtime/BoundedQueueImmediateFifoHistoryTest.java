package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Sampled JVM immediate-operation histories, comparable to native FIFO tests.
 * Pre-issued tickets deliberately retain Java's generation-stale outcome on close.
 */
final class BoundedQueueImmediateFifoHistoryTest {
    private enum Op { WRITE0, WRITE1, READ, CLOSE }
    private record Event(int begin, int end, String reply) {}
    private record State(boolean closed, List<Integer> pending) {}
    private static final int[][] ORDERS = {{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
    private static boolean accepts(State initial, Op[] ops, Event[] events, State end, int cap) {
        for (int[] order : ORDERS) {
            boolean valid = true;
            boolean closed = initial.closed();
            var q = new ArrayDeque<>(initial.pending());
            for (int i=0;i<3;i++) for(int j=i+1;j<3;j++)
                if(events[order[j]].end() < events[order[i]].begin()) valid=false;
            if(!valid) continue;
            for(int k:order) {
                String reply = switch(ops[k]) {
                    case WRITE0, WRITE1 -> {
                        if(closed) yield "STALE_TICKET";
                        if(q.size()==cap) yield "FULL";
                        q.addLast(ops[k]==Op.WRITE0?0:1);
                        yield "ADMITTED";
                    }
                    case READ -> q.isEmpty() ? (closed?"CLOSED_DRAINED":"EMPTY") : "VALUE:"+q.removeFirst();
                    case CLOSE -> { boolean was=closed; closed=true; yield Boolean.toString(!was); }
                };
                if(!reply.equals(events[k].reply())) {valid=false; break;}
            }
            if(valid && closed==end.closed() && new ArrayList<>(q).equals(end.pending())) return true;
        }
        return false;
    }
    @Test @Timeout(90)
    void immediateFifoHistories() throws Exception {
        int histories=0;
        try(var pool=Executors.newFixedThreadPool(3)) {
            for(int cap:new int[]{1,2,3}) for(int seed=0;seed<4;seed++)
            for(Op a:Op.values()) for(Op b:Op.values()) for(Op c:Op.values())
            for(int rep=0;rep<4;rep++) {
                var queue=new BoundedQueueRuntime<Integer>(cap);
                var pending=new ArrayList<Integer>();
                int count=seed==0?0:seed==1?1:cap;
                for(int j=0;j<count;j++){
                    int v=10+j;
                    assertEquals(BoundedQueueRuntime.PushStatus.ADMITTED,queue.tryPush(v,queue.newTicket()).status());
                    pending.add(v);
                }
                var tickets=new BoundedQueueRuntime.Ticket[]{queue.newTicket(),queue.newTicket(),queue.newTicket()};
                if(seed==3) assertTrue(queue.closeQueue());
                var initial=new State(seed==3,List.copyOf(pending));
                var ops=new Op[]{a,b,c};
                var clock=new AtomicInteger();
                var barrier=new CyclicBarrier(3);
                var futures=new ArrayList<Future<Event>>();
                for(int i=0;i<3;i++){
                    final int k=i, iteration=rep;
                    futures.add(pool.submit(()->{
                        int begin=clock.getAndIncrement();
                        barrier.await(5,TimeUnit.SECONDS);
                        if((k+iteration)%3==0) Thread.yield();
                        String reply=switch(ops[k]){
                            case WRITE0,WRITE1 -> {
                                Integer value=ops[k]==Op.WRITE0?0:1;
                                var result=queue.tryPush(value,tickets[k]);
                                if(result.status()==BoundedQueueRuntime.PushStatus.ADMITTED) assertNull(result.rejectedValue());
                                else assertSame(value,result.rejectedValue());
                                yield result.status().name();
                            }
                            case READ -> {
                                var result=queue.tryPop();
                                yield result.status()==BoundedQueueRuntime.PopStatus.VALUE?"VALUE:"+result.value():result.status().name();
                            }
                            case CLOSE -> Boolean.toString(queue.closeQueue());
                        };
                        return new Event(begin,clock.getAndIncrement(),reply);
                    }));
                }
                var events=new Event[3];
                for(int j=0;j<3;j++)events[j]=futures.get(j).get(10,TimeUnit.SECONDS);
                boolean closed=queue.isClosed();
                int size=queue.size();
                assertTrue(size<=cap);
                assertEquals(0,queue.pendingRegistrations());
                queue.closeQueue();
                var drain=new ArrayList<Integer>();
                for(int j=0;j<size;j++){
                    var result=queue.tryPop();
                    assertEquals(BoundedQueueRuntime.PopStatus.VALUE,result.status());
                    drain.add(result.value());
                }
                assertEquals(BoundedQueueRuntime.PopStatus.CLOSED_DRAINED,queue.tryPop().status());
                assertTrue(accepts(initial,ops,events,new State(closed,drain),cap),
                    ()->"nonlinearizable: "+initial+" "+java.util.Arrays.toString(ops)+" "+java.util.Arrays.toString(events)+" "+drain);
                histories++;
            }
        }
        assertEquals(3072,histories);
        System.out.println("JVM_IMMEDIATE_FIFO_HISTORY_PASS histories="+histories+" capacities=3");
    }
    @Test void oracleControl() {
        var initial=new State(false,List.of());
        var end=new State(true,List.of());
        var ops=new Op[]{Op.WRITE0,Op.CLOSE,Op.READ};
        var good=new Event[]{new Event(0,1,"ADMITTED"),new Event(2,3,"true"),new Event(4,5,"VALUE:0")};
        assertTrue(accepts(initial,ops,good,end,1));
        good[2]=new Event(4,5,"CLOSED_DRAINED");
        assertFalse(accepts(initial,ops,good,end,1));
    }
}
