import dev.oreslang.runtime.ontology.FiniteOntologyCertificate;
import static dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class FiniteOntologyCertificateTest {
  private static final String P = "ATTO-ONTOLOGY-FINITE/1\n", T = "ATTO-ONTOLOGY-TRACE/1\n";
  private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
  private static void require(boolean ok) { if (!ok) throw new AssertionError("certificate mismatch"); }
  private static FiniteOntologyCertificate.Result check(String p,String t,int f,long w) {
    var r=FiniteOntologyCertificate.verify(bytes(p),bytes(t),f,w);
    if(r.status()!=Status.COMPLETE) require(r.facts().isEmpty() && r.work()==0);
    return r;
  }
  // Eight possible rules (two heads times four body masks), independent bitset oracle.
  private static int round(int rules,int state) {
    int next=state;
    for(int i=0;i<8;i++) if((rules&(1<<i))!=0 && (state&(i%4))==i%4) next|=1<<(i/4);
    return next;
  }
  private static String program(int rules,int initial) {
    StringBuilder s=new StringBuilder(P+"R|a\nR|b\n");
    for(int h=0;h<2;h++) if((initial&(1<<h))!=0)s.append("F|").append((char)('a'+h)).append('\n');
    for(int i=0;i<8;i++) if((rules&(1<<i))!=0){
      s.append("Q|r").append(i).append('|').append((char)('a'+i/4));
      for(int h=0;h<2;h++) if(((i%4)&(1<<h))!=0)s.append('|').append((char)('a'+h));
      s.append('\n');
    }
    return s.toString();
  }
  private static String trace(int rules,int initial) {
    StringBuilder t=new StringBuilder(T); int s=initial;
    while(true){ int old=s;
      for(int i=0;i<8;i++) if((rules&(1<<i))!=0 && (s&(i%4))==i%4 && (s&(1<<(i/4)))==0){
        s|=1<<(i/4); t.append("P|r").append(i).append('\n'); break;
      }
      if(s==old)return t.toString();
    }
  }
  private static int bits(List<List<String>> facts) {
    int mask=0; for(var f:facts) { require(f.size()==1 && (f.get(0).equals("a")||f.get(0).equals("b"))); mask|=1<<(f.get(0).charAt(0)-'a'); } return mask;
  }
  public static void main(String[] args) {
    int cases=0, mutations=0, cuts=0;
    for(int rules=0;rules<256;rules++)for(int initial=0;initial<4;initial++){
      String p=program(rules,initial), t=trace(rules,initial);
      int least=3;
      for(int model=0;model<4;model++) if((model&initial)==initial && round(rules,model)==model)least&=model;
      var r=check(p,t,4096,1000000);
      require(r.status()==Status.COMPLETE && bits(r.facts())==least);cases++;
      require(check(p,t,4096,r.work()).equals(r));cuts++;
      if(r.work()>0){require(check(p,t,4096,r.work()-1).status()==Status.INDETERMINATE);cuts++;}
      require(check(p,t+"P|unknown\n",4096,1000000).status()==Status.INVALID);mutations++;
      if(!t.equals(T)){
        require(check(p,T,4096,1000000).status()==Status.INVALID);mutations++;
        require(check(p,t+t.substring(T.length()),4096,1000000).status()==Status.INVALID);mutations++;
      }
    }
    String typed=P+"C|a|X\nC|b|Y\nR|edge|X|Y\nR|goal|X\nF|edge|a|b\nQ|r|goal,?x|edge,?x,?y\n";
    var good=check(typed,T+"P|r|a|b\n",2,1000000);
    require(good.status()==Status.COMPLETE && good.facts().equals(List.of(List.of("edge","a","b"),List.of("goal","a"))));
    require(check(typed,T+"P|r|b|a\n",2,1000000).status()==Status.INVALID);
    require(check(typed,T+"P|r|a\n",2,1000000).status()==Status.INVALID);
    require(check(typed,T+"P|r|a|b\n",1,1000000).status()==Status.INDETERMINATE);
    require(check(typed,T+"P|r|a|b",2,1000000).status()==Status.INVALID);
    String empty=P+"R|a|X\nR|b|X\nQ|r|b,?x|a,?x\n";
    require(check(empty,T,0,1000000).status()==Status.COMPLETE);
    require(FiniteOntologyCertificate.verify(bytes(typed),new byte[262145],2,1000000).status()==Status.INDETERMINATE);
    require(FiniteOntologyCertificate.verify(bytes(typed),null,2,1000000).status()==Status.INVALID);
    System.out.printf("ground cases=%d mutation controls=%d budget boundaries=%d typed/boundary controls=8%n",cases,mutations,cuts);
  }
}
