package dev.oreslang.compiler;

import static dev.oreslang.compiler.CheckedI32RewriteLedger.Bounds;

public final class CheckedI32RewriteLedgerReplay {
    private record Key(int id) {}
    private static final Bounds ZERO=new Bounds(0,0), ONE=new Bounds(1,1), TWO=new Bounds(2,2);
    private static final Bounds MAX=new Bounds(Integer.MAX_VALUE,Integer.MAX_VALUE);
    private static void require(boolean ok) { if(!ok) throw new AssertionError(); }
    private static void observe(CheckedI32RewriteLedger<Key> l,Key k,int state) {
        switch(state) {
            case 0 -> l.observe(k,"+",ONE,ONE,ONE);
            case 1 -> l.observe(k,"*",TWO,TWO,TWO);
            case 2 -> l.observe(k,"+",MAX,ONE,ZERO);
            case 3 -> l.observe(k,"*",MAX,TWO,ZERO);
            case 4 -> l.observe(k,"+",null,ONE,ONE);
            case 5 -> l.observe(k,"-",ONE,ONE,ONE);
            default -> throw new AssertionError();
        }
    }
    public static void main(String[] args) {
        long histories=0, observations=0;
        for (int bits=0;bits<46656;bits++) {
            var l=new CheckedI32RewriteLedger<Key>();
            Key k=new Key(7), twin=new Key(7);
            require(!l.snapshot().contains(k));
            l.observe(twin,"+",ONE,ONE,ONE);
            int v=bits; boolean proven=true;
            for(int i=0;i<6;i++) {
                int state=v%6; v/=6;
                var old=l.snapshot(); boolean before=old.contains(k);
                observe(l,k,state); proven &= state<2;
                require(l.snapshot().contains(k)==proven);
                require(l.snapshot().contains(twin));
                require(old.contains(k)==before);
                require(!l.snapshot().contains(new Key(7)));
                observations++;
            }
            histories++;
        }
        var l=new CheckedI32RewriteLedger<Key>(); Key k=new Key(1);
        l.observe(k,"+",ONE,ONE,ONE);
        try { l.snapshot().clear(); throw new AssertionError(); } catch(UnsupportedOperationException expected) {}
        try { l.observe(null,"+",ONE,ONE,ONE); throw new AssertionError(); } catch(IllegalArgumentException expected) {}
        System.out.printf("CHECKED_I32_REWRITE_LEDGER_PASS histories=%d observations=%d controls=2%n",histories,observations);
    }
}
