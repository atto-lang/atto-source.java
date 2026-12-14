// Host reference only: immutable certificate identity and transactional budget admission.
// Serialized operations; no production scheduler, pin manager or physical stack claim.
public final class CleanupEpochAdmissionReference {
    record Certificate(long epoch, long bytes, long bound) {}
    static final class Ledger {
        private final long ordinary, reserve;
        private long epoch=1, charge;
        private Certificate pending;
        private final Certificate[] frames=new Certificate[4];
        private int count;
        Ledger(long ordinary,long reserve) {
            if(ordinary<0||reserve<0) throw new IllegalArgumentException();
            this.ordinary=ordinary;this.reserve=reserve;
        }
        boolean begin(Certificate c) {
            if(c==null||pending!=null||count==frames.length||c.epoch()!=epoch||c.bytes()<=0||c.bound()<0||c.bound()>reserve||c.bytes()>ordinary-charge) return false;
            pending=c;charge+=c.bytes();return true;
        }
        boolean commit() {
            if(pending==null||pending.epoch()!=epoch)return false;
            frames[count++]=pending;pending=null;return true;
        }
        boolean rollback() {
            if(pending==null)return false;
            charge-=pending.bytes();pending=null;return true;
        }
        boolean upgrade(long next) {
            if(next<=epoch)return false;
            epoch=next;return true;
        }
        Certificate retire() {
            if(pending!=null||count==0)return null;
            Certificate c=frames[--count];frames[count]=null;charge-=c.bytes();return c;
        }
        long charge(){return charge;}
    }
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
        int histories=0,denials=0;
        for(long ordinary=1;ordinary<=8;ordinary++)for(long reserve=0;reserve<=8;reserve++)
        for(long bytes=1;bytes<=8;bytes++)for(long bound=0;bound<=8;bound++){
            var l=new Ledger(ordinary,reserve);var c=new Certificate(1,bytes,bound);
            boolean valid=bytes<=ordinary&&bound<=reserve;
            require(l.begin(c)==valid);
            if(!valid){require(l.charge()==0);denials++;continue;}
            require(l.commit());require(l.charge()==bytes);
            require(l.upgrade(2));require(!l.begin(c));denials++;
            var fresh=new Certificate(2,1,0);
            if(bytes<ordinary){
                require(l.begin(fresh));require(l.upgrade(3));require(!l.commit());denials++;
                require(l.charge()==bytes+1);require(l.rollback());require(!l.rollback());denials++;
            }
            require(l.retire()==c);require(l.charge()==0);require(l.retire()==null);histories++;
        }
        var l=new Ledger(Long.MAX_VALUE,Long.MAX_VALUE);
        require(l.begin(new Certificate(1,Long.MAX_VALUE,Long.MAX_VALUE)));require(l.commit());
        require(!l.begin(new Certificate(1,1,0)));require(l.charge()==Long.MAX_VALUE);
        require(l.retire()!=null&&l.charge()==0);
        require(l.upgrade(Long.MAX_VALUE));require(!l.upgrade(1));
        System.out.printf("histories=%d denials=%d max_boundary=pass%n",histories,denials);
    }
}
