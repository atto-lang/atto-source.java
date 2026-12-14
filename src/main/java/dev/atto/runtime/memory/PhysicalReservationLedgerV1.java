package dev.atto.runtime.memory;

/** Trusted host accounting only: caller must prove physical reclaim before acknowledgement.
 * Unsigned 64-bit quantities use long bit patterns. No guest pointer authority. */
public final class PhysicalReservationLedgerV1 {
    public static final class Receipt { private Receipt() {} }
    private final Receipt[] receipts;
    private final long[] charges, reservations, generations, tickets;
    // A process-wide 24-bit ledger namespace plus a 40-bit per-ledger sequence.
    // Zero and UINT64_MAX are reserved. Exhaustion fails closed; IDs never wrap/reuse.
    private static final int MAX_LEDGER_NAMESPACE = 0x00ff_ffff;
    private static final long TICKET_SEQUENCE_LIMIT = (1L << 40) - 1L;
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_LEDGER_NAMESPACE =
            new java.util.concurrent.atomic.AtomicInteger(1);
    private final long ticketPrefix;
    private long nextTicketSequence = 1L;
    private final long cap, physicalCap;
    private long used, physicalUsed;
    private static int mintLedgerNamespace() {
        for (;;) {
            int current = NEXT_LEDGER_NAMESPACE.get();
            if (current <= 0 || current > MAX_LEDGER_NAMESPACE)
                throw new IllegalStateException("primitive ticket ledger namespace exhausted");
            if (NEXT_LEDGER_NAMESPACE.compareAndSet(current, current + 1)) return current;
        }
    }
    public PhysicalReservationLedgerV1(long cap,int capacity) {
        this(cap,cap,capacity);
    }
    public PhysicalReservationLedgerV1(long cap,long physicalCap,int capacity) {
        if(capacity<1||capacity>65536)throw new IllegalArgumentException("capacity");
        this.cap=cap; this.physicalCap=physicalCap; receipts=new Receipt[capacity];charges=new long[capacity];reservations=new long[capacity];generations=new long[capacity];tickets=new long[capacity];
        this.ticketPrefix = ((long) mintLedgerNamespace()) << 40;
        java.util.Arrays.fill(generations,1L);
    }
    public synchronized long used(){return used;}
    public record Usage(long charged,long reserved) {}
    public synchronized Usage usage(){return new Usage(used,physicalUsed);}
    private boolean fits(long bytes,long reserved){
        if(bytes==0||Long.compareUnsigned(reserved,bytes)<0)
            throw new IllegalArgumentException("invalid charge/reservation");
        return Long.compareUnsigned(bytes,cap-used)<=0 &&
                Long.compareUnsigned(reserved,physicalCap-physicalUsed)<=0;
    }
    public synchronized Receipt reserve(long bytes){return reserve(bytes,bytes);}
    public synchronized Receipt reserve(long bytes,long reserved){
        if(!fits(bytes,reserved))return null;
        for(int i=0;i<receipts.length;i++)if(receipts[i]==null&&tickets[i]==0L&&generations[i]!=-1L){
            Receipt r=new Receipt();receipts[i]=r;charges[i]=bytes;reservations[i]=reserved;used+=bytes;physicalUsed+=reserved;return r;
        }
        return null;
    }
    /** Allocation-free primitive receipt path. Zero means rejected/exhausted. */
    public synchronized long reserveToken(long bytes){return reserveToken(bytes,bytes);}
    public synchronized long reserveToken(long bytes,long reserved){
        if(!fits(bytes,reserved))return 0L;
        if(nextTicketSequence==0L||nextTicketSequence>=TICKET_SEQUENCE_LIMIT)return 0L;
        for(int i=0;i<receipts.length;i++)if(receipts[i]==null&&tickets[i]==0L&&generations[i]!=-1L){
            long ticket = ticketPrefix | nextTicketSequence;
            nextTicketSequence++;
            charges[i]=bytes;reservations[i]=reserved;tickets[i]=ticket;used+=bytes;physicalUsed+=reserved;
            return ticket;
        }
        return 0L;
    }
    /** A ticket is single-use, ledger-local, and never reused after reclamation. */
    public synchronized boolean acknowledgeReclaimToken(long ticket){
        if(ticket==0L||ticket==-1L)return false;
        for(int i=0;i<tickets.length;i++)if(tickets[i]==ticket){
            used-=charges[i];physicalUsed-=reservations[i];charges[i]=0;reservations[i]=0;tickets[i]=0L;generations[i]++;
            return true;
        }
        return false;
    }
    public synchronized boolean acknowledgeReclaim(Receipt receipt){
        if(receipt==null)return false;
        for(int i=0;i<receipts.length;i++)if(receipts[i]==receipt){
            used-=charges[i];physicalUsed-=reservations[i];charges[i]=0;reservations[i]=0;receipts[i]=null;generations[i]++;return true;
        }
        return false;
    }
}
