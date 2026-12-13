package dev.oreslang.runtime;

/** Bounded host ledger. Numeric byte limits are nonnegative signed longs;
 * revisions and receipt IDs use unsigned 64-bit bit patterns. */
final class VersionedResourceLedger {
    static final class Owner { private Owner() {} }
    static Owner owner() { return new Owner(); }
    static final class Receipt {
        private final VersionedResourceLedger domain;
        private final long id;
        private Receipt(VersionedResourceLedger d,long i){domain=d;id=i;}
    }
    record Change(Receipt receipt,long expected,long replacement,long version){}
    record Usage(long slots,long bytes){}
    private static final class Entry {
        Owner owner; long actor,generation,id,slots,bytes,version;
    }
    private final Entry[] entries;
    private final long actorLimit,slotLimit,byteLimit,revisionLimit;
    private long used,bytes,next=1;
    VersionedResourceLedger(int actorLimit,int slotLimit,long byteLimit,long revisionLimit){
        if(actorLimit<=0||slotLimit<=0||byteLimit<=0||revisionLimit==0)throw new IllegalArgumentException("invalid limits");
        this.actorLimit=actorLimit;this.slotLimit=slotLimit;this.byteLimit=byteLimit;this.revisionLimit=revisionLimit;
        entries=new Entry[slotLimit];for(int i=0;i<entries.length;i++)entries[i]=new Entry();
    }
    synchronized Receipt reserve(Owner owner,long actor,long generation,long slots){
        if(owner==null||actor==0||generation==0||slots<=0)throw new IllegalArgumentException("invalid reservation");
        if(slots>slotLimit-used)throw new IllegalStateException("slot quota");
        long count=0;Entry free=null;
        for(Entry e:entries){if(e.owner==null){if(free==null)free=e;}else if(e.actor==actor&&e.generation==generation)count++;}
        if(count>=actorLimit||free==null)throw new IllegalStateException("actor quota");
        if(next==-1L)throw new ArithmeticException("receipt exhaustion");
        Receipt r=new Receipt(this,next); // allocation before mutation
        free.actor=actor;free.generation=generation;free.slots=slots;free.id=next;free.bytes=0;free.version=0;free.owner=owner;
        used+=slots;next++;return r;
    }
    private Entry find(Owner owner,Receipt r){
        if(owner==null||r==null||r.domain!=this)return null;
        for(Entry e:entries)if(e.owner==owner&&e.id==r.id)return e;
        return null;
    }
    // Caller exclusively owns the change array for this operation.
    synchronized boolean replace(Owner owner,Change[] changes){
        if(owner==null||changes==null)return false;
        long removed=0,added=0;
        for(int i=0;i<changes.length;i++){
            Change c=changes[i];if(c==null)return false;
            Entry e=find(owner,c.receipt());
            if(e==null||c.expected()!=e.bytes||c.version()!=e.version||Long.compareUnsigned(e.version,revisionLimit)>=0||c.replacement()<0)return false;
            for(int j=0;j<i;j++)if(changes[j].receipt().id==c.receipt().id)return false;
            if(c.expected()>bytes-removed||c.replacement()>byteLimit-added)return false;
            removed+=c.expected();added+=c.replacement();
        }
        if(added>byteLimit-(bytes-removed))return false;
        for(Change c:changes){Entry e=find(owner,c.receipt());e.bytes=c.replacement();e.version++;}
        bytes=bytes-removed+added;return true;
    }
    synchronized boolean release(Owner owner,Receipt r){
        Entry e=find(owner,r);if(e==null)return false;
        used-=e.slots;bytes-=e.bytes;e.owner=null;e.bytes=0;e.slots=0;return true;
    }
    synchronized Usage usage(){return new Usage(used,bytes);}
}
