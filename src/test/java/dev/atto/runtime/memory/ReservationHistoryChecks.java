package dev.atto.runtime.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded history checker for actual ledger calls, not a Java memory model proof. */
public final class ReservationHistoryChecks {
    private ReservationHistoryChecks() {}
    private enum Kind { RESERVE, RECLAIM, USAGE }
    private record Event(Kind kind,int id,long charge,long physical,int start,int end,boolean ok) {}
    private record State(long charge,long physical,int live) {}
    private static void require(boolean ok){if(!ok)throw new AssertionError("reservation history mismatch");}
    private static boolean visit(List<Event> events,long cap,long physicalCap,int done,State s){
        if(done==(1<<events.size())-1)return true;
        for(int i=0;i<events.size();i++){
            if((done&(1<<i))!=0)continue;
            Event e=events.get(i);boolean ready=true;
            for(int j=0;j<events.size();j++)if((done&(1<<j))==0&&events.get(j).end()<e.start())ready=false;
            if(!ready)continue;
            State t=s;int bit=1<<e.id();
            switch(e.kind()){
                case RESERVE -> {
                    boolean accepted=Integer.bitCount(s.live())<2&&e.charge()<=cap-s.charge()&&e.physical()<=physicalCap-s.physical();
                    if(accepted!=e.ok())continue;
                    if(accepted){require((s.live()&bit)==0);t=new State(s.charge()+e.charge(),s.physical()+e.physical(),s.live()|bit);}
                }
                case RECLAIM -> {
                    if(((s.live()&bit)!=0)!=e.ok())continue;
                    if(e.ok())t=new State(s.charge()-e.charge(),s.physical()-e.physical(),s.live()&~bit);
                }
                case USAGE -> {if(s.charge()!=e.charge()||s.physical()!=e.physical())continue;}
            }
            if(visit(events,cap,physicalCap,done|(1<<i),t))return true;
        }
        return false;
    }
    private static boolean check(List<Event> e,long cap,long p){return visit(e,cap,p,0,new State(0,0,0));}
    private static List<Event> worker(PhysicalReservationLedgerV1 l,AtomicInteger clock,CyclicBarrier gate,int w,int round)throws Exception{
        var log=new ArrayList<Event>();long c=1+(w+round)%2,p=c+1;gate.await(10,TimeUnit.SECONDS);
        int start=clock.incrementAndGet();var a=l.reserve(c,p);log.add(new Event(Kind.RESERVE,2*w,c,p,start,clock.incrementAndGet(),a!=null));
        snapshot(l,clock,log);Thread.yield();
        start=clock.incrementAndGet();long b=l.reserveToken(c,p);log.add(new Event(Kind.RESERVE,2*w+1,c,p,start,clock.incrementAndGet(),b!=0));
        if(a!=null){start=clock.incrementAndGet();boolean ok=l.acknowledgeReclaim(a);log.add(new Event(Kind.RECLAIM,2*w,c,p,start,clock.incrementAndGet(),ok));}
        if(b!=0){start=clock.incrementAndGet();boolean ok=l.acknowledgeReclaimToken(b);log.add(new Event(Kind.RECLAIM,2*w+1,c,p,start,clock.incrementAndGet(),ok));}
        if(a!=null){start=clock.incrementAndGet();boolean ok=l.acknowledgeReclaim(a);log.add(new Event(Kind.RECLAIM,2*w,c,p,start,clock.incrementAndGet(),ok));}
        snapshot(l,clock,log);return log;
    }
    private static void snapshot(PhysicalReservationLedgerV1 l,AtomicInteger clock,List<Event> log){
        int start=clock.incrementAndGet();var u=l.usage();log.add(new Event(Kind.USAGE,0,u.charged(),u.reserved(),start,clock.incrementAndGet(),false));
    }
    public static void run()throws Exception{
        int histories=0,operations=0,overlaps=0;
        try(var pool=Executors.newFixedThreadPool(2)){
            for(int cap=1;cap<=4;cap++)for(int p=2;p<=6;p++)for(int round=0;round<16;round++){
                var l=new PhysicalReservationLedgerV1(cap,p,2);var clock=new AtomicInteger();var gate=new CyclicBarrier(2);final int seed=round;
                var a=pool.submit(()->worker(l,clock,gate,0,seed));var b=pool.submit(()->worker(l,clock,gate,1,seed));
                var left=a.get(15,TimeUnit.SECONDS);var right=b.get(15,TimeUnit.SECONDS);var events=new ArrayList<>(left);events.addAll(right);
                require(check(events,cap,p));var u=l.usage();require(u.charged()==0&&u.reserved()==0);
                for(var x:left)for(var y:right)if(x.start()<y.end()&&y.start()<x.end())overlaps++;
                histories++;operations+=events.size();
            }
        }
        require(!check(List.of(new Event(Kind.USAGE,0,1,1,1,2,false)),2,3));
        require(!check(List.of(new Event(Kind.RESERVE,0,2,3,1,2,true),new Event(Kind.RESERVE,1,2,3,3,4,true)),2,3));
        require(!check(List.of(new Event(Kind.RESERVE,0,1,2,1,2,true),new Event(Kind.RECLAIM,0,1,2,3,4,true),new Event(Kind.RECLAIM,0,1,2,5,6,true)),2,3));
        require(histories==320);System.out.println("JAVA_RESERVATION_HISTORY_PASS histories="+histories+" operations="+operations+" overlaps="+overlaps+" mutants=3");
    }
    public static void main(String[] args)throws Exception{run();}
}
