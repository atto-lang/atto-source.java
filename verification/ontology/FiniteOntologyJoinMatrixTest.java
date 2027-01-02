import dev.oreslang.runtime.ontology.FiniteOntologyCertificate;
import static dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Independent two-domain matrix oracle and productive traces; JVM host only. */
public final class FiniteOntologyJoinMatrixTest {
  private static final String H="ATTO-ONTOLOGY-FINITE/1\n", T="ATTO-ONTOLOGY-TRACE/1\n";
  private static void require(boolean ok) { if(!ok) throw new AssertionError("join matrix mismatch"); }
  private static boolean bit(int m,int i,int j) { return (m&(1<<(2*i+j)))!=0; }
  private static String trace(List<String> records) { return T+String.join("",records); }
  private static FiniteOntologyCertificate.Result verify(String p,String t,int f,long w) {
    var r=FiniteOntologyCertificate.verify(p.getBytes(StandardCharsets.US_ASCII),t.getBytes(StandardCharsets.US_ASCII),f,w);
    if(r.status()!=Status.COMPLETE) require(r.facts().isEmpty() && r.work()==0);
    return r;
  }
  private static void fact(List<String> wire,List<List<String>> expected,String rel,String x,String y) {
    wire.add("F|"+rel+"|"+x+"|"+y+"\n");expected.add(List.of(rel,x,y));
  }
  private static void derive(List<String> records,List<List<String>> expected,String record,String... row) {
    records.add(record+"\n");expected.add(List.of(row));
  }
  public static void main(String[] args) {
    int cases=0,steps=0,cuts=0,mutants=0;
    String[] xs={"a","b"},ys={"c","d"};
    for(int em=0;em<16;em++)for(int fm=0;fm<16;fm++)for(int dm=0;dm<16;dm++) {
      var wire=new ArrayList<String>();var records=new ArrayList<String>();var expected=new ArrayList<List<String>>();
      for(int i=0;i<2;i++)for(int j=0;j<2;j++) {
        if(bit(em,i,j))fact(wire,expected,"e",xs[i],ys[j]);
        if(bit(fm,j,i))fact(wire,expected,"f",ys[j],xs[i]);
        if(bit(dm,i,j))fact(wire,expected,"d",xs[i],xs[j]);
      }
      Collections.sort(wire);
      String p=H+"C|a|X\nC|b|X\nC|c|Y\nC|d|Y\nR|both|X\nR|diag|X\nR|d|X|X\nR|e|X|Y\nR|f|Y|X\nR|hit\nR|mut|X\nR|ok|X\n"
        +String.join("",wire)+"Q|a|diag,?x|d,?x,?x\nQ|b|mut,?x|e,?x,?y|f,?y,?x\nQ|c|hit|e,a,?y|f,?y,b\nQ|d|ok,?x|diag,?x|mut,?x\nQ|e|both,?x|e,?x,?y|e,?x,?y\n";
      int initial=expected.size(),bindings=0;
      for(int i=0;i<2;i++) {
        String x=xs[i];boolean diag=bit(dm,i,i),mut=false;
        if(diag){derive(records,expected,"P|a|"+x,"diag",x);bindings++;}
        for(int j=0;j<2;j++)if(bit(em,i,j)&&bit(fm,j,i)) {
          derive(records,expected,"P|b|"+x+"|"+ys[j],"mut",x);bindings+=2;mut=true;break;
        }
        if(diag&&mut){derive(records,expected,"P|d|"+x,"ok",x);bindings++;}
        for(int j=0;j<2;j++)if(bit(em,i,j)) {
          derive(records,expected,"P|e|"+x+"|"+ys[j],"both",x);bindings+=2;break;
        }
      }
      for(int j=0;j<2;j++)if(bit(em,0,j)&&bit(fm,j,1)) {
        derive(records,expected,"P|c|"+ys[j],"hit");bindings++;break;
      }
      expected.sort(Comparator.comparing(row->String.join(",",row)));
      long work=4L+initial+10+records.size()+bindings+23+expected.size();
      String t=trace(records);var r=verify(p,t,expected.size(),work);
      require(r.status()==Status.COMPLETE&&r.facts().equals(expected)&&r.work()==work);
      require(verify(p,t,4096,work-1).status()==Status.INDETERMINATE);cuts++;
      if(!expected.isEmpty()){require(verify(p,t,expected.size()-1,work).status()==Status.INDETERMINATE);cuts++;}
      for(int i=0;i<records.size();i++) {
        var bad=new ArrayList<>(records);bad.remove(i);
        require(verify(p,trace(bad),4096,1000000).status()==Status.INVALID);mutants++;
        bad=new ArrayList<>(records);String s=bad.get(i);bad.set(i,s.substring(0,4)+(s.charAt(2)=='c'?'a':'c')+s.substring(5));
        require(verify(p,trace(bad),4096,1000000).status()==Status.INVALID);mutants++;
      }
      cases++;steps+=records.size();
    }
    require(cases==4096&&steps==17408&&cuts==8191&&mutants==34816);
    System.out.printf("JAVA_ONTOLOGY_JOIN_MATRIX_PASS programs=%d steps=%d cutoffs=%d mutants=%d%n",cases,steps,cuts,mutants);
  }
}
