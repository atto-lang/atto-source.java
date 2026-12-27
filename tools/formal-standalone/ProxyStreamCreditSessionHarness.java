package dev.oreslang.runtime;
public final class ProxyStreamCreditSessionHarness {
 static void check(boolean b){if(!b)throw new AssertionError();}
 private static void earlyAck(long budget) {
   var ledger = new ProxyStreamCreditLedgerV1(2, budget);
   var a = ledger.open(ProxyStreamCreditLedgerV1.Direction.FORWARD, 1, budget);
   var b = ledger.open(ProxyStreamCreditLedgerV1.Direction.REVERSE, 1, budget);
   var first = ledger.admitSend(a, budget - 1);
   var last = ledger.admitSend(a, 1);
   check(first != null && last != null);
   check(ledger.ack(a, budget) && ledger.ack(a, budget));
   check(ledger.outstanding() == 0 && ledger.physicalBytes() == budget);
   check(ledger.admitSend(b, 1) == null);
   check(!ledger.finishFramedSend(first, 0, true) && !ledger.settlePhysical(first));
   check(ledger.finishFramedSend(last, 1, true));
   check(!ledger.finishFramedSend(last, 1, true));
   check(ledger.admitSend(b, 2) == null);
   var peer = ledger.admitSend(b, 1);
   check(peer != null && ledger.physicalBytes() == budget);
   check(ledger.beginClose(a) && !ledger.retireAfterDisposal(a));
   check(ledger.finishFramedSend(first, budget - 1, true));
   check(ledger.retireAfterDisposal(a));
   var next = ledger.open(ProxyStreamCreditLedgerV1.Direction.FORWARD, 1, budget);
   check(next != null && next != a && !ledger.ack(a, budget));
   check(!ledger.finishFramedSend(first, 0, false) && !ledger.isPoisoned());
   check(ledger.physicalBytes() == 1 && ledger.outstanding() == 1);
   check(ledger.finishFramedSend(peer, 0, false));
   check(ledger.admitSend(next, 1) == null);
   check(ledger.outstanding() == 1 && ledger.physicalBytes() == 0);
   check(ledger.retireAfterDisposal(b) && ledger.retireAfterDisposal(next));
   check(ledger.outstanding() == 0);
 }
 public static void main(String[] args){
 for (long budget : new long[]{3, 17, Long.MAX_VALUE}) earlyAck(budget);
 System.out.println("Early ACK and cross-stream physical capacity PASS");
 int count=248832;
 for(int code=0;code<count;code++){var l=new ProxyStreamCreditLedgerV1(2,2);var hs=new ProxyStreamCreditLedgerV1.Handle[]{l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1),l.open(ProxyStreamCreditLedgerV1.Direction.REVERSE,1,1)};var ps=new ProxyStreamCreditLedgerV1.Pin[]{l.admitSend(hs[0],1),l.admitSend(hs[1],1)};boolean[] live={true,true},pending={true,true},acked={false,false};boolean poison=false;int x=code;
 for(int step=0;step<5;step++){int op=x%12;x/=12;int i=op/6,k=op%6;boolean want=false,got=false;switch(k){case 0:want=got=true;l.poisonSession();poison=true;break;case 1:got=l.finishFramedSend(ps[i],2,false);break;case 2:want=pending[i];got=l.finishFramedSend(ps[i],1,true);if(want)pending[i]=false;break;case 3:want=pending[i];got=l.finishFramedSend(ps[i],0,false);if(want){pending[i]=false;poison=true;}break;case 4:want=live[i]&&!poison;got=l.ack(hs[i],1);if(want)acked[i]=true;break;case 5:want=live[i]&&poison&&!pending[i];got=l.retireAfterDisposal(hs[i]);if(want)live[i]=false;break;}
 int logical=0,physical=0;for(int z=0;z<2;z++){if(live[z]&&!acked[z])logical++;if(pending[z])physical++;}check(got==want&&l.outstanding()==logical&&l.physicalBytes()==physical&&l.isPoisoned()==poison);}}
 var l=new ProxyStreamCreditLedgerV1(3,4);var a=l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,4);var b=l.open(ProxyStreamCreditLedgerV1.Direction.REVERSE,1,4);var p=l.admitSend(a,1);var q=l.admitSend(b,1);var ctrl=l.pinPhysical(b);check(!l.finishFramedSend(p,2,false)&&!l.isPoisoned());check(l.finishFramedSend(p,0,false)&&l.isPoisoned()&&l.physicalBytes()==1&&l.outstanding()==2);check(l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,2,1)==null&&l.pinPhysical(b)==null&&l.admitSend(b,1)==null&&!l.reserve(b,1)&&!l.ack(b,1)&&!l.retireAfterDisposal(b));check(l.retireAfterDisposal(a)&&l.finishFramedSend(q,1,true)&&!l.retireAfterDisposal(b)&&l.settlePhysical(ctrl)&&l.retireAfterDisposal(b)&&l.isPoisoned()&&l.outstanding()==0&&l.physicalBytes()==0&&l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1)==null);System.out.println(count+" histories "+count*5+" transitions PASS");}
}
