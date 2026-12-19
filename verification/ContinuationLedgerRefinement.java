package dev.oreslang.runtime;

// Independent finite sequential model of the production ledger, not a scheduler proof.
public final class ContinuationLedgerRefinement {
    static final int WORDS=38416;
    static void need(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    static final class Model {
        final int[] state=new int[3], lane=new int[3], invoked=new int[3], released=new int[3];
        boolean ordinary,all;
        long generation=1,sequence=0;
        int queued(){int n=0;for(int s:state)if(s==1)n++;return n;}
        boolean admit(int i,int l){
            if(all||(ordinary&&l==0)||queued()==2)return false;
            state[i]=1;lane[i]=l;sequence++;return true;
        }
        void seal(boolean terminal){if(!ordinary){ordinary=true;generation++;}if(terminal)all=true;}
        boolean run(int i){
            if(state[i]!=1)return false;
            state[i]=2;released[i]++;
            if(!all&&(!ordinary||lane[i]==1))invoked[i]++;
            return true;
        }
        boolean close(int i){if(state[i]!=1)return false;state[i]=2;released[i]++;return true;}
    }
    static void check(ActorContinuationLedger ledger,Model m,int[] calls,int[] releases){
        var s=ledger.snapshot();
        need(s.generation()==m.generation&&s.lastSequence()==m.sequence,"generation/sequence");
        need(s.queued()==m.queued()&&s.running()==0,"physical accounting");
        need(ledger.retirementReady()==(m.all&&m.queued()==0),"retirement");
        need(!ledger.hasReleaseFailure(),"unexpected release failure");
        for(int i=0;i<3;i++)need(calls[i]==m.invoked[i]&&releases[i]==m.released[i],"identity settlement");
    }
    static ActorContinuationLedger.Admission admit(ActorContinuationLedger f,int i,int l,int[] calls,int[] releases){
        return f.admit(l==0?ActorContinuationLedger.Lane.ORDINARY:ActorContinuationLedger.Lane.SOURCE_TASK,
                ()->calls[i]++,()->releases[i]++);
    }
    static void run(int profile){
        int steps=0,calls=0,accepted=0,denied=0,executed=0,discarded=0,replay=0,cleanup=0;
        for(int word=0;word<WORDS;word++){
            var f=new ActorContinuationLedger(2);var m=new Model();
            var t=new ActorContinuationLedger.Admission[3];int[] invokes=new int[3],drops=new int[3];
            if(profile!=0){
                for(int i=0;i<2;i++){need(m.admit(i,i),"model setup");t[i]=admit(f,i,i,invokes,drops);}
                if(profile==2){m.seal(false);f.sealOrdinary();}
            }
            check(f,m,invokes,drops);int digits=word;
            for(int j=0;j<4;j++){
                int op=digits%14,i=op%3;digits/=14;
                if(op<6){
                    if(m.state[i]==0){
                        calls++;int l=op/3;boolean expected=m.admit(i,l);
                        ActorContinuationLedger.Admission actual=null;
                        try{actual=admit(f,i,l,invokes,drops);}
                        catch(IllegalStateException e){
                            need(e.getMessage().equals("actor continuation ledger admission sealed")||
                                 e.getMessage().equals("actor continuation ledger at capacity"),"unexpected denial");
                        }
                        need((actual!=null)==expected,"admission");
                        if(expected){t[i]=actual;need(actual.sequence()==m.sequence&&actual.generation()==m.generation,"receipt identity");accepted++;}
                        else denied++;
                    }
                }else if(op<9){
                    if(m.state[i]!=0){
                        calls++;int before=m.invoked[i];boolean expected=m.run(i),actual=true;
                        try{t[i].run();}catch(IllegalStateException e){
                            need(e.getMessage().startsWith("actor continuation receipt replay:"),"unexpected run failure");actual=false;
                        }
                        need(actual==expected,"run/replay");
                        if(!expected)replay++;
                        else if(m.invoked[i]>before){executed++;if(m.ordinary&&m.lane[i]==1)cleanup++;}
                        else discarded++;
                    }
                }else if(op<12){
                    if(m.state[i]!=0){calls++;if(m.close(i))discarded++;t[i].close();}
                }else{calls++;m.seal(op==13);if(op==13)f.sealAll();else f.sealOrdinary();}
                steps++;check(f,m,invokes,drops);
            }
            f.sealAll();m.seal(true);
            for(int i=0;i<3;i++)if(t[i]!=null){t[i].close();m.close(i);}
            check(f,m,invokes,drops);need(f.retirementReady(),"conditional retirement");
        }
        System.out.printf("JAVA_LEDGER_PASS profile=%d words=%d steps=%d calls=%d accepted=%d denied=%d executed=%d discarded=%d replay=%d post_stop_cleanup=%d%n",
            profile,WORDS,steps,calls,accepted,denied,executed,discarded,replay,cleanup);
    }
    static void quarantine(){
        var f=new ActorContinuationLedger(2);
        var failed=f.admit(ActorContinuationLedger.Lane.ORDINARY,()->{},()->{throw new IllegalStateException("test release failure");});
        var live=f.admit(ActorContinuationLedger.Lane.SOURCE_TASK,()->{});
        boolean rejected=false;try{failed.close();}catch(IllegalStateException e){rejected=e.getMessage().equals("test release failure");}
        need(rejected&&f.hasReleaseFailure()&&f.snapshot().running()==1,"quarantine");
        failed.close();f.sealAll();live.close();
        need(!f.retirementReady()&&f.snapshot().running()==1,"failed release must retain credit");
        System.out.println("JAVA_LEDGER_QUARANTINE_PASS cases=1");
    }
    public static void main(String[] args){for(int p=0;p<3;p++)run(p);quarantine();}
}
