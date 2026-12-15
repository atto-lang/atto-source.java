package dev.oreslang.runtime;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
final class BufferedStdioOutputsTest {
    @Test void fallbackUsesSameFifoAndDedicatedUsesIndependentSink() throws Exception {
        for(boolean dedicated:new boolean[]{false,true}){
            var out=new StringWriter();var err=new StringWriter();var meta=new StringWriter();
            var o=new AsyncStdioLogs(new PrintWriter(out));var e=new AsyncStdioLogs(new PrintWriter(err));
            var m=dedicated?new AsyncStdioLogs(new PrintWriter(meta)):null;
            var router=new BufferedStdioOutputs(o,e,m);
            try{
                assertEquals(!dedicated,router.queue(BufferedStdioOutputs.Endpoint.ERR)==router.queue(BufferedStdioOutputs.Endpoint.META));
                router.queue(BufferedStdioOutputs.Endpoint.META).logAsync("é").get(2,TimeUnit.SECONDS);
                router.queue(BufferedStdioOutputs.Endpoint.ERR).logAsync("err").get(2,TimeUnit.SECONDS);
                router.queue(BufferedStdioOutputs.Endpoint.META).logAsync("😀").get(2,TimeUnit.SECONDS);
                router.queue(BufferedStdioOutputs.Endpoint.OUT).logAsync("out").get(2,TimeUnit.SECONDS);
                var count=new java.util.concurrent.atomic.AtomicInteger();
                router.eachPhysical(q->{count.incrementAndGet();q.beginClose();});
                long deadline=AsyncStdioLogs.closeDeadlineNanos();
                router.eachPhysical(q->q.awaitCloseUntil(deadline));
                assertEquals(dedicated?3:2,count.get());
                assertEquals("out",out.toString());assertEquals(dedicated?"err":"éerr😀",err.toString());
                assertEquals(dedicated?"é😀":"",meta.toString());
                assertThrows(IllegalStateException.class,()->router.queue(BufferedStdioOutputs.Endpoint.META).logAsync("late"));
                assertThrows(IllegalArgumentException.class,()->new BufferedStdioOutputs(o,e,o));
            }finally{router.eachPhysical(AsyncStdioLogs::close);}
        }
    }
}
