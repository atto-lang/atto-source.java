import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;

/** Standalone reference experiment; not a production runtime or exhaustive JMM proof. */
public class ContinuationHistory {
  enum Op { PIN, RELEASE0, RELEASE1, RETIRE, RECLAIM, CLOSE }
  enum Fault { NONE, REPLAY, EARLY_RECLAIM, LATE_PIN }
  static final class Ledger {
    final AtomicInteger word = new AtomicInteger(1);
    int run(Op op, Fault fault) {
      int old=word.get();
      for (;;) {
        int phase=old&3, issued=(old>>>2)&3, mask=(old>>>4)&3, closed=(old>>>6)&1, result=-1;
        switch(op) {
          case PIN: if ((phase==1 || fault==Fault.LATE_PIN&&phase==2)&&closed==0&&issued<2) {result=issued; mask|=1<<issued++;} break;
          case RELEASE0: case RELEASE1: int id=op==Op.RELEASE0?0:1;
            if ((phase==1||phase==2)&&((mask&(1<<id))!=0||fault==Fault.REPLAY&&id<issued)){mask&=~(1<<id);result=1;} break;
          case RETIRE: if(phase==1){phase=2;result=1;}break;
          case RECLAIM: if(phase==2&&(mask==0||fault==Fault.EARLY_RECLAIM)){phase=3;mask=0;result=1;}break;
          case CLOSE: if(closed==0){closed=1;result=1;}break;
        }
        if(result==-1)return result;
        int next=phase|(issued<<2)|(mask<<4)|(closed<<6);
        if(word.compareAndSet(old,next))return result;
        old=word.get();
      }
    }
  }
  static final class Spec {
    int issued; boolean retired,reclaimed,closed; Set<Integer> pins=new HashSet<>();
    Spec copy(){Spec s=new Spec();s.issued=issued;s.retired=retired;s.reclaimed=reclaimed;s.closed=closed;s.pins.addAll(pins);return s;}
    int run(Op op){
      if(op==Op.CLOSE){if(closed)return -1;closed=true;return 1;}
      if(reclaimed)return -1;
      switch(op){
        case PIN: if(retired||closed||issued==2)return -1;pins.add(issued);return issued++;
        case RELEASE0: return pins.remove(0)?1:-1;
        case RELEASE1: return pins.remove(1)?1:-1;
        case RETIRE: if(retired)return -1;retired=true;return 1;
        case RECLAIM: if(!retired||!pins.isEmpty())return -1;reclaimed=true;return 1;
        default:throw new AssertionError();
      }
    }
    int encoded(){int mask=0;for(int id:pins)mask|=1<<id;return (reclaimed?3:retired?2:1)|(issued<<2)|(mask<<4)|(closed?64:0);}
  }
  static final class Event {Op op;int start,end,result;}
  static boolean linearizable(Event[] events,int finalState,int done,Spec s){
    if(done==(1<<events.length)-1)return s.encoded()==finalState;
    for(int i=0;i<events.length;i++){
      if((done&(1<<i))!=0)continue;
      boolean eligible=true;
      for(int j=0;j<events.length;j++)if((done&(1<<j))==0&&events[j].end<events[i].start)eligible=false;
      if(!eligible)continue;
      Spec next=s.copy();if(next.run(events[i].op)==events[i].result&&linearizable(events,finalState,done|(1<<i),next))return true;
    }return false;
  }
  static boolean run(Op[] ops,Fault fault,boolean concurrent)throws InterruptedException{
    Ledger l=new Ledger();Event[] events=new Event[ops.length];AtomicInteger clock=new AtomicInteger();
    java.util.function.IntConsumer execute=i->{Event e=new Event();e.op=ops[i];e.start=clock.getAndIncrement();e.result=l.run(e.op,fault);e.end=clock.getAndIncrement();events[i]=e;};
    if(concurrent){CountDownLatch ready=new CountDownLatch(3),start=new CountDownLatch(1);Thread[] threads=new Thread[3];
      for(int i=0;i<3;i++){final int t=i;threads[i]=new Thread(()->{ready.countDown();try{start.await();}catch(InterruptedException e){throw new AssertionError(e);}execute.accept(2*t);Thread.yield();execute.accept(2*t+1);});threads[i].start();}
      ready.await();start.countDown();for(Thread t:threads)t.join();
    }else for(int i=0;i<ops.length;i++)execute.accept(i);
    for(Event e:events)if(e==null)throw new AssertionError("missing operation");
    return linearizable(events,l.word.get(),0,new Spec());
  }
  static int permute(Op[] ops,int at,int repeats)throws InterruptedException{
    if(at==ops.length){for(int i=0;i<repeats;i++)if(!run(ops,Fault.NONE,true))throw new AssertionError("nonlinearizable history");return repeats;}
    Set<Op> used=EnumSet.noneOf(Op.class);int total=0;
    for(int i=at;i<ops.length;i++){if(!used.add(ops[i]))continue;Op tmp=ops[at];ops[at]=ops[i];ops[i]=tmp;total+=permute(ops,at+1,repeats);tmp=ops[at];ops[at]=ops[i];ops[i]=tmp;}return total;
  }
  public static void main(String[] args)throws InterruptedException{
    int n=permute(new Op[]{Op.PIN,Op.PIN,Op.RELEASE0,Op.RELEASE1,Op.RETIRE,Op.RECLAIM},0,2)+permute(new Op[]{Op.PIN,Op.RELEASE0,Op.RELEASE0,Op.RETIRE,Op.RECLAIM,Op.CLOSE},0,1);
    Op[][] controls={{Op.PIN,Op.RELEASE0,Op.RELEASE0,Op.RETIRE,Op.RECLAIM,Op.CLOSE},{Op.PIN,Op.RETIRE,Op.RECLAIM,Op.RELEASE0,Op.RECLAIM,Op.CLOSE},{Op.RETIRE,Op.PIN,Op.RELEASE0,Op.RECLAIM,Op.CLOSE,Op.PIN}};
    Fault[] faults={Fault.REPLAY,Fault.EARLY_RECLAIM,Fault.LATE_PIN};
    for(int i=0;i<faults.length;i++)if(!run(controls[i],Fault.NONE,false)||run(controls[i],faults[i],false))throw new AssertionError("mutation survived "+faults[i]);
    if(n!=1080)throw new AssertionError("history inventory");
    System.out.println("concurrent histories="+n+" sequential controls=3 mutations=3/3");
  }
}
