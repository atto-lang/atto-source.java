package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class PoolRetirementRegistryV1Smoke {
    static PoolRetirementRegistryV1 make(){return new PoolRetirementRegistryV1(3,24,8,16);}
    static void check(boolean x){if(!x)throw new AssertionError("registry invariant");}
    static void deny(Runnable f){try{f.run();}catch(IllegalStateException expected){return;}throw new AssertionError("expected denial");}
    static void await(CountDownLatch l)throws InterruptedException{check(l.await(5,TimeUnit.SECONDS));}
    static List<Long> storage(PoolRetirementRegistryV1 r){return r.snapshot().pools().stream().map(p->p.storage_bytes()).toList();}
    public static void main(String[] args)throws Exception{
        int cases=0,completions=0;
        try(var workers=Executors.newFixedThreadPool(2)){
            for(int mode=0;mode<16;mode++)for(int repeat=0;repeat<4;repeat++){
                var r=make();var peer=make();var p=r.register(1,8);var q=r.register(1,8);r.register(1,8);
                var h=r.begin_handler();var ph=peer.begin_handler();var foreign=peer.register(1,8);
                deny(()->r.launch(foreign,h));deny(()->r.launch(p,ph));deny(()->r.register(1,1));
                var a=r.launch(p,h);var b=r.launch(q,h);var work=List.of(a,b);
                check(!r.try_retire());check(r.close());check(!r.close());deny(()->r.begin_handler());deny(()->r.launch(p,h));deny(()->r.register(1,1));
                check(work.get((mode>>3)&1).request_cancel());
                check(!work.get((mode>>3)&1).request_cancel());
                check(!r.try_retire());check(storage(r).equals(List.of(8L,8L,0L)));
                for(int turn=0;turn<2;turn++){
                    int i=(mode&1)==0?turn:1-turn;
                    var w=work.get(i);w.run(buf->buf.put(0,(byte)(17+i)));
                    var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
                    var injected=new Exception("callback fault");boolean fail=(mode&(2<<i))!=0;
                    var result=workers.submit(()->w.settle((buf,error)->{
                        check(error==null&&buf.get(0)==17+i);entered.countDown();await(release);
                        if(fail)throw injected;
                    }));
                    try{await(entered);check(!r.try_retire());check(r.snapshot().pools().get(i).leased()==1);
                        check(r.snapshot().io_bytes()>=8);deny(()->w.settle((buf,error)->{}));
                    }finally{release.countDown();}
                    check(result.get(5,TimeUnit.SECONDS)==(fail?injected:null));completions++;
                }
                check(!r.try_retire());check(r.snapshot().io_bytes()==0);check(storage(r).equals(List.of(0L,0L,0L)));
                r.finish_handler(h);check(r.try_retire()&&r.try_retire());check(!peer.snapshot().retired());
                peer.finish_handler(ph);peer.close();check(peer.try_retire());cases++;
            }
        }
        var bounded=make();try{bounded.register(2,13);throw new AssertionError("budget");}catch(IllegalArgumentException expected){}
        check(bounded.snapshot().reserved_bytes()==0);bounded.register(2,12);
        try{bounded.register(1,1);throw new AssertionError("budget");}catch(IllegalArgumentException expected){}
        bounded.close();check(bounded.try_retire());
        // A fatal worker Error is deliberately not caught by the underlying host adapter.
        // The outstanding physical slot and ledger debt must prevent false retirement.
        var fatal=make();var token=fatal.register(1,8);var handler=fatal.begin_handler();var w=fatal.launch(token,handler);
        var fault=new AssertionError("fatal worker fault");
        try{w.run(buf->{throw fault;});throw new AssertionError("not thrown");}catch(AssertionError caught){check(caught==fault);}
        fatal.finish_handler(handler);fatal.close();check(!fatal.try_retire());check(fatal.snapshot().io_bytes()==8);
        check(cases==64&&completions==128);
        System.out.println("JAVA_MULTIPOOL_PASS cases=64 completions=128 fatal_debt=1");
    }
}
