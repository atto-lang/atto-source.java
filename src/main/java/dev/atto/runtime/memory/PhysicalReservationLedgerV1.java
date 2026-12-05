package dev.atto.runtime.memory;

/** Trusted host accounting only: caller must prove physical reclaim before acknowledgement.
 * Unsigned 64-bit quantities use long bit patterns. No guest pointer authority. */
public final class PhysicalReservationLedgerV1 {
    public static final class Receipt { private Receipt() {} }
    private final Receipt[] receipts;
    private final long[] charges, generations, tickets;
    // Globally unique positive unsigned tickets; zero and UINT64_MAX are reserved.
    private long nextTicket=1L;
    private final long cap;
    private long used;
    public PhysicalReservationLedgerV1(long cap,int capacity) {
        if(capacity<1||capacity>65536)throw new IllegalArgumentException("capacity");
        this.cap=cap; receipts=new Receipt[capacity];charges=new long[capacity];generations=new long[capacity];tickets=new long[capacity];
        java.util.Arrays.fill(generations,1L);
    }
    public synchronized long used(){return used;}
    public synchronized Receipt reserve(long bytes){
        if(bytes==0)throw new IllegalArgumentException("zero charge");
        if(Long.compareUnsigned(bytes,cap-used)>0)return null;
        for(int i=0;i<receipts.length;i++)if(receipts[i]==null&&tickets[i]==0L&&generations[i]!=-1L){
            Receipt r=new Receipt();receipts[i]=r;charges[i]=bytes;used+=bytes;return r;
        }
        return null;
    }
    /** Allocation-free primitive receipt path. Zero means rejected/exhausted. */
    public synchronized long reserveToken(long bytes){
        if(bytes==0)throw new IllegalArgumentException("zero charge");
        if(nextTicket==0L||nextTicket==-1L)return 0L;
        if(Long.compareUnsigned(bytes,cap-used)>0)return 0L;
        for(int i=0;i<receipts.length;i++)if(receipts[i]==null&&tickets[i]==0L&&generations[i]!=-1L){
            long ticket=nextTicket;
            nextTicket++;
            charges[i]=bytes;tickets[i]=ticket;used+=bytes;
            return ticket;
        }
        return 0L;
    }
    /** A ticket is single-use, ledger-local, and never reused after reclamation. */
    public synchronized boolean acknowledgeReclaimToken(long ticket){
        if(ticket==0L||ticket==-1L)return false;
        for(int i=0;i<tickets.length;i++)if(tickets[i]==ticket){
            used-=charges[i];charges[i]=0;tickets[i]=0L;generations[i]++;
            return true;
        }
        return false;
    }
    public synchronized boolean acknowledgeReclaim(Receipt receipt){
        if(receipt==null)return false;
        for(int i=0;i<receipts.length;i++)if(receipts[i]==receipt){
            used-=charges[i];charges[i]=0;receipts[i]=null;generations[i]++;return true;
        }
        return false;
    }
}
