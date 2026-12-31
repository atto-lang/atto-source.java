package dev.oreslang.runtime;
public final class ActorSlabLexicalCleanupProbe {
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void deny(Runnable f){try{f.run();throw new AssertionError("accepted");}catch(IllegalStateException expected){}}
    public static void main(String[] args){
        for(int i=0;i<128;i++){
            final byte value=(byte)i;
            try(var h=new ActorSlabTemporalHeap(65536,65536,2,2,2,2)){
                var a=h.allocate(4);var b=h.allocate(4);
                ActorSlabTemporalHeap.LoanView[] escaped=new ActorSlabTemporalHeap.LoanView[1];
                check(h.withLoan(a,ActorSlabTemporalHeap.Mode.WRITE,v->{escaped[0]=v;v.write(new byte[]{value});return 7;})==7);
                deny(()->escaped[0].read(new byte[1]));
                check(h.activeLoans()==0);
                RuntimeException marker=new RuntimeException("body");
                try {
                    h.withLoan(a,ActorSlabTemporalHeap.Mode.WRITE,v->{
                        deny(()->h.withLoan(a,ActorSlabTemporalHeap.Mode.READ,x->{throw new AssertionError("conflict admitted");}));
                        check(h.activeLoans()==1);
                        return h.withLoan(b,ActorSlabTemporalHeap.Mode.READ,w->{
                            h.close();check(h.activeLoans()==2&&h.liveObjects()==2);
                            byte[] out=new byte[1];v.read(out);check(out[0]==value);w.read(out);check(out[0]==0);
                            escaped[0]=w;throw marker;
                        });
                    });
                    throw new AssertionError("expected exception");
                }catch(RuntimeException e){check(e==marker);}
                check(h.activeLoans()==0&&h.liveObjects()==0);
                deny(()->escaped[0].read(new byte[1]));
            }
        }
        System.out.println("TEMPORAL_LEXICAL_CLEANUP_PASS nested_stop_throw=128");
    }
}
