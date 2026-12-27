package dev.oreslang.binding;
import static dev.oreslang.binding.MetadataPlanV1.*;
public final class MetadataPlanV1Test {
    static void require(boolean v) { if (!v) throw new AssertionError(); }
    public static void main(String[] args) {
        MetadataSchemaV1Test.main(args);
        MetadataPermutationV1Test.main(args);
        Slot[] schema=new Slot[CAP];
        for(int i=0;i<CAP;i++) schema[i]=new Slot("s"+i,Type.I64,true);
        int all=(1<<CAP)-1, checks=0;
        for(int mask=0;mask<=all;mask++) for(int reverse=0;reverse<2;reverse++) {
            Item[] items=new Item[Integer.bitCount(mask)]; int[] expected=new int[items.length]; int n=0;
            for(int i=0;i<CAP;i++) { int j=reverse==0?i:CAP-1-i; if((mask&(1<<j))!=0){items[n]=new Item("s"+j,Type.I64);expected[n++]=j;} }
            Plan p=build(schema,items,new String[]{"args"});
            require(p.status==Status.OK && p.supplied==n && p.defaults==(all^mask));
            int seen=0;for(int i=0;i<n;i++){require(p.slotAt(i)==expected[i]);seen|=1<<p.slotAt(i);}
            require(seen==mask && (seen&p.defaults)==0 && (seen|p.defaults)==all);checks++;
        }
        Item[] empty={};String[] ordinary={"args"};
        for(int i=0;i<CAP;i++){Slot old=schema[i];schema[i]=new Slot(old.name(),old.type(),false);require(build(schema,empty,ordinary).status==Status.MISSING);schema[i]=old;}
        require(build(schema,new Item[]{new Item("s0",Type.I64),new Item("s0",Type.I64)},ordinary).status==Status.DUPLICATE);
        require(build(schema,new Item[]{new Item("s0",Type.STRING)},ordinary).status==Status.TYPE);
        require(build(schema,new Item[]{new Item("args",Type.I64)},ordinary).status==Status.UNKNOWN);
        require(build(new Slot[]{new Slot("args",Type.I64,true)},empty,ordinary).status==Status.SCHEMA);
        require(build(new Slot[]{new Slot("self",Type.I64,true)},empty,ordinary).status==Status.SCHEMA);
        require(build(new Slot[17],empty,ordinary).status==Status.LIMIT);
        require(build(null,empty,ordinary).status==Status.SCHEMA);
        require(build(schema,new Item[]{null},ordinary).status==Status.UNKNOWN);
        Plan failed=build(schema,new Item[]{new Item("s0",Type.I64),new Item("bad",Type.I64)},ordinary);
        require(failed.status==Status.UNKNOWN && failed.supplied==0 && failed.defaults==0);
        try{failed.slotAt(0);throw new AssertionError();}catch(IndexOutOfBoundsException expected){}
        // Mixed-type schemas, rotating required slot; reject atomically.
        Type[] types={Type.I64,Type.BOOLEAN,Type.STRING};
        int mixed=0, denied=0;
        for(int mask=0;mask<=all;mask++) {
            int required=1<<(mask%CAP);
            for(int j=0;j<CAP;j++) schema[j]=new Slot("s"+j,types[j%3],(required&(1<<j))==0);
            for(int reverse=0;reverse<2;reverse++) {
                Item[] items=new Item[Integer.bitCount(mask)]; int[] expected=new int[items.length]; int n=0;
                for(int i=0;i<CAP;i++){int j=reverse==0?i:CAP-1-i;if((mask&(1<<j))!=0){items[n]=new Item("s"+j,types[j%3]);expected[n++]=j;}}
                Plan p=build(schema,items,ordinary);
                if((mask&required)==0) {
                    require(p.status==Status.MISSING && p.supplied==0 && p.defaults==0);
                    try{p.slotAt(0);throw new AssertionError();}catch(IndexOutOfBoundsException expectedFailure){}
                    denied++;
                } else {
                    require(p.status==Status.OK && p.supplied==n && p.defaults==(all^mask));
                    for(int i=0;i<n;i++)require(p.slotAt(i)==expected[i]);
                }
                mixed++;
            }
        }
        require(checks==131072 && mixed==131072 && denied==81920);
        System.out.println("JAVA_METADATA_MIXED_HOST_ONLY "+mixed+" denied="+denied);
        System.out.println("JAVA_METADATA_HOST_ONLY capacity="+checks+" negatives=25");
    }
}
