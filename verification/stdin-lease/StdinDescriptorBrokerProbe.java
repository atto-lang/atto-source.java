import dev.oreslang.runtime.StdinDescriptorBroker;
import dev.oreslang.runtime.StdinLeaseHost;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static dev.oreslang.runtime.StdinDescriptorBroker.Action.*;
import static dev.oreslang.runtime.StdinDescriptorBroker.Completion.*;
import static dev.oreslang.runtime.StdinLeaseHost.Kind.*;
import static dev.oreslang.runtime.StdinLeaseHost.Status.*;

public class StdinDescriptorBrokerProbe {
    static void check(boolean ok) { if(!ok) throw new AssertionError(); }
    private static void actualPipe() throws java.io.IOException {
        var broker=new StdinDescriptorBroker(8,2);var old=broker.claim(READ).token();
        check(broker.request(old).status()==PENDING);var first=broker.drive();check(first.action()==READ_CHUNK);
        check(broker.cancel(old));var active=broker.claim(STREAM).token();
        check(broker.request(active).status()==PENDING&&broker.drive().action()==IDLE);
        byte[] buf=new byte[2];int n=System.in.read(buf);check(n>0);
        check(broker.completeChunk(first.ticket(),Arrays.copyOf(buf,n),false)==ACCEPTED);
        String[] expected={"😀","","x\r"};int seen=0;
        for(int i=0;i<32;i++){
            var d=broker.drive();
            if(d.action()==READ_CHUNK){
                n=System.in.read(buf);check(broker.completeChunk(d.ticket(),n<0?null:Arrays.copyOf(buf,n),false)==ACCEPTED);continue;
            }
            check(d.action()==PUBLISHED);var r=broker.poll(active);
            if(r.status()==EOF){check(seen==3);broker.revoke();check(broker.quiescent());System.out.println("PASS actual broker OS pipe with cancelled first read");return;}
            check(r.status()==RECORD&&seen<3&&r.record().equals(expected[seen++]));check(broker.request(active).status()==PENDING);
        }
        throw new AssertionError("pipe did not finish");
    }

