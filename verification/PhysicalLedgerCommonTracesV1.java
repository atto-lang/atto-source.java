import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
public final class PhysicalLedgerCommonTracesV1 {
 static void check(boolean ok){if(!ok)throw new AssertionError("ledger oracle mismatch");}
 public static void main(String[] args){
  int admits=0,denies=0,refunds=0,empty=0;
  for(int cap=0;cap<=8;cap++)for(int trace=0;trace<3125;trace++){
   var l=new PhysicalReservationLedgerV1(cap,2);var foreign=new PhysicalReservationLedgerV1(cap,2);
   var slots=new PhysicalReservationLedgerV1.Receipt[2];int[] model=new int[2];int q=trace;
   for(int j=0;j<5;j++){
    int op=q%5;q/=5;
    if(op<3){
     int n=1<<op,i=model[0]==0?0:model[1]==0?1:2;
     boolean expected=i<2&&n<=cap-model[0]-model[1];
     var r=l.reserve(n);check((r!=null)==expected);
     if(expected){check(!foreign.acknowledgeReclaim(r));check(foreign.used()==0);slots[i]=r;model[i]=n;admits++;}else denies++;
    }else{
     int i=op-3;
     if(slots[i]!=null){check(l.acknowledgeReclaim(slots[i]));check(!l.acknowledgeReclaim(slots[i]));slots[i]=null;model[i]=0;refunds++;}
     else{check(model[i]==0);empty++;}
    }
    check(l.used()==model[0]+model[1]);
   }
   for(var receipt:slots)if(receipt!=null)check(l.acknowledgeReclaim(receipt));
   check(l.used()==0);
  }
  check(admits==43613&&denies==40762&&refunds==16651&&empty==39599);
  System.out.println("COMMON_LEDGER_PASS traces=28125 steps=140625 admits=43613 denies=40762 refunds=16651 empty=39599");
 }
}
