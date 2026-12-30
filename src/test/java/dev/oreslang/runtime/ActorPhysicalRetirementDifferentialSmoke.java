package dev.oreslang.runtime;

/** Bounded sequential refinement: independent immutable-bitset oracle. */
final class ActorPhysicalRetirementDifferentialSmoke {
    private static final int CAP = 2;
    private record Model(int issued, int pending, boolean sealed, boolean retired, boolean failed) {}
    private record Move(Model next, boolean accepted) {}
    private static Move oracle(Model m, int op) {
        int issued=m.issued(), pending=m.pending();
        boolean sealed=m.sealed(), retired=m.retired(), failed=m.failed();
        boolean ok=false;
        if (op < 3) {
            int bit=1<<op;
            ok=(issued&bit)==0 && !sealed && !retired && !failed && Integer.bitCount(pending)<CAP;
            if(ok){issued|=bit;pending|=bit;}
        } else if(op<5) {
            int bit=1<<(op-3);
            ok=(pending&bit)!=0 && !failed;
            if(ok)pending&=~bit;
        } else if(op<7) {
            int bit=1<<(op-5);
            if((pending&bit)!=0)failed=true;
        } else if(op==7) {
            sealed=true;ok=true;
        } else if(op==8) {
            ok=sealed&&!failed&&pending==0;
            retired|=ok;
        } // op 9 foreign settlement denied
        return new Move(new Model(issued,pending,sealed,retired,failed),ok);
    }

    public static void main(String[] args) {
        var foreign=new ActorPhysicalRetirementRegistry(1).register(ActorPhysicalRetirementRegistry.Kind.OTHER);
        var failure=new IllegalStateException("synthetic uncertain physical release");
        int comparisons=0;
        for(int history=0;history<100_000;history++){
            var r=new ActorPhysicalRetirementRegistry(CAP);
            var tickets=new ActorPhysicalRetirementRegistry.Receipt[3];
            Model m=new Model(0,0,false,false,false);
            int encoded=history;
            for(int depth=0;depth<5;depth++){
                int op=encoded%10;encoded/=10;
                Move expected=oracle(m,op);
                boolean actual=false;
                if(op<3){
                    // The harness does not replace an issued identity: it
                    // preserves old handles for duplicate/replay probes.
                    if(tickets[op]==null){
                        try{tickets[op]=r.register(ActorPhysicalRetirementRegistry.Kind.CHANNEL);actual=true;}
                        catch(IllegalStateException denied){actual=false;}
                    }
                }else if(op<5){
                    var ticket=tickets[op-3];
                    if(ticket!=null)actual=r.settle(ticket,null);
                }else if(op<7){
                    var ticket=tickets[op-5];
                    if(ticket!=null)actual=r.settle(ticket,failure);
                }else if(op==7){r.seal();actual=true;}
                else if(op==8){actual=r.tryRetire();}
                else actual=r.settle(foreign,null);
                m=expected.next();
                var s=r.snapshot();
                if(actual!=expected.accepted() || s.pending()!=Integer.bitCount(m.pending())
                        || s.sealed()!=m.sealed() || s.retired()!=m.retired() || s.failed()!=m.failed()){
                    throw new AssertionError("history="+history+" depth="+depth+" op="+op+" expected="+expected+" actual="+actual+" snapshot="+s);
                }
                comparisons++;
            }
        }
        if(comparisons!=500_000)throw new AssertionError("comparison census "+comparisons);
        System.out.println("JAVA_PHYSICAL_RECEIPT_REFINEMENT_PASS histories=100000 comparisons=500000");
    }
}
