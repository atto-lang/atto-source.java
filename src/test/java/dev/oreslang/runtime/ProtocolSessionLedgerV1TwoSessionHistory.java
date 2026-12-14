package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Fixed-authority, two-session observed histories; host only. */
final class ProtocolSessionLedgerV1TwoSessionHistory {
    private enum Op { ADMIT, COMMIT, REPLY, WRONG, CANCEL, COMPLETE, RESTART }
    private enum Out { NO, YES, END, INVALID, NOT_ADMITTED, OUTCOME_UNKNOWN, COMMITTED, REJECTED }
    private record Event(Op op, int site, int start, int end, Out out) { }
    private static void check(boolean ok) { if (!ok) throw new AssertionError("two-session history"); }
    private static Out step(int[] s, Event e) {
        if (e.op()==Op.RESTART) { s[0]=5; s[1]=5; return Out.YES; }
        int i=e.site(), p=s[i];
        switch (e.op()) {
            case ADMIT: if (p==1) { s[i]=2; return Out.YES; } break;
            case COMMIT: if (p==2) { s[i]=3; return Out.YES; } break;
            case REPLY: if (p==3) { s[i]=4; return Out.END; } break;
            case CANCEL:
                Out result=switch (p) {
                    case 1 -> Out.NOT_ADMITTED; case 2 -> Out.OUTCOME_UNKNOWN;
                    case 3 -> Out.COMMITTED; default -> Out.REJECTED;
                };
                if (result!=Out.REJECTED) s[i]=5;
                return result;
            case COMPLETE: if (p==4) { s[i]=5; return Out.YES; } break;
            default: break;
        }
        return Out.NO;
    }
    private static boolean search(List<Event> h, int[] s, int used) {
        if (used==(1<<h.size())-1) return true;
        for (int i=0;i<h.size();i++) {
            if ((used&(1<<i))!=0) continue;
            Event e=h.get(i); boolean ready=true;
            for (int j=0;j<h.size();j++)
                if ((used&(1<<j))==0 && h.get(j).end()<e.start()) ready=false;
            if (!ready) continue;
            int[] next=s.clone();
            if (step(next,e)==e.out() && search(h,next,used|(1<<i))) return true;
        }
        return false;
    }
    private static Event e(Op op,int site,int start,int end,Out out) { return new Event(op,site,start,end,out); }
    private static void controls() {
        check(!search(List.of(e(Op.COMMIT,0,0,1,Out.YES)),new int[]{1,1},0));
        check(!search(List.of(e(Op.REPLY,0,0,1,Out.END),e(Op.REPLY,0,2,3,Out.END)),new int[]{3,3},0));
        check(!search(List.of(e(Op.CANCEL,0,0,1,Out.NOT_ADMITTED)),new int[]{3,3},0));
        check(!search(List.of(e(Op.WRONG,0,0,1,Out.END)),new int[]{3,3},0));
        check(!search(List.of(e(Op.CANCEL,0,0,1,Out.COMMITTED),e(Op.COMMIT,1,2,3,Out.NO)),new int[]{3,2},0));
        check(!search(List.of(e(Op.RESTART,0,0,1,Out.YES),e(Op.REPLY,1,2,3,Out.END)),new int[]{3,3},0));
        check(search(List.of(e(Op.COMMIT,0,0,3,Out.YES),e(Op.CANCEL,0,1,2,Out.COMMITTED)),new int[]{2,1},0));
        check(search(List.of(e(Op.COMMIT,0,0,3,Out.NO),e(Op.CANCEL,0,1,2,Out.OUTCOME_UNKNOWN)),new int[]{2,1},0));
    }
    private static final class Run {
        final ProtocolSessionLedgerV1 l=new ProtocolSessionLedgerV1("Start","End",2,8,
            new ProtocolSessionLedgerV1.Rule("Start","go","End",Integer.class));
        final ProtocolSessionLedgerV1.Pending[] p=new ProtocolSessionLedgerV1.Pending[2];
        final ProtocolSessionLedgerV1.Handle[] terminal=new ProtocolSessionLedgerV1.Handle[2];
        final AtomicInteger clock=new AtomicInteger();
        Run(int[] initial) {
            for (int i=0;i<2;i++) {
                p[i]=l.prepare(l.open().orElseThrow(),"go").orElseThrow();
                if (initial[i]>=2) check(l.admit(p[i]));
                if (initial[i]>=3) check(l.commit(p[i]));
            }
        }
        record Result(Event event, ProtocolSessionLedgerV1.Handle handle) { }
        Result call(Op op,int site) {
            int start=clock.getAndIncrement(); ProtocolSessionLedgerV1.Handle h=null;
            Out out=switch(op) {
                case ADMIT -> l.admit(p[site])?Out.YES:Out.NO;
                case COMMIT -> l.commit(p[site])?Out.YES:Out.NO;
                case REPLY, WRONG -> {
                    h=l.reply(p[site],op==Op.REPLY?(Object)Integer.valueOf(1):Boolean.TRUE).orElse(null);
                    yield h==null?Out.NO:h.state().equals("End")?Out.END:Out.INVALID;
                }
                case CANCEL -> Out.valueOf(l.cancelOutcome(p[site]).name());
                case COMPLETE -> l.complete(terminal[site])?Out.YES:Out.NO;
                case RESTART -> l.restart()?Out.YES:Out.NO;
            };
            return new Result(e(op,site,start,clock.getAndIncrement(),out),h);
        }
        void collect(List<Event> history,Result r) {
            history.add(r.event()); int site=r.event().site();
            if (r.handle()!=null) { check(terminal[site]==null); terminal[site]=r.handle(); }
        }
    }
    private static void sample(int[] initial,int[] choices) throws InterruptedException {
        var r=new Run(initial); var gate=new CountDownLatch(3); var failure=new AtomicReference<Throwable>();
        var results=new Run.Result[3]; var threads=new Thread[3];
        for (int i=0;i<3;i++) {
            final int j=i;
            threads[i]=new Thread(()->{
                try { gate.countDown(); gate.await(); int x=choices[j];
                    results[j]=r.call(x==10?Op.RESTART:Op.values()[x%5],x==10?0:x/5);
                } catch(Throwable t) { failure.compareAndSet(null,t); }
            }); threads[i].start();
        }
        for (Thread t:threads) t.join();
        if (failure.get()!=null) throw new AssertionError(failure.get());
        var h=new ArrayList<Event>(); for (var result:results) r.collect(h,result);
        for (int i=0;i<2;i++) for (Op op:List.of(Op.ADMIT,Op.COMMIT,Op.WRONG,Op.REPLY,Op.CANCEL,Op.COMPLETE,Op.COMPLETE))
            r.collect(h,r.call(op,i));
        if (!search(h,initial,0)) throw new AssertionError(h.toString());
        var a=r.l.open().orElseThrow(); var b=r.l.open().orElseThrow();
        check(r.l.open().isEmpty() && r.l.abort(a) && r.l.abort(b));
    }
    public static void main(String[] args) throws InterruptedException {
        controls(); int cases=0;
        for (int a=1;a<=3;a++) for (int b=1;b<=3;b++)
            for (int x=0;x<11;x++) for (int y=0;y<11;y++) for (int z=0;z<11;z++) {
                sample(new int[]{a,b},new int[]{x,y,z}); cases++;
            }
        check(cases==11979);
        System.out.println("PASS two-session histories=11979 negative=6 positive=2 HOST_ONLY");
    }
}
