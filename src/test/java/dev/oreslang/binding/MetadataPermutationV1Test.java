package dev.oreslang.binding;
import static dev.oreslang.binding.MetadataPlanV1.*;
import java.util.Arrays;
final class MetadataPermutationV1Test {
    static final int[] ACTIVE={0,2,4,6,9,11,13,15};
    static final Type[] TYPES=Type.values();
    static final Slot[] schema=new Slot[CAP];
    static final Item[] items=new Item[CAP];
    static final int[] order=new int[8];
    static int paths,checked,denied;
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void verify(int size,Status expected,int n,int mask){
        Plan p=build(schema,Arrays.copyOf(items,size),new String[]{"args"});checked++;check(p.status==expected);
        if(expected!=Status.OK){denied++;check(p.supplied==0&&p.defaults==0);try{p.slotAt(0);throw new AssertionError();}catch(IndexOutOfBoundsException e){}return;}
        check(p.supplied==n&&p.defaults==(65535^mask));for(int i=0;i<n;i++)check(p.slotAt(i)==order[i]);
    }
    static void visit(int n,int mask){
        paths++;verify(n,Status.OK,n,mask);
        schema[0]=new Slot("s0",TYPES[0],false);schema[15]=new Slot("s15",TYPES[0],false);
        verify(n,(mask&0x8001)==0x8001?Status.OK:Status.MISSING,n,mask);
        schema[0]=new Slot("s0",TYPES[0],true);schema[15]=new Slot("s15",TYPES[0],true);
        items[n]=new Item("unknown",TYPES[0]);verify(n+1,Status.UNKNOWN,n,mask);
        if(n>0){items[n]=items[0];verify(n+1,Status.DUPLICATE,n,mask);Item old=items[n-1];items[n-1]=new Item(old.name(),TYPES[(order[n-1]+1)%3]);verify(n,Status.TYPE,n,mask);items[n-1]=old;}
        for(int j:ACTIVE){int bit=1<<j;if((mask&bit)!=0)continue;order[n]=j;items[n]=new Item("s"+j,TYPES[j%3]);visit(n+1,mask|bit);}
    }
    public static void main(String[] args){for(int j=0;j<CAP;j++)schema[j]=new Slot("s"+j,TYPES[j%3],true);visit(0,0);check(paths==109601&&checked==548003);System.out.printf("paths=%d checks=%d denied=%d%n",paths,checked,denied);}
}
