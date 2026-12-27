import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import java.util.ArrayList;
public final class PhysicalLedgerIssuedHistory {
  static final class Issued {
    final int owner; final boolean scalar; final long charge, reserved, token;
    final PhysicalReservationLedgerV1.Receipt object; boolean live=true;
    Issued(int i,boolean s,long c,long p,long t,PhysicalReservationLedgerV1.Receipt o){owner=i;scalar=s;charge=c;reserved=p;token=t;object=o;}
  }
  static void require(boolean b){if(!b)throw new AssertionError("issued history mismatch");}
  public static void main(String[] args){
    long[] counts=new long[8];
    for(int slots=1;slots<=2;slots++)for(int word=0;word<32768;word++){
      var owners=new PhysicalReservationLedgerV1[]{new PhysicalReservationLedgerV1(3,4,slots),new PhysicalReservationLedgerV1(4,5,slots)};
      var issued=new ArrayList<Issued>();int code=word;
      for(int depth=0;depth<5;depth++){
        int op=code%8;code/=8;
        if(op<4){
          int i=op/2;boolean scalar=(op&1)!=0;long c=scalar?2:1,p=c+1,used=0,reserved=0;int count=0;
          for(var r:issued)if(r.owner==i&&r.live){used+=r.charge;reserved+=r.reserved;count++;}
          boolean ok=count<slots&&used+c<=3+i&&reserved+p<=4+i;
          long token=scalar?owners[i].reserveToken(c,p):0;
          var obj=scalar?null:owners[i].reserve(c,p);
          require((scalar?token!=0:obj!=null)==ok);
          if(ok){for(var r:issued)require(scalar?r.token!=token:r.object!=obj);issued.add(new Issued(i,scalar,c,p,token,obj));counts[2]++;}else counts[3]++;
        }else{
          int i=(op-4)/2;var r=issued.isEmpty()?null:issued.get((op&1)!=0?issued.size()-1:0);
          boolean ok=r!=null&&r.live&&r.owner==i;
          boolean result=r==null?owners[i].acknowledgeReclaimToken(0):r.scalar?owners[i].acknowledgeReclaimToken(r.token):owners[i].acknowledgeReclaim(r.object);
          require(result==ok);
          if(ok){r.live=false;counts[4]++;}else{counts[5]++;if(r!=null&&r.owner!=i)counts[6]++;if(r!=null&&!r.live)counts[7]++;}
        }
        for(int i=0;i<2;i++){long c=0,p=0;for(var r:issued)if(r.owner==i&&r.live){c+=r.charge;p+=r.reserved;}require(owners[i].usage().equals(new PhysicalReservationLedgerV1.Usage(c,p)));}
        counts[1]++;
      }
      for(var r:issued)if(r.live)require(r.scalar?owners[r.owner].acknowledgeReclaimToken(r.token):owners[r.owner].acknowledgeReclaim(r.object));
      for(var l:owners)require(l.usage().equals(new PhysicalReservationLedgerV1.Usage(0,0)));
      counts[0]++;
    }
    require(java.util.Arrays.equals(counts,new long[]{65536,327680,122369,41471,39362,124478,50176,21628}));
    System.out.println("JAVA_MIXED_ISSUED_HISTORY_PASS "+java.util.Arrays.toString(counts));
  }
}
