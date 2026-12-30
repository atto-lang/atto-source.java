import dev.oreslang.runtime.SourceCooperationQuantum;
import java.util.Scanner;
public class Driver {
 public static void main(String[] args) {
  long[] now={0}; var q=new SourceCooperationQuantum(()->now[0],Integer.parseInt(args[0]),2_000_000L);
  var sc=new Scanner(System.in); while(sc.hasNext()) { String op=sc.next(); int result=-1; switch(op) {case "B" -> q.beginDispatch();case "A" -> q.recordedCooperate();case "C" -> now[0]=sc.nextLong();case "E" -> result=q.completedBackedgeNeedsCheck()?1:0;case "P" -> result=q.shouldCooperateAtCheck(sc.nextInt()!=0)?1:0;default -> throw new IllegalArgumentException(op);}
   System.out.printf("%d %d %d %d %d%n",result,q.hasPendingHandoff()?1:0,q.pendingHandoffOnNoYieldExit()?1:0,q.completedBackedgesThisDispatch(),q.timeSinceLastCooperateNanos());
  }
 }
}
