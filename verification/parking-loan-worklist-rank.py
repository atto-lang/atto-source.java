"""Check the actual Java known-parking closure, using temporary instrumented copies."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'src/main/java/dev/oreslang/types/RuntimeParkingLoanGraph.java'


def once(s, old, new):
    if s.count(old) != 1:
        raise RuntimeError('instrumentation anchor changed: ' + old)
    return s.replace(old, new)


def instrument(s, name, mutant=False):
    s = once(s, 'final class RuntimeParkingLoanGraph {',
             'final class ' + name + ' {\n    int pops, budget;')
    s = once(s, '    String firstViolation() {',
             '    String firstViolation() {\n        pops=0;')
    s = once(s, '        while (!pending.isEmpty()) {',
             '        while (!pending.isEmpty()) {\n'
             '            if (++pops>budget) throw new IllegalStateException("worklist rank exceeded");')
    if mutant:
        s = once(s, 'if (closure.add(parent)) pending.addLast(parent);',
                 'if (closure.add(parent)) { pending.addLast(parent); pending.addLast(parent); }')
    return s


PROBE = r'''
package dev.oreslang.types;
import java.util.Objects;

public final class ParkingLoanRankProbe {
    // Distinct identities, all value-equal: a value-based set/map is incorrect.
    record Key(int value) {}
    static void require(boolean ok) { if(!ok)throw new AssertionError("rank or identity mismatch"); }
    static int maxPops=0, graphs=0, rows=0;
    static void verify(boolean[][] edges, boolean[] direct, int[] order) {
        int n=direct.length;
        Key[] keys=new Key[n];
        for(int i=0;i<n;i++)keys[i]=new Key(0);
        boolean[] closure=direct.clone();
        for(int pass=0;pass<n;pass++)for(int i=0;i<n;i++)for(int j=0;j<n;j++)
            if(edges[i][j]&&closure[j])closure[i]=true;
        int expectedPops=0;
        for(boolean bit:closure)if(bit)expectedPops++;
        String expected=null;
        for(int i:order)if(closure[i]){expected="loan-"+i;break;}
        var actual=new RuntimeParkingLoanGraph();
        var measured=new MeasuredLoanGraph();
        measured.budget=n;
        for(int i=0;i<n;i++){
            if(direct[i]){actual.markParking(keys[i]);measured.markParking(keys[i]);}
            for(int j=0;j<n;j++)if(edges[i][j]){
                // Duplicate edges must not duplicate queue entries.
                for(int repeat=0;repeat<2;repeat++){
                    actual.edge(keys[i],keys[j],null);measured.edge(keys[i],keys[j],null);
                }
            }
        }
        for(int i:order){actual.edge(null,keys[i],"loan-"+i);measured.edge(null,keys[i],"loan-"+i);}
        for(int repeat=0;repeat<2;repeat++){
            require(Objects.equals(actual.firstViolation(),expected));
            require(Objects.equals(measured.firstViolation(),expected));
            require(measured.pops==expectedPops);
        }
        maxPops=Math.max(maxPops,measured.pops);graphs++;rows+=n;
    }
    public static void main(String[] args){
        verify(new boolean[0][0],new boolean[0],new int[0]);
        int[][] orders={{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
        for(int g=0;g<512;g++){
            boolean[][] edges=new boolean[3][3];
            for(int i=0;i<3;i++)for(int j=0;j<3;j++)edges[i][j]=(g&(1<<(3*i+j)))!=0;
            for(int seed=0;seed<8;seed++){
                boolean[] direct=new boolean[3];for(int i=0;i<3;i++)direct[i]=(seed&(1<<i))!=0;
                for(int[] order:orders)verify(edges,direct,order);
            }
        }
        int n=1024;
        boolean[][] chain=new boolean[n][n];boolean[] direct=new boolean[n];int[] order=new int[n];
        for(int i=0;i<n;i++){chain[i][(i+1)%n]=true;order[i]=i;}direct[n-1]=true;
        verify(chain,direct,order);
        var mutant=new MutantLoanGraph();mutant.budget=2;
        Key a=new Key(0),b=new Key(0);mutant.edge(a,b,null);mutant.markParking(b);
        boolean caught=false;
        try{mutant.firstViolation();}catch(IllegalStateException e){if(!e.getMessage().equals("worklist rank exceeded"))throw e;caught=true;}
        require(caught&&graphs==24578&&rows==74752&&maxPops==1024);
        System.out.printf("JAVA_LOAN_RANK_PASS graphs=%d rows=%d max_pops=%d mutation_controls=1%n",graphs,rows,maxPops);
    }
}
'''


def main():
    src=SOURCE.read_text()
    with tempfile.TemporaryDirectory() as tmp:
        p=Path(tmp)
        for name,text in [('MeasuredLoanGraph',instrument(src,'MeasuredLoanGraph')),
                          ('MutantLoanGraph',instrument(src,'MutantLoanGraph',True)),
                          ('ParkingLoanRankProbe',PROBE)]:
            (p/(name+'.java')).write_text(text)
        subprocess.run(['javac','--release','17','-Xlint:all','-Werror','-d',str(p),str(SOURCE),
                        *map(str,p.glob('*.java'))],check=True,timeout=60)
        subprocess.run(['java','-Xmx256m','-cp',str(p),'dev.oreslang.types.ParkingLoanRankProbe'],check=True,timeout=90)


if __name__=='__main__':
    main()
