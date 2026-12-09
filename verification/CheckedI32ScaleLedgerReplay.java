package dev.oreslang.compiler;

public final class CheckedI32ScaleLedgerReplay {
    private record Key(int id) {}
    private static void require(boolean ok) { if(!ok)throw new AssertionError(); }
    public static void main(String[] args) {
        int[] alphabet={1,2,30,0,31,-1};
        long histories=0,observations=0;
        for(int encoded=0;encoded<46656;encoded++) {
            var ledger=new CheckedI32ScaleLedger<Key>();
            Key key=new Key(1),twin=new Key(1);
            ledger.observe(twin,30);
            require(!ledger.snapshot().containsKey(key));
            int state=encoded,expected=-1;
            for(int i=0;i<6;i++) {
                int value=alphabet[state%6];state/=6;
                var before=ledger.snapshot();Integer old=before.get(key);
                ledger.observe(key,value);
                int normalized=value>=1&&value<=30?value:-1;
                expected=i==0?normalized:expected==normalized?expected:-1;
                var after=ledger.snapshot();
                require(java.util.Objects.equals(after.get(key),expected>0?expected:null));
                require(after.get(twin)==30 && !after.containsKey(new Key(1)));
                require(java.util.Objects.equals(before.get(key),old));
                observations++;
            }
            histories++;
        }
        var ledger=new CheckedI32ScaleLedger<Key>();
        try {ledger.observe(null,1);throw new AssertionError();}catch(IllegalArgumentException expected){}
        try {ledger.snapshot().put(new Key(2),1);throw new AssertionError();}catch(UnsupportedOperationException expected){}
        System.out.printf("CHECKED_I32_SCALE_LEDGER_PASS histories=%d observations=%d controls=2%n",histories,observations);
    }
}
