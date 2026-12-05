// Host-only bounded Array storage. One backing allocation on construction;
// append/set/reset never replace the array. Caller serializes access.
public final class BoundedArrayV1 {
    public static final int OK=0, INDEX=10, BUDGET=12;
    private final long[] cells=new long[31];
    private final int budget;
    private int length,capacity,base,used;
    public BoundedArrayV1(int budget) { this.budget=budget; reset(); }
    public int size(){ return length; }
    public int capacity(){ return capacity; }
    public int chargedBytes(){ return used*8; }
    public int add(long value){
        if(capacity==0)return BUDGET;
        if(length==capacity){
            if(capacity==16)return BUDGET;
            int next=capacity*2;
            if(used+next>cells.length || (used+next)*8>budget)return BUDGET;
            System.arraycopy(cells,base,cells,used,length);
            java.util.Arrays.fill(cells,base,base+capacity,0L);
            base=used;used+=next;capacity=next;
        }
        cells[base+length++]=value;
        return OK;
    }
    public boolean containsIndex(long index){return index>=0 && index<length;}
    // No sentinel value: full signed i64 domain remains representable.
    public long get(long index){
        if(!containsIndex(index))throw new IndexOutOfBoundsException();
        return cells[base+(int)index];
    }
    public int set(long index,long value){
        if(!containsIndex(index))return INDEX;
        cells[base+(int)index]=value;
        return OK;
    }
    public void reset(){
        java.util.Arrays.fill(cells,0L);
        length=base=0;capacity=used=budget>=8&&budget<=248?1:0;
    }
}
