import dev.oreslang.runtime.ontology.FiniteOntologyInference;
import dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class FiniteOntologyInferenceTest {
  static final String H = "ATTO-ONTOLOGY-FINITE/1\n";
  static byte[] bytes(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
  static void check(boolean ok) { if (!ok) throw new AssertionError(); }
  static FiniteOntologyInference.Result run(String s) { return FiniteOntologyInference.evaluate(bytes(s),4096,1000000); }
  static String graph(int mask) {
    StringBuilder s = new StringBuilder(H+"C|a|N\nC|b|N\nC|c|N\nR|e|N|N\nR|r|N|N\n");
    for(int i=0;i<9;i++) if((mask&(1<<i))!=0) s.append("F|e|").append((char)('a'+i/3)).append('|').append((char)('a'+i%3)).append('\n');
    return s+"Q|b|r,?x,?y|e,?x,?y\nQ|t|r,?x,?z|r,?x,?y|e,?y,?z\n";
  }
  static String value(String t,String x,String y) { return t.equals("?x")?x:t.equals("?y")?y:t; }
  static String type(String v) { return v.equals("a")?"A":"B"; }
  public static void main(String[] args) {
    int membership=0,monotonic=0,typed=0,cuts=0;
    for(int mask=0;mask<512;mask++) {
      String s=graph(mask);var out=run(s);check(out.status()==Status.COMPLETE);
      boolean[][] m=new boolean[3][3];
      for(int i=0;i<3;i++)for(int j=0;j<3;j++)m[i][j]=(mask&(1<<(3*i+j)))!=0;
      for(int k=0;k<3;k++)for(int i=0;i<3;i++)for(int j=0;j<3;j++)m[i][j]|=m[i][k]&&m[k][j];
      Set<List<String>> facts=new HashSet<>(out.facts());check(facts.size()==out.facts().size());
      for(int i=0;i<3;i++)for(int j=0;j<3;j++){
        String a=""+(char)('a'+i),b=""+(char)('a'+j);
        check(facts.contains(List.of("r",a,b))==m[i][j]);
        check(facts.contains(List.of("e",a,b))==((mask&(1<<(3*i+j)))!=0));membership+=2;
      }
      for(int i=0;i<9;i++)if((mask&(1<<i))==0){var next=run(graph(mask|(1<<i)));check(next.status()==Status.COMPLETE&&next.facts().containsAll(facts));monotonic++;}
      check(FiniteOntologyInference.evaluate(bytes(s),out.facts().size(),out.work()).equals(out));
      var cut=FiniteOntologyInference.evaluate(bytes(s),4096,out.work()-1);check(cut.status()==Status.INDETERMINATE&&cut.facts().isEmpty());
      if(!facts.isEmpty()){cut=FiniteOntologyInference.evaluate(bytes(s),facts.size()-1,1000000);check(cut.status()==Status.INDETERMINATE&&cut.facts().isEmpty());}
    }
    String s=graph(10);long full=run(s).work();
    for(long n=0;n<full;n++){var out=FiniteOntologyInference.evaluate(bytes(s),4096,n);check(out.status()==Status.INDETERMINATE&&out.facts().isEmpty());cuts++;}
    String[] types={"A","B"}, terms={"a","b","?x","?y"}, ids={"a","b"};
    for(String a:types)for(String b:types)for(String c:types)for(String h:terms)for(String l:terms)for(String r:terms){
      List<List<String>> assignments=new ArrayList<>();
      for(String x:ids)for(String y:ids)if(type(value(h,x,y)).equals(a)&&type(value(l,x,y)).equals(b)&&type(value(r,x,y)).equals(c))assignments.add(List.of(x,y));
      boolean legal=(!h.startsWith("?")||h.equals(l)||h.equals(r))&&!assignments.isEmpty();
      for(int mask=0;mask<4;mask++){
        String p=b.equals("A")?"a":"b",q=c.equals("A")?"a":"b";
        var out=run(H+"C|a|A\nC|b|B\nR|h|"+a+"\nR|p|"+b+"\nR|q|"+c+"\n"+((mask&1)!=0?"F|p|"+p+"\n":"")+((mask&2)!=0?"F|q|"+q+"\n":"")+"Q|r|h,"+h+"|p,"+l+"|q,"+r+"\n");
        if(!legal)check(out.status()==Status.INVALID&&out.facts().isEmpty());
        else {
          Set<List<String>> expected=new HashSet<>();if((mask&1)!=0)expected.add(List.of("p",p));if((mask&2)!=0)expected.add(List.of("q",q));
          if(mask==3)for(var v:assignments)if(value(l,v.get(0),v.get(1)).equals(p)&&value(r,v.get(0),v.get(1)).equals(q))expected.add(List.of("h",value(h,v.get(0),v.get(1))));
          check(out.status()==Status.COMPLETE&&new HashSet<>(out.facts()).equals(expected));
        }typed++;
      }
    }
    check(run(H+"R|p\nQ|r|p\n").facts().equals(List.of(List.of("p"))));
    var repeated=run(H+"C|a|N\nC|b|N\nR|e|N|N\nR|s|N\nF|e|a|b\nF|e|b|b\nQ|r|s,?x|e,?x,?x\n");
    check(repeated.status()==Status.COMPLETE&&repeated.facts().contains(List.of("s","b"))&&!repeated.facts().contains(List.of("s","a")));
    check(FiniteOntologyInference.evaluate(bytes(H),0,10).status()==Status.COMPLETE);
    check(FiniteOntologyInference.evaluate(bytes(H),-1,10).status()==Status.INVALID);
    System.out.printf("graphs=512 membership=%d monotonic=%d typed=%d cutoffs=%d%n",membership,monotonic,typed,cuts);
  }
}
