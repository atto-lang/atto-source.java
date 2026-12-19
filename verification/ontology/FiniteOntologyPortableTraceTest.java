import dev.oreslang.runtime.ontology.FiniteOntologyCertificate;
import static dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Replays literal JS-produced traces from a pinned synthetic fixture; host-only. */
public final class FiniteOntologyPortableTraceTest {
  private static final String H="ATTO-ONTOLOGY-FINITE/1\n", T="ATTO-ONTOLOGY-TRACE/1\n", A="abcdefghijklmnopqrstuvwxyz0";
  private static int valid, mutants, cuts;
  private static void require(boolean ok) { if(!ok) throw new AssertionError("portable trace case " + valid); }
  private static FiniteOntologyCertificate.Result verify(String p,String t,int f,long w) {
    var r=FiniteOntologyCertificate.verify(p.getBytes(StandardCharsets.US_ASCII),t.getBytes(StandardCharsets.US_ASCII),f,w);
    if(r.status()!=Status.COMPLETE) require(r.facts().isEmpty() && r.work()==0);
    return r;
  }
  private static void replay(String p,String t,List<List<String>> expected,long work) {
    var r=verify(p,t,4096,1000000);
    require(r.status()==Status.COMPLETE && r.facts().equals(expected) && r.work()==work); valid++;
    require(verify(p,t,4096,work).equals(r)); cuts++;
    if(work>0){require(verify(p,t,4096,work-1).status()==Status.INDETERMINATE);cuts++;}
    if(!expected.isEmpty()){require(verify(p,t,expected.size()-1,1000000).status()==Status.INDETERMINATE);cuts++;}
    require(verify(p,t+"P|unknown\n",4096,1000000).status()==Status.INVALID);mutants++;
    if(!t.equals(T)){
      require(verify(p,t.substring(0,t.lastIndexOf('\n',t.length()-2)+1),4096,1000000).status()==Status.INVALID);mutants++;
      require(verify(p,t+t.substring(T.length()),4096,1000000).status()==Status.INVALID);mutants++;
    }
  }
  private static int round(int rules,int state) {
    int next=state; for(int i=0;i<8;i++)if((rules&(1<<i))!=0 && (state&(i%4))==i%4)next|=1<<(i/4);return next;
  }
  public static void main(String[] args) throws Exception {
    require(args.length==1);
    var lines=Files.readAllLines(Path.of(args[0]),StandardCharsets.US_ASCII);
    require(lines.size()==3 && lines.get(0).equals("ATTO-ONTOLOGY-JS-TRACE-CORPUS/1"));
    String[] g=lines.get(1).split(" ",-1),q=lines.get(2).split(" ",-1);
    require(g.length==512 && q.length==64);
    for(int m=0;m<512;m++){
      StringBuilder p=new StringBuilder(H+"C|a|N\nC|b|N\nC|c|N\nR|p|N|N\n"),t=new StringBuilder(T);
      for(int i=0;i<9;i++)if((m&(1<<i))!=0)p.append("F|p|").append(A.charAt(i/3)).append('|').append(A.charAt(i%3)).append('\n');
      p.append("Q|r|p,?x,?z|p,?x,?y|p,?y,?z\n");
      require(g[m].equals("-")||g[m].matches("[a-z0]{1,9}"));
      if(!g[m].equals("-"))for(char c:g[m].toCharArray()){
        int n=A.indexOf(c);t.append("P|r|").append(A.charAt(n/9)).append('|').append(A.charAt(n/3%3)).append('|').append(A.charAt(n%3)).append('\n');
      }
      int closure=m;
      for(int k=0;k<3;k++)for(int i=0;i<3;i++)for(int j=0;j<3;j++)if((closure&(1<<(3*i+k)))!=0 && (closure&(1<<(3*k+j)))!=0)closure|=1<<(3*i+j);
      var expected=new ArrayList<List<String>>();
      for(int i=0;i<9;i++)if((closure&(1<<i))!=0)expected.add(List.of("p",A.substring(i/3,i/3+1),A.substring(i%3,i%3+1)));
      replay(p.toString(),t.toString(),expected,45+Integer.bitCount(m)+4*(g[m].equals("-")?0:g[m].length())+Integer.bitCount(closure));
    }
    for(int r=0;r<256;r++)for(int s=0;s<4;s++){
      StringBuilder p=new StringBuilder(H+"R|a\nR|b\n"),t=new StringBuilder(T);
      for(int i=0;i<2;i++)if((s&(1<<i))!=0)p.append("F|").append(A.charAt(i)).append('\n');
      for(int i=0;i<8;i++)if((r&(1<<i))!=0){p.append("Q|r").append(i).append('|').append(A.charAt(i/4));for(int j=0;j<2;j++)if(((i%4)&(1<<j))!=0)p.append('|').append(A.charAt(j));p.append('\n');}
      String packed=q[((r&1)|((r&4)>>1)|((r&16)>>2)|((r&32)>>2))*4+s];
      require(packed.equals("-")||packed.matches("[0-7]{1,2}"));
      if(!packed.equals("-"))for(char c:packed.toCharArray())t.append("P|r").append(c).append('\n');
      int least=3;for(int model=0;model<4;model++)if((model&s)==s && round(r,model)==model)least&=model;
      var expected=new ArrayList<List<String>>();for(int i=0;i<2;i++)if((least&(1<<i))!=0)expected.add(List.of(A.substring(i,i+1)));
      replay(p.toString(),t.toString(),expected,3*Integer.bitCount(r)+2*Integer.bitCount(least));
    }
    require(valid==1536);
    System.out.printf("JS portable traces accepted=%d mutations rejected=%d budget boundaries=%d%n",valid,mutants,cuts);
  }
}
