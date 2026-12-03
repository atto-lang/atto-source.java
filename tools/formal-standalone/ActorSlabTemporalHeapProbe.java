package dev.oreslang.runtime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
public final class ActorSlabTemporalHeapProbe {
    static void check(boolean x){if(!x)throw new AssertionError();}
    static void deny(Runnable r){try{r.run();throw new AssertionError("accepted");}catch(IllegalStateException expected){}}
    static ActorSlabTemporalHeap heap(){return new ActorSlabTemporalHeap(65536,65536,2,2,2,2);}
    static void await(CountDownLatch l){try{l.await();}catch(InterruptedException e){throw new AssertionError(e);}}
    public static void main(String[] args)throws Exception{
        try(var a=heap();var b=heap()){
            var x=a.allocate(1);var y=b.allocate(1);check(x.word()==y.word());deny(()->a.acquire(y,ActorSlabTemporalHeap.Mode.READ));
            try(var w=a.acquire(x,ActorSlabTemporalHeap.Mode.WRITE)){
                w.write(new byte[]{42});deny(()->w.write(new byte[2]));
                deny(()->a.acquire(x,ActorSlabTemporalHeap.Mode.READ));
                a.allocate(8192);byte[] out=new byte[1];w.read(out);check(out[0]==42);
            }
            try(var r=a.acquire(x,ActorSlabTemporalHeap.Mode.READ)){
                a.destroy(x);deny(()->a.acquire(x,ActorSlabTemporalHeap.Mode.READ));byte[] out=new byte[1];r.read(out);check(out[0]==42);
            }
            var n=a.allocate(1);deny(()->a.acquire(x,ActorSlabTemporalHeap.Mode.READ));
            var r=a.acquire(n,ActorSlabTemporalHeap.Mode.READ);a.close();byte[] out=new byte[1];r.read(out);check(out[0]==0);
            r.close();r.close();deny(()->r.read(out));check(a.liveObjects()==0);
        }
        for(int i=0;i<100;i++)try(var h=heap()){
            var x=h.allocate(1);h.allocate(1);
            try(var w=h.acquire(x,ActorSlabTemporalHeap.Mode.WRITE)){w.write(new byte[]{9});}
            var pinned=new CountDownLatch(2);var stopped=new CountDownLatch(1);var first=new CountDownLatch(1);var last=new CountDownLatch(1);
            var failure=new AtomicReference<Throwable>();
            Thread a=new Thread(()->{try(var r=h.acquire(x,ActorSlabTemporalHeap.Mode.READ)){pinned.countDown();await(stopped);byte[] out=new byte[1];r.read(out);check(out[0]==9);}catch(Throwable e){failure.set(e);}finally{first.countDown();}});
            Thread b=new Thread(()->{try(var r=h.acquire(x,ActorSlabTemporalHeap.Mode.READ)){pinned.countDown();await(stopped);byte[] out=new byte[1];r.read(out);check(out[0]==9);await(last);}catch(Throwable e){failure.set(e);}});
            a.start();b.start();await(pinned);try{deny(()->h.acquire(x,ActorSlabTemporalHeap.Mode.WRITE));h.close();
            check(h.liveObjects()==1 && h.activeLoans()==2);stopped.countDown();await(first);check(h.liveObjects()==1 && h.activeLoans()==1);}
            finally{stopped.countDown();last.countDown();a.join();b.join();}
            if(failure.get()!=null)throw new AssertionError(failure.get());check(h.liveObjects()==0 && h.activeLoans()==0);
        }
        for(int i=0;i<128;i++)try(var h=heap()){
            final int value=i;var a=h.allocate(4);var b=h.allocate(4);
            var escaped=new AtomicReference<ActorSlabTemporalHeap.LoanView>();
            check(h.withLoan(a,ActorSlabTemporalHeap.Mode.WRITE,v->{escaped.set(v);v.write(new byte[]{(byte)value});return 7;})==7);
            check(h.liveObjects()==2 && h.activeLoans()==0);deny(()->escaped.get().read(new byte[1]));
            var marker=new RuntimeException("unwind");
            try{
                h.withLoan(a,ActorSlabTemporalHeap.Mode.WRITE,x->{
                    deny(()->h.withLoan(a,ActorSlabTemporalHeap.Mode.READ,v->0));
                    check(h.liveObjects()==2 && h.activeLoans()==1);
                    return h.withLoan(b,ActorSlabTemporalHeap.Mode.READ,y->{
                        h.close();check(h.liveObjects()==2 && h.activeLoans()==2);
                        byte[] aa=new byte[1],bb=new byte[1];x.read(aa);y.read(bb);
                        check(aa[0]==value && bb[0]==0);throw marker;
                    });
                });
                throw new AssertionError("missing unwind");
            }catch(RuntimeException e){check(e==marker);}
            check(h.liveObjects()==0 && h.activeLoans()==0);deny(()->escaped.get().write(new byte[]{0}));
        }
        System.out.println("JAVA_TEMPORAL_PASS dual_reader_stop=100 nested_stop_unwind=128");
    }
}
