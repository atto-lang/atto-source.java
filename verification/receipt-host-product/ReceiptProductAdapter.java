import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.io.*;
public class ReceiptProductAdapter {
 public static void main(String[] args) throws Exception {
  var input=new BufferedReader(new InputStreamReader(System.in));
  var out=new BufferedWriter(new OutputStreamWriter(System.out));
  long[][] charges={{1,0},{0,2},{3,0},{0,4},{2,1},{1,2},{4,1},{1,4}};
  String line;
  while((line=input.readLine())!=null){
   String[] v=line.split(" ");if(v.length%3!=0)throw new IllegalArgumentException();
   var ledgers=new MultiPoolReservationLedgerV1[]{new MultiPoolReservationLedgerV1(new long[]{8,8},2),new MultiPoolReservationLedgerV1(new long[]{8,8},2)};
   long[] handles=new long[8];boolean[] selected={true,true};long[] x=new long[2],y=new long[2];
   for(int i=0;i<v.length;i+=3){
    int kind=Integer.parseInt(v[i]),l=Integer.parseInt(v[i+1]),h=Integer.parseInt(v[i+2]);
    if(kind<0||kind>1||l<0||l>1||h<0||h>7)throw new IllegalArgumentException();
    boolean ok;
    if(kind==0){handles[h]=ledgers[l].reserve(selected,charges[h]);ok=handles[h]!=0;}
    else ok=ledgers[l].acknowledge_reclaim(handles[h]);
    if(!ledgers[0].snapshot_into(x)||!ledgers[1].snapshot_into(y))throw new IllegalStateException();
    out.write((ok?1:0)+" "+x[0]+" "+x[1]+" "+y[0]+" "+y[1]);out.newLine();
   }
  }
  out.flush();
 }
}
