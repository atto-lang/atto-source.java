import dev.oreslang.runtime.ontology.FiniteOntologyInference;
import dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Exhaustive bounded least-model check independent of the evaluator's join algorithm. */
public final class FiniteOntologyLeastnessTest {
  private static boolean subset(int x,int y) { return (x&y)==x; }
  public static void main(String[] args) {
    String[] ids={"a","b"}; int cases=0,models=0;
    for(int program=0;program<256;program++)for(int asserted=0;asserted<4;asserted++) {
      int least=3;
      for(int model=0;model<4;model++) {
        if(!subset(asserted,model))continue;
        boolean closed=true;
        for(int i=0;i<8;i++)if((program&(1<<i))!=0&&subset(i&3,model)&&(model&(1<<(i>>2)))==0) { closed=false;break; }
        if(closed) { least&=model;models++; }
      }
      StringBuilder wire=new StringBuilder("ATTO-ONTOLOGY-FINITE/1\nR|a\nR|b\n");
      for(int i=0;i<2;i++)if((asserted&(1<<i))!=0)wire.append("F|").append(ids[i]).append('\n');
      for(int i=0;i<8;i++)if((program&(1<<i))!=0) {
        wire.append("Q|r").append(i).append('|').append(ids[i>>2]);
        for(int j=0;j<2;j++)if(((i&3)&(1<<j))!=0)wire.append('|').append(ids[j]);
        wire.append('\n');
      }
      var result=FiniteOntologyInference.evaluate(wire.toString().getBytes(StandardCharsets.US_ASCII),4096,1000000);
      List<List<String>> expected=new ArrayList<>();
      for(int i=0;i<2;i++)if((least&(1<<i))!=0)expected.add(List.of(ids[i]));
      if(result.status()!=Status.COMPLETE||!result.facts().equals(expected))throw new AssertionError("least model mismatch: "+program+"/"+asserted);
      cases++;
    }
    if(cases!=1024||models!=1344)throw new AssertionError("enumeration incomplete");
    System.out.printf("programs=256 cases=%d closed_superset_witnesses=%d%n",cases,models);
  }
}
