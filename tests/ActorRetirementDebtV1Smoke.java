package dev.oreslang.runtime;
public final class ActorRetirementDebtV1Smoke {
    static void check(boolean ok){if(!ok)throw new AssertionError("retirement debt");}
    static void denied(Runnable r){boolean hit=false;try{r.run();}catch(IllegalStateException e){hit=true;}check(hit);}
    static void expect(ActorRetirementLedgerV1 p,int h,int a,int i,int c,int q,long bytes,boolean closing,boolean retired){
        var s=p.retirement_debt();
        check(s.capacity()==3&&s.free()+h+a+i+c+q==3);
        check(s.handlers()==h&&s.allocating()==a&&s.io()==i&&s.cancel_requested()==c&&s.callbacks()==q&&s.used_bytes()==bytes);
        check(s.closing()==closing&&s.retired()==retired&&s.can_retire()==(closing&&s.free()==3&&bytes==0));
    }
    public static void main(String[] args){
        int cases=0;
        for(int mode=0;mode<4;mode++)for(int n=0;n<64;n++){
            var p=new ActorRetirementLedgerV1(3,128);
            var h=p.begin_handler();expect(p,1,0,0,0,0,0,false,false);
            if((mode&1)!=0)p.close();
            var io=p.launch_io(h,n+1);
            if((mode&1)==0)p.close();
            expect(p,1,0,1,0,0,n+1,true,false);
            denied(()->p.begin_handler());check(!p.try_retire());
            if((mode&2)!=0){check(p.request_cancel(io));check(!p.request_cancel(io));expect(p,1,0,0,1,0,n+1,true,false);}
            p.finish_handler(h);check(!p.try_retire());
            p.complete_io(io);expect(p,0,0,0,0,1,n+1,true,false);check(!p.try_retire());
            p.start_callback(io);expect(p,1,0,0,0,0,n+1,true,false);check(!p.try_retire());
            p.finish_handler(io);expect(p,0,0,0,0,0,0,true,false);
            check(p.try_retire());expect(p,0,0,0,0,0,0,true,true);
            denied(()->p.complete_io(io));denied(()->p.launch_io(h,1));cases++;
        }
        check(cases==256);System.out.println("RETIREMENT_DEBT_PASS cases=256 guest=no");
    }
}