    private static void levelWake(){
        for(boolean first:new boolean[]{false,true})for(int outcome=0;outcome<4;outcome++){
            var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);var a=g.begin();var p=g.drive();check(g.wakeToken()==null);
            if(first)check(g.retire(a.token())&&g.wakeToken()==null);
            byte[] data=outcome==0?new byte[]{88,10}:outcome==3?new byte[]{(byte)255,10}:null;
            check(g.completeChunk(p.ticket(),data,outcome==2)==ACCEPTED);
            if(outcome!=2)check(g.wakeToken()==null&&g.drive().action()==PUBLISHED);
            if(!first)check(g.wakeToken()==null&&g.retire(a.token()));
            check(g.wakeToken()==a.token()&&g.wakeToken()==a.token());
            check(g.completeChunk(p.ticket(),null,false)==STALE&&g.wakeToken()==a.token());
            check(g.dispatch(a.token()).status()==(outcome==0?RECORD:outcome==1?EOF:outcome==2?SOURCE_FAILURE:INVALID_RECORD));
            check(g.wakeToken()==null&&g.dispatch(a.token()).status()==STALE_LEASE);
        }
        var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);var a=g.begin();var p=g.drive();check(g.retire(a.token()));
        check(g.completeChunk(p.ticket(),new byte[]{88,10},false)==ACCEPTED&&g.drive().action()==PUBLISHED&&g.wakeToken()==a.token());
        check(g.abandon(a.token())&&g.wakeToken()==null);var b=g.begin();check(b.result().status()==RECORD&&b.result().record().equals("X"));
        System.out.println("PASS level wake token: terminal callbacks, repeated observation, abandonment");
    }
    private static void continuationGate(){
        for(boolean retiredFirst:new boolean[]{false,true}){
            var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);
            var foreign=new StdinDescriptorBroker.StdinReadContinuation(8,8);
            var a=g.begin();var l=a.token();var p=g.drive();
            check(a.result().status()==PENDING&&p.action()==READ_CHUNK);
            var other=foreign.begin().token();check(!g.retire(other)&&g.dispatch(other).status()==STALE_LEASE);
            check(g.begin().result().status()==READ_BUSY);
            if(retiredFirst)check(g.retire(l)&&g.dispatch(l).status()==PENDING);
            check(g.completeChunk(p.ticket(),new byte[]{65,10,66,10},false)==ACCEPTED&&g.drive().action()==PUBLISHED);
            if(!retiredFirst)check(g.dispatch(l).status()==PENDING&&g.retire(l));
            var r=g.dispatch(l);check(r.status()==RECORD&&r.record().equals("A"));
            check(g.dispatch(l).status()==STALE_LEASE&&!g.retire(l));
            var b=g.begin();check(b.result().status()==PENDING&&g.drive().action()==PUBLISHED&&g.retire(b.token()));
            r=g.dispatch(b.token());check(r.status()==RECORD&&r.record().equals("B"));
            var e=g.begin();var q=g.drive();check(q.action()==READ_CHUNK&&g.retire(e.token()));
            check(g.completeChunk(q.ticket(),null,false)==ACCEPTED&&g.drive().action()==PUBLISHED);
            check(g.dispatch(e.token()).status()==EOF&&g.begin().result().status()==EOF);
        }
        for(boolean published:new boolean[]{false,true}){
            var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);var a=g.begin();var p=g.drive();
            if(published)check(g.completeChunk(p.ticket(),new byte[]{88,10},false)==ACCEPTED&&g.drive().action()==PUBLISHED);
            check(g.abandon(a.token())&&g.dispatch(a.token()).status()==STALE_LEASE);
            check(g.begin().result().status()==READ_BUSY&&g.retire(a.token()));
            var b=g.begin();
            if(published)check(b.result().status()==RECORD&&b.result().record().equals("X"));
            else{
                check(b.result().status()==PENDING&&g.drive().action()==IDLE);
                check(g.completeChunk(p.ticket(),new byte[]{88,10},false)==ACCEPTED&&g.drive().action()==PUBLISHED);
                check(g.retire(b.token()));var r=g.dispatch(b.token());check(r.status()==RECORD&&r.record().equals("X"));
            }
        }
        for(boolean carrierFirst:new boolean[]{false,true}){
            var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);var a=g.begin();var p=g.drive();g.revoke();
            check(!g.quiescent()&&g.dispatch(a.token()).status()==STALE_LEASE);
            if(carrierFirst)check(g.retire(a.token())&&!g.quiescent());
            check(g.completeChunk(p.ticket(),new byte[]{65},false)==ACCEPTED);
            if(!carrierFirst)check(!g.quiescent()&&g.retire(a.token()));
            check(g.quiescent()&&g.begin().result().status()==REVOKED);
        }
        var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);var a=g.begin();var p=g.drive();
        check(g.retire(a.token())&&g.completeChunk(p.ticket(),null,true)==ACCEPTED);
        check(g.dispatch(a.token()).status()==SOURCE_FAILURE&&g.dispatch(a.token()).status()==STALE_LEASE);
        check(g.begin().result().status()==SOURCE_FAILURE);
        System.out.println("PASS continuation gate: both orders, cross/stale token, abandonment, EOF, transport failure, revoke");
    }


    private static void queuedWakeAuthority(){
        for(int outcome:new int[]{0,1,2}){
            var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);
            var a=g.begin();var p=g.drive();check(g.retire(a.token()));
            check(g.completeChunk(p.ticket(),outcome==0?new byte[]{88,10}:null,outcome==2)==ACCEPTED);
            if(outcome!=2)check(g.drive().action()==PUBLISHED);
            var queued=g.wakeToken();check(queued==a.token());
            g.revoke();check(g.wakeToken()==null&&g.quiescent());
            check(g.dispatch(queued).status()==STALE_LEASE&&!g.retire(queued));
            check(g.begin().result().status()==REVOKED);
        }
        var g=new StdinDescriptorBroker.StdinReadContinuation(8,8);
        var a=g.begin();var p=g.drive();check(g.retire(a.token()));
        check(g.completeChunk(p.ticket(),new byte[]{65,10,66,10},false)==ACCEPTED&&g.drive().action()==PUBLISHED);
        var queued=g.wakeToken();check(queued==a.token()&&g.dispatch(queued).record().equals("A"));
        var b=g.begin();check(b.result().status()==PENDING&&g.drive().action()==PUBLISHED&&g.retire(b.token()));
        check(g.dispatch(queued).status()==STALE_LEASE&&!g.retire(queued)&&g.wakeToken()==b.token());
        check(g.dispatch(b.token()).record().equals("B"));g.revoke();check(g.quiescent());
        System.out.println("PASS queued wake revocation and successor authority");
    }



    private static void streamDemandCancellation(){
        for(int order=0;order<3;order++)for(int outcome=0;outcome<4;outcome++){
            var g=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
            var other=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
            var l=g.open();var op=g.next(l.token());var p=g.drive();var foreign=other.next(other.open().token());
            check(!g.abandon(foreign.token())&&!g.abandon(null));
            byte[] bytes=outcome==0?new byte[]{88,10,89,10}:outcome==3?new byte[]{(byte)255,10}:null;
            if(order!=0){check(g.completeChunk(p.ticket(),bytes,outcome==2)==ACCEPTED);
                if(outcome!=2)check(g.drive().action()==PUBLISHED);}
            if(order==2)check(g.retire(op.token())&&g.wakeToken()==op.token());
            check(g.abandon(op.token())&&!g.abandon(op.token())&&g.wakeToken()==null);
            check(g.dispatch(op.token()).status()==STALE_LEASE);
            if(order!=2)check(g.next(l.token()).result().status()==READ_BUSY&&g.retire(op.token()));
            check(g.open().status()==CONSUMER_BUSY);
            if(order==0)check(g.drive().action()==IDLE&&g.completeChunk(p.ticket(),bytes,outcome==2)==ACCEPTED);
            var next=g.next(l.token());var result=next.result();
            if(result.status()==PENDING){
                check(next.token()!=op.token()&&g.retire(next.token())&&g.drive().action()==PUBLISHED);
                check(g.wakeToken()==next.token()&&!g.abandon(op.token()));
                result=g.dispatch(next.token());check(!g.abandon(next.token()));
            }
            check(result.status()==(outcome==0?RECORD:outcome==1?EOF:outcome==2?SOURCE_FAILURE:INVALID_RECORD));
            if(outcome==0){
                check(result.record().equals("X"));var tail=g.next(l.token());
                check(tail.result().status()==PENDING&&g.retire(tail.token())&&g.drive().action()==PUBLISHED);
                check(g.dispatch(tail.token()).record().equals("Y")&&g.close(l.token()));
            }else check(g.next(l.token()).result().status()==STALE_LEASE);
            check(g.completeChunk(p.ticket(),null,false)==STALE);g.revoke();check(g.quiescent());
            other.revoke();check(other.retire(foreign.token())&&other.quiescent());
        }
        for(boolean revoke:new boolean[]{false,true}){
            var g=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
            var l=g.open();var op=g.next(l.token());var p=g.drive();check(g.abandon(op.token()));
            if(revoke)g.revoke();else check(g.close(l.token()));
            check(!g.quiescent()&&g.open().status()==READ_BUSY&&g.retire(op.token()));
            check(g.completeChunk(p.ticket(),new byte[]{88,10},false)==ACCEPTED);
            if(!revoke){var n=g.next(g.open().token());check(n.result().status()==PENDING&&g.retire(n.token()));
                check(g.drive().action()==PUBLISHED&&g.dispatch(n.token()).record().equals("X"));g.revoke();}
            check(g.quiescent());
        }
        System.out.println("PASS per-demand stream cancellation: 12 outcome/order cases and close/revoke fences");
    }


    private static void heldStreamSelection(){
        for(int outcome=0;outcome<4;outcome++){
            var g=new StdinDescriptorBroker.StdinStreamContinuation(8,16);var l=g.open();
            var a=g.reserveNext(l.token());check(a.result().status()==PENDING&&a.token()!=null);
            var p=g.drive();check(p.action()==READ_CHUNK);
            byte[] bytes=outcome==0?new byte[]{88,10,89,10}:outcome==3?new byte[]{(byte)255,10}:null;
            check(g.completeChunk(p.ticket(),bytes,outcome==2)==ACCEPTED);
            if(outcome!=2)check(g.drive().action()==PUBLISHED);
            check(g.retire(a.token())&&g.wakeToken()==a.token()&&g.abandon(a.token()));
            var b=g.reserveNext(l.token());check(b.result().status()==PENDING&&b.token()!=a.token()&&g.wakeToken()==null);
            check(g.dispatch(b.token()).status()==PENDING&&g.drive().action()==IDLE);
            check(g.next(l.token()).result().status()==READ_BUSY&&g.reserveNext(l.token()).result().status()==READ_BUSY);
            check(g.retire(b.token())&&g.wakeToken()==b.token()&&g.abandon(b.token()));
            check(g.dispatch(b.token()).status()==STALE_LEASE);
            var c=g.reserveNext(l.token());check(c.result().status()==PENDING&&c.token()!=b.token());
            check(!g.abandon(a.token())&&!g.retire(b.token())&&g.retire(c.token()));
            check(g.wakeToken()==c.token()&&g.dispatch(b.token()).status()==STALE_LEASE);
            var r=g.dispatch(c.token());check(r.status()==(outcome==0?RECORD:outcome==1?EOF:outcome==2?SOURCE_FAILURE:INVALID_RECORD));
            check(g.dispatch(c.token()).status()==STALE_LEASE);
            if(outcome==0){check(r.record().equals("X"));var d=g.next(l.token());
                check(d.result().status()==PENDING&&g.retire(d.token())&&g.drive().action()==PUBLISHED);
                check(g.dispatch(d.token()).record().equals("Y")&&g.close(l.token()));
            }else check(g.reserveNext(l.token()).result().status()==STALE_LEASE);
            g.revoke();check(g.quiescent());
        }
        System.out.println("PASS held stream selection: staged record and terminal outcomes remain unconsumed until commit");
    }


    private static void heldSelectTwoDescriptorLoserRetirement(){
        for(int outcome=0;outcome<4;outcome++)for(boolean retireFirst:new boolean[]{false,true}){
            var winner=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
            var loser=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
            var wl=winner.open();var ll=loser.open();
            var w=winner.reserveNext(wl.token());var old=loser.reserveNext(ll.token());
            check(w.result().status()==PENDING&&old.result().status()==PENDING);
            var wp=winner.drive();var lp=loser.drive();
            check(wp.action()==READ_CHUNK&&lp.action()==READ_CHUNK);
            check(loser.completeChunk(wp.ticket(),null,false)==STALE);
            check(winner.dispatch(old.token()).status()==STALE_LEASE);
            check(winner.retire(w.token()));
            check(winner.completeChunk(wp.ticket(),new byte[]{87,10},false)==ACCEPTED&&winner.drive().action()==PUBLISHED);
            check(winner.dispatch(w.token()).record().equals("W"));
            check(loser.abandon(old.token())&&loser.dispatch(old.token()).status()==STALE_LEASE);
            check(loser.reserveNext(ll.token()).result().status()==READ_BUSY);
            byte[] bytes=outcome==0?new byte[]{88,10}:outcome==3?new byte[]{(byte)255,10}:null;
            if(retireFirst)check(loser.retire(old.token()));
            else{check(loser.completeChunk(lp.ticket(),bytes,outcome==2)==ACCEPTED);check(loser.drive().action()==IDLE);
                check(loser.reserveNext(ll.token()).result().status()==READ_BUSY&&loser.retire(old.token()));}
            var next=loser.reserveNext(ll.token());check(next.result().status()==PENDING&&next.token()!=old.token());
            if(retireFirst){check(loser.drive().action()==IDLE);check(loser.completeChunk(lp.ticket(),bytes,outcome==2)==ACCEPTED);}
            check(loser.wakeToken()==null&&loser.dispatch(next.token()).status()==PENDING);
            check(!loser.retire(old.token())&&!loser.abandon(old.token()));
            if(outcome!=2)check(loser.drive().action()==PUBLISHED);
            check(loser.retire(next.token())&&loser.wakeToken()==next.token());
            var result=loser.dispatch(next.token());
            check(result.status()==(outcome==0?RECORD:outcome==1?EOF:outcome==2?SOURCE_FAILURE:INVALID_RECORD));
            if(outcome==0)check(result.record().equals("X"));
            check(loser.dispatch(next.token()).status()==STALE_LEASE&&loser.completeChunk(lp.ticket(),null,false)==STALE);
            winner.revoke();loser.revoke();check(winner.quiescent()&&loser.quiescent());
        }
        for(boolean carrierFirst:new boolean[]{false,true}){
            var g=new StdinDescriptorBroker.StdinStreamContinuation(8,8);var l=g.open();var op=g.reserveNext(l.token());var p=g.drive();
            check(op.result().status()==PENDING&&p.action()==READ_CHUNK);
            g.revoke();check(g.dispatch(op.token()).status()==STALE_LEASE&&!g.quiescent());
            if(carrierFirst){check(g.retire(op.token()));check(!g.quiescent());}
            check(g.completeChunk(p.ticket(),new byte[]{88,10},false)==ACCEPTED);
            if(!carrierFirst){check(!g.quiescent());check(g.retire(op.token()));}
            check(g.quiescent()&&g.open().status()==REVOKED);
        }
        System.out.println("PASS held select: eight loser outcome/order cases and two revoke retirement orders");
    }


    private static void pairSelectionCommit(){
        for(boolean reverse:new boolean[]{false,true})for(boolean loserRetired:new boolean[]{false,true})for(int outcome=0;outcome<4;outcome++){
            var a=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
            var b=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
            var al=a.open();var bl=b.open();var ao=a.reserveNext(al.token());var bo=b.reserveNext(bl.token());
            var w=reverse?b:a;var l=reverse?a:b;var wt=reverse?bo.token():ao.token();var lt=reverse?ao.token():bo.token();
            var ll=reverse?al.token():bl.token();var wp=w.drive();var lp=l.drive();
            check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(w,wt,l,lt).status()==PENDING);
            check(w.completeChunk(wp.ticket(),new byte[]{88,10},false)==ACCEPTED&&w.drive().action()==PUBLISHED);
            byte[] bytes=outcome==0?new byte[]{89,10}:outcome==3?new byte[]{(byte)255,10}:null;
            check(l.completeChunk(lp.ticket(),bytes,outcome==2)==ACCEPTED);
            if(outcome!=2)check(l.drive().action()==PUBLISHED);
            check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(w,wt,l,lt).status()==PENDING);
            check(w.retire(wt));if(loserRetired)check(l.retire(lt));
            check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(w,wt,w,wt).status()==STALE_LEASE);
            check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(w,wt,l,wt).status()==STALE_LEASE&&w.wakeToken()==wt);
            check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(w,wt,l,lt).record().equals("X"));
            check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(w,wt,l,lt).status()==STALE_LEASE);
            check(l.dispatch(lt).status()==STALE_LEASE);
            if(!loserRetired)check(l.reserveNext(ll).result().status()==READ_BUSY&&l.retire(lt));
            var n=l.reserveNext(ll);check(n.result().status()==PENDING&&n.token()!=lt&&l.retire(n.token()));
            check(l.wakeToken()==n.token());var r=l.dispatch(n.token());
            check(r.status()==(outcome==0?RECORD:outcome==1?EOF:outcome==2?SOURCE_FAILURE:INVALID_RECORD));
            if(outcome==0)check(r.record().equals("Y"));
            w.revoke();l.revoke();check(w.quiescent()&&l.quiescent());
        }
        var a=new StdinDescriptorBroker.StdinStreamContinuation(8,8);var b=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
        var al=a.open();var bl=b.open();var ao=a.reserveNext(al.token());var bo=b.next(bl.token());
        var p=a.drive();check(a.completeChunk(p.ticket(),new byte[]{88,10},false)==ACCEPTED&&a.drive().action()==PUBLISHED&&a.retire(ao.token()));
        check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(a,ao.token(),b,bo.token()).status()==STALE_LEASE&&a.wakeToken()==ao.token());
        check(b.abandon(bo.token())&&b.retire(bo.token()));var fresh=b.reserveNext(bl.token());
        check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(a,ao.token(),b,bo.token()).status()==STALE_LEASE);
        check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(a,ao.token(),b,fresh.token()).record().equals("X"));
        check(b.retire(fresh.token()));a.revoke();b.revoke();check(a.quiescent()&&b.quiescent());
        System.out.println("PASS pair selection commit: 16 histories, exact held tokens, retirement and loser replay");
    }


    private static void sharedDescriptorGate(){
        for(boolean retireFirst:new boolean[]{false,true}){
            var g=new StdinDescriptorBroker.StdinStreamContinuation(8,16);var a=g.beginRead();
            check(a.result().status()==PENDING&&g.open().status()==READ_BUSY&&g.beginRead().result().status()==READ_BUSY);
            var physical=g.drive();check(physical.action()==READ_CHUNK);
            if(retireFirst)check(g.retire(a.token()));
            check(g.abandon(a.token())&&g.dispatch(a.token()).status()==STALE_LEASE);
            if(!retireFirst)check(g.open().status()==READ_BUSY&&g.retire(a.token()));
            var s=g.open();check(s.status()==OK&&g.beginRead().result().status()==CONSUMER_BUSY);
            var b=g.reserveNext(s.token());check(b.result().status()==PENDING&&b.token()!=a.token());
            check(g.drive().action()==IDLE&&!g.retire(a.token()));
            check(g.completeChunk(physical.ticket(),new byte[]{97,10,98,10,99,10},false)==ACCEPTED);
            check(g.drive().action()==PUBLISHED&&g.retire(b.token())&&g.dispatch(b.token()).record().equals("a"));
            check(g.beginRead().result().status()==CONSUMER_BUSY&&g.close(s.token()));
            var c=g.beginRead();check(c.result().status()==PENDING&&g.retire(c.token()));
            check(g.drive().action()==PUBLISHED&&g.dispatch(c.token()).record().equals("b"));
            var t=g.open();var d=g.next(t.token());check(d.result().status()==PENDING&&g.retire(d.token()));
            check(g.drive().action()==PUBLISHED&&g.dispatch(d.token()).record().equals("c")&&g.close(t.token()));
            var e=g.reserveRead();check(e.result().status()==PENDING&&g.retire(e.token()));var q=g.drive();
            check(q.action()==READ_CHUNK&&g.completeChunk(q.ticket(),null,false)==ACCEPTED);
            check(g.drive().action()==PUBLISHED&&g.dispatch(e.token()).status()==EOF);
            var f=g.beginRead();check(f.result().status()==PENDING&&g.retire(f.token())&&g.dispatch(f.token()).status()==EOF);
            g.revoke();check(g.quiescent());
        }
        var a=new StdinDescriptorBroker.StdinStreamContinuation(8,8);var b=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
        var x=a.reserveRead();var y=b.reserveRead();var ap=a.drive();var bp=b.drive();
        check(a.completeChunk(ap.ticket(),new byte[]{120,10},false)==ACCEPTED&&a.drive().action()==PUBLISHED&&a.retire(x.token()));
        check(b.completeChunk(bp.ticket(),new byte[]{121,10},false)==ACCEPTED&&b.drive().action()==PUBLISHED);
        check(StdinDescriptorBroker.StdinStreamContinuation.commitPair(a,x.token(),b,y.token()).record().equals("x"));
        check(b.open().status()==READ_BUSY&&b.retire(y.token()));var s=b.open();var z=b.reserveNext(s.token());
        check(b.retire(z.token())&&b.dispatch(z.token()).record().equals("y")&&b.close(s.token()));
        a.revoke();b.revoke();check(a.quiescent()&&b.quiescent());
        System.out.println("PASS shared descriptor gate: one-shot/stream handoff, physical replay and selection");
    }


    private static void multiSelectionCommit(){
        for(int winner=0;winner<3;winner++){
            var a=new StdinDescriptorBroker.StdinStreamContinuation(8,8);var b=new StdinDescriptorBroker.StdinStreamContinuation(8,8);var c=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
            var gates=new StdinDescriptorBroker.StdinStreamContinuation[]{a,b,c};var bl=b.open();
            var arms=new StdinDescriptorBroker.StdinStreamContinuation.Arm[]{
                new StdinDescriptorBroker.StdinStreamContinuation.Arm(a,a.reserveRead().token()),
                new StdinDescriptorBroker.StdinStreamContinuation.Arm(b,b.reserveNext(bl.token()).token()),
                new StdinDescriptorBroker.StdinStreamContinuation.Arm(c,c.reserveRead().token())};
            for(int i=0;i<3;i++){var q=gates[i].drive();check(gates[i].completeChunk(q.ticket(),new byte[]{(byte)(97+i),10},false)==ACCEPTED&&gates[i].drive().action()==PUBLISHED);}
            check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(arms,winner).status()==PENDING);
            check(gates[winner].retire(arms[winner].op()));var last=arms[2];arms[2]=null;
            check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(arms,winner).status()==STALE_LEASE);
            arms[2]=arms[0];check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(arms,winner).status()==STALE_LEASE);
            arms[2]=last;check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(arms,3).status()==STALE_LEASE);
            check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(new StdinDescriptorBroker.StdinStreamContinuation.Arm[65],0).status()==STALE_LEASE);
            check(gates[winner].wakeToken()==arms[winner].op());
            check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(arms,winner).record().equals(String.valueOf((char)(97+winner))));
            check(StdinDescriptorBroker.StdinStreamContinuation.commitMany(arms,winner).status()==STALE_LEASE);
            for(int i=0;i<3;i++)if(i!=winner){
                check(gates[i].dispatch(arms[i].op()).status()==STALE_LEASE&&gates[i].retire(arms[i].op()));
                var n=i==1?b.reserveNext(bl.token()):gates[i].beginRead();
                check(gates[i].retire(n.token())&&gates[i].dispatch(n.token()).record().equals(String.valueOf((char)(97+i))));
            }
            check(b.close(bl.token()));for(var g:gates){g.revoke();check(g.quiescent());}
        }
        System.out.println("PASS multi selection commit: mixed arms, all winners, preflight and loser replay");
    }

    private static void persistentStreamGate(){
        var g=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
        var other=new StdinDescriptorBroker.StdinStreamContinuation(8,16);
        var s=g.open();check(s.status()==OK);var a=g.next(s.token());check(a.result().status()==PENDING);
        var fo=other.next(other.open().token());check(!g.retire(fo.token())&&g.dispatch(fo.token()).status()==STALE_LEASE);
        var p=g.drive();check(p.action()==READ_CHUNK&&g.next(s.token()).result().status()==READ_BUSY);
        check(g.completeChunk(p.ticket(),new byte[]{65,10,66,10,67,10},false)==ACCEPTED&&g.drive().action()==PUBLISHED);
        check(g.wakeToken()==null&&g.retire(a.token())&&g.wakeToken()==a.token());
        check(g.dispatch(a.token()).record().equals("A"));
        var b=g.next(s.token());check(b.result().status()==PENDING&&b.token()!=a.token());
        check(!g.retire(a.token())&&g.dispatch(a.token()).status()==STALE_LEASE);
        check(g.retire(b.token())&&g.drive().action()==PUBLISHED&&g.wakeToken()==b.token());
        check(g.dispatch(a.token()).status()==STALE_LEASE&&g.dispatch(b.token()).record().equals("B"));
        var c=g.next(s.token());check(c.result().status()==PENDING&&g.drive().action()==PUBLISHED);
        check(g.close(s.token())&&g.open().status()==READ_BUSY&&g.dispatch(c.token()).status()==STALE_LEASE);
        check(g.retire(c.token()));var next=g.open();check(next.status()==OK);
        check(!g.close(s.token())&&g.next(s.token()).result().status()==STALE_LEASE);
        check(g.next(next.token()).result().record().equals("C"));
        var e=g.next(next.token());check(e.result().status()==PENDING&&g.retire(e.token()));var q=g.drive();
        check(g.completeChunk(q.ticket(),null,false)==ACCEPTED&&g.drive().action()==PUBLISHED);
        check(g.dispatch(e.token()).status()==EOF&&g.next(next.token()).result().status()==STALE_LEASE);
        check(g.next(g.open().token()).result().status()==EOF);g.revoke();check(g.quiescent());
        other.revoke();check(other.retire(fo.token())&&other.quiescent());
        for(boolean first:new boolean[]{false,true}){
            var x=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
            var l=x.open();var op=x.next(l.token());var t=x.drive();
            x.revoke();check(!x.quiescent()&&x.dispatch(op.token()).status()==STALE_LEASE);
            if(first)check(x.retire(op.token())&&!x.quiescent());
            check(x.completeChunk(t.ticket(),new byte[]{88,10},false)==ACCEPTED);
            if(!first)check(!x.quiescent()&&x.retire(op.token()));
            check(x.quiescent()&&x.open().status()==REVOKED);
        }
        for(boolean first:new boolean[]{false,true}){
            var x=new StdinDescriptorBroker.StdinStreamContinuation(8,8);
            var l=x.open();var op=x.next(l.token());var t=x.drive();
            if(first)check(x.retire(op.token()));
            check(x.completeChunk(t.ticket(),null,true)==ACCEPTED);
            if(!first)check(x.retire(op.token()));
            check(x.wakeToken()==op.token()&&x.dispatch(op.token()).status()==SOURCE_FAILURE);
            check(x.next(l.token()).result().status()==STALE_LEASE);x.revoke();check(x.quiescent());
        }
        System.out.println("PASS persistent stream gate: FIFO, exact demand identity, terminal and dual retirement");
    }

    public static void main(String[] args) throws java.io.IOException {
        if(args.length>0){actualPipe();return;}
        continuationGate();
        levelWake();
        queuedWakeAuthority();
        heldStreamSelection();
        heldSelectTwoDescriptorLoserRetirement();
        streamDemandCancellation();
        pairSelectionCommit();
        sharedDescriptorGate();
        multiSelectionCommit();
        persistentStreamGate();
        byte[] input="😀\r\n\nlast".getBytes(StandardCharsets.UTF_8);
        for(int cut=1;cut<6;cut++) {
            var b=new StdinDescriptorBroker(8,16); var a=b.claim(STREAM).token();
            check(b.request(a).status()==PENDING); var t=b.drive(); check(t.action()==READ_CHUNK);
            check(b.drive().action()==IDLE && b.cancel(a));
            byte[] prefix=Arrays.copyOf(input,cut);
            check(b.completeChunk(t.ticket(),prefix,false)==ACCEPTED); Arrays.fill(prefix,(byte)99);
            check(b.drive().action()==IDLE && b.retainedBytes()==cut);
            var s=b.claim(STREAM).token(); check(b.request(s).status()==PENDING);
            var u=b.drive(); check(u.action()==READ_CHUNK && u.ticket()!=t.ticket());
            check(b.completeChunk(t.ticket(),new byte[]{10},false)==STALE);
            check(b.completeChunk(u.ticket(),Arrays.copyOfRange(input,cut,input.length),false)==ACCEPTED);
            check(b.drive().action()==PUBLISHED && b.poll(a).status()==STALE_LEASE);
            var r=b.poll(s); check(r.status()==RECORD && r.record().equals("😀"));
            check(b.request(s).status()==PENDING && b.drive().action()==PUBLISHED);
            r=b.poll(s); check(r.status()==RECORD && r.record().isEmpty());
            check(b.request(s).status()==PENDING); var v=b.drive(); check(v.action()==READ_CHUNK);
            check(b.completeChunk(v.ticket(),null,false)==ACCEPTED && b.drive().action()==PUBLISHED);
            r=b.poll(s); check(r.status()==RECORD && r.record().equals("last"));
            check(b.request(s).status()==PENDING && b.drive().action()==PUBLISHED && b.poll(s).status()==EOF);
            b.revoke();check(b.quiescent() && b.retainedBytes()==0);
        }
        var x=new StdinDescriptorBroker(8,4);var y=new StdinDescriptorBroker(8,4);
        var a=x.claim(READ).token();var b=y.claim(READ).token();x.request(a);y.request(b);
        var p=x.drive();var q=y.drive();check(p.ticket()!=q.ticket());
        check(x.completeChunk(q.ticket(),new byte[]{10},false)==STALE);
        x.revoke();check(!x.quiescent());check(x.completeChunk(p.ticket(),input,false)==ACCEPTED && x.quiescent());
        check(y.completeChunk(q.ticket(),input,false)==ACCEPTED && y.poll(b).status()==SOURCE_FAILURE);
        y.revoke();check(y.quiescent());
        var z=new StdinDescriptorBroker(8,8);var l=z.claim(READ).token();z.request(l);var c=z.drive();
        check(z.completeChunk(c.ticket(),new byte[]{65},false)==ACCEPTED);z.revoke();check(z.quiescent() && z.retainedBytes()==0);
        var bad=new StdinDescriptorBroker(8,8);var k=bad.claim(READ).token();bad.request(k);var w=bad.drive();
        check(bad.completeChunk(w.ticket(),new byte[]{(byte)255,10,115,101,99,114,101,116},false)==ACCEPTED);
        check(bad.drive().action()==PUBLISHED && bad.retainedBytes()==0 && bad.poll(k).status()==INVALID_RECORD);
        check(bad.request(bad.claim(READ).token()).status()==INVALID_RECORD&&bad.drive().action()==IDLE);
        System.out.println("PASS 5 split/cancel histories, defensive copy, cross/stale tickets, EOF, revoke, quota, UTF-8");
    }
}
