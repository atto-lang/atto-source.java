import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;

/** Actual trusted host ledger, driven by the independent BigInt oracle. */
public final class MultiPoolFullwidth {
    static void need(boolean b){if(!b)throw new AssertionError("ledger mismatch");}
    static long u(String s){return Long.parseUnsignedLong(s);}
    static long[] snapshot(MultiPoolReservationLedgerV1 l){long[] a=new long[2];need(l.snapshot_into(a));return a;}
    public static void main(String[] args)throws Exception{
        var in=new BufferedReader(new InputStreamReader(System.in));
        int histories=0,steps=0;String line;
        while((line=in.readLine())!=null){
            String[] b=line.split(" ");need(b.length==3&&b[0].equals("B"));
            long[] cap={u(b[1]),u(b[2])};var l=new MultiPoolReservationLedgerV1(cap,2);var f=new MultiPoolReservationLedgerV1(cap,2);
            long[] receipts=new long[32];
            for(int k=0;k<32;k++){
                String[] t=in.readLine().split(" ");need(t.length==9&&Integer.parseInt(t[1])==k);
                int mask=Integer.parseInt(t[2]),id=Integer.parseInt(t[5]),ok=Integer.parseInt(t[6]);
                need(mask>=0&&mask<=3&&id>=0&&id<32&&(ok==0||ok==1));boolean actual;
                if(t[0].equals("R")){
                    receipts[k]=l.reserve(new boolean[]{(mask&1)!=0,(mask&2)!=0},new long[]{u(t[3]),u(t[4])});actual=receipts[k]!=0;
                }else{need(t[0].equals("A")||t[0].equals("F"));actual=(t[0].equals("A")?l:f).acknowledge_reclaim(receipts[id]);}
                need(actual==(ok==1)&&Arrays.equals(snapshot(l),new long[]{u(t[7]),u(t[8])})&&Arrays.equals(snapshot(f),new long[2]));steps++;
            }
            histories++;
        }
        need(histories==2048&&steps==65536);
        System.out.println("FULLWIDTH_LEDGER_PASS histories="+histories+" steps="+steps);
    }
}
