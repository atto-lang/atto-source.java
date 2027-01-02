import java.util.Arrays;
/** Host-only serialized query reference. Not a durable allocator or mutation fence. */
public final class ScopedReconcile {
    private final byte[] domain;
    private final long generation;
    public ScopedReconcile(byte[] d,long g){if(d==null||d.length!=16||g<=0)throw new IllegalArgumentException();int bits=0;for(byte b:d)bits|=b;if(bits==0)throw new IllegalArgumentException();domain=d.clone();generation=g;}
    /** Live status supplied by trusted registry under its lock; unsigned epoch comparison. */
    public int query(byte[] d,long g,long epoch,long high,int liveStatus){
        if(d==null||d.length!=16||g<=0||epoch==0)return -1;
        if(g!=generation||!Arrays.equals(domain,d))return -3;
        if(Long.compareUnsigned(epoch,high)>0)return 0;
        if(liveStatus<1||liveStatus>3)throw new IllegalArgumentException();
        return liveStatus;
    }
}
