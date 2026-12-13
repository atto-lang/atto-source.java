package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class ActorIoExecutionV1Smoke {
    static void check(boolean ok) { if (!ok) throw new AssertionError("worker fence invariant"); }
    public static void main(String[] args) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            for (int i=0;i<128;i++) {
                var pipe=Pipe.open();
                try (var source=pipe.source(); var sink=pipe.sink()) {
                    var ledger=new ActorRetirementLedgerV1(2); var h=ledger.begin_handler();
                    var work=new ActorIoExecutionV1(ledger,h,16); var entered=new CountDownLatch(1);
                    var future=executor.submit(()->work.run(buffer->{entered.countDown();check(source.read(buffer)==1);}));
                    check(entered.await(5,TimeUnit.SECONDS)); ledger.close(); ledger.finish_handler(h);
                    check(work.request_cancel()); check(!work.request_cancel()); check(ledger.stats().io()==1&&!ledger.try_retire()); check(!future.isDone());
                    check(sink.write(ByteBuffer.wrap(new byte[]{(byte)i}))==1);
                    var done=future.get(5,TimeUnit.SECONDS);check(done.error()==null&&done.buffer().get(0)==(byte)i);
                    check(ledger.stats().callbacks()==1&&!ledger.try_retire());
                    try {work.run(b->{});throw new AssertionError("duplicate worker");}catch(IllegalStateException e){check("already started".equals(e.getMessage()));}
                    ledger.start_callback(done.ticket());check(!ledger.try_retire());ledger.finish_handler(done.ticket());check(ledger.try_retire());
                }
            }
        }
        for(int i=0;i<128;i++) {
            var l=new ActorRetirementLedgerV1(2);var h=l.begin_handler();var w=new ActorIoExecutionV1(l,h,3);boolean fail=i%2==1;
            l.close();l.finish_handler(h);var done=w.run(b->{if(fail){b.put(0,(byte)9);throw new IOException("worker failed");}});
            check((done.error()!=null)==fail&&done.buffer().get(0)==(fail?9:0));check(!l.try_retire());
            l.start_callback(done.ticket());l.finish_handler(done.ticket());check(l.try_retire());
        }
        System.out.println("JAVA_IO_EXECUTION_PASS|pipe_reads=128|error_or_noop=128");
    }
}
