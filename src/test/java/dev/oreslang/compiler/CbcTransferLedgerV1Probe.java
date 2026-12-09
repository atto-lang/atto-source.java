package dev.oreslang.compiler;
import java.util.Arrays;
import static dev.oreslang.compiler.CbcTransferLedgerV1.*;
public final class CbcTransferLedgerV1Probe {
    static int cases, accepted, terminals;
    static boolean trace;
    static void need(boolean b){if(!b)throw new AssertionError();}
    // Independent slot->root oracle, with separate terminal sets.
    record Model(int[] slots,int dropped,int returned){
        Model apply(int op,int a,int b){
            int root=slots[a];if(root==0)return null;
            int[] next=slots.clone();next[a]=0;
            if(op==0){if(slots[b]!=0||returned!=0)return null;next[b]=root;return new Model(next,dropped,returned);}
            if(op==1)return new Model(next,dropped|(1<<root),returned);
            if(returned!=0)return null;
            return new Model(next,dropped,root);
        }
        int location(int root){for(int i=1;i<slots.length;i++)if(slots[i]==root)return i;return returned==root?RETURNED:(dropped&(1<<root))!=0?DROPPED:0;}
    }
    static boolean finish(State s,boolean ret){try{s.finish(ret);return true;}catch(IllegalArgumentException e){return false;}}
    static void walk(State s,Model m,int depth,String path){
        int[] before={s.location(1),s.location(2),s.location(3)};
        for(int r=1;r<=3;r++)need(s.location(r)==m.location(r));
        for(int a=1;a<=3;a++)need(s.rootAt(a)==m.slots()[a]);
        for(boolean ret:new boolean[]{false,true}){boolean ok=finish(s,ret);need(ok==(Arrays.stream(m.slots()).allMatch(x->x==0)&&(m.returned()!=0)==ret));terminals++;if(trace)System.out.printf("%s,F%d\t%d\n",path,ret?1:0,ok?1:0); }
        if(depth==0)return;
        for(int op=0;op<3;op++)for(int a=1;a<=3;a++)for(int b=1;b<=(op==0?3:1);b++){
            Model expected=m.apply(op,a,b);State actual=null;
            try{actual=switch(op){case 0->s.move(a,b);case 1->s.drop(a);default->s.publish(a);};}catch(IllegalArgumentException e){need(expected==null);}
            cases++;need((actual==null)==(expected==null));
            for(int r=1;r<=3;r++)need(s.location(r)==before[r-1]);
            String next=path+","+op+a+b;
            if(trace){if(actual==null)System.out.printf("%s\t0\n",next);else System.out.printf("%s\t1\t%d,%d,%d\n",next,actual.location(1),actual.location(2),actual.location(3));}
            if(actual!=null){accepted++;walk(actual,expected,depth-1,next); }
        }
    }
    static void denied(Runnable r){try{r.run();throw new AssertionError("accepted invalid");}catch(IllegalArgumentException e){}}
    public static void main(String[] args){
        trace=args.length==1&&args[0].equals("--trace");need(args.length==0||trace);
        for(int mask=0;mask<8;mask++){
            final int bits=mask;int[] roots=java.util.stream.IntStream.rangeClosed(1,3).filter(x->(bits&(1<<(x-1)))!=0).toArray();
            int[] slots=new int[4];for(int r:roots)slots[r]=r;
            walk(initial(roots),new Model(slots,0,0),5,Integer.toString(mask));
        }
        denied(()->initial(1,1));denied(()->initial(0));denied(()->initial(257));
        State s=initial(256);need(s.move(256,1).publish(1).location(256)==RETURNED);need(s.location(256)==256);
        denied(()->s.move(256,256));denied(()->s.move(256,0));denied(()->s.drop(0));
        if(!trace)System.out.printf("CBC_TRANSFER_PASS transitions=%d accepted=%d terminals=%d controls=7%n",cases,accepted,terminals);
    }
}
