package dev.oreslang.compiler;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import static dev.oreslang.compiler.AggregateStackLayout.*;

final class AggregateStackLayoutHarness {
    static void check(boolean b,String m){if(!b)throw new AssertionError(m);}
    static boolean live(Lifetime a,Lifetime b){return a.begin()<b.end()&&b.begin()<a.end();}
    static boolean overlap(int a,int an,int b,int bn){return a<b+bn&&b<a+an;}
    static Layout oracle(List<Lifetime> v,int budget){
        var order=new ArrayList<Integer>();for(int i=0;i<v.size();i++)order.add(i);
        order.sort(Comparator.comparingInt((Integer i)->v.get(i).begin()).thenComparingInt(i->i));
        Slot[] slots=new Slot[v.size()];int peak=0,alignment=1;
        for(var x:v)alignment=Math.max(alignment,x.alignment());
        for(int id:order){
            Lifetime x=v.get(id);int chosen=-1;
            for(int p=0;p<=budget-x.bytes();p++){
                if(p%x.alignment()!=0)continue;
                boolean ok=true;
                for(Slot s:slots)if(s!=null&&live(s.lifetime(),x)&&overlap(p,x.bytes(),s.offset(),s.lifetime().bytes()))ok=false;
                if(ok){chosen=p;break;}
            }
            if(chosen<0)return null;
            peak=Math.max(peak,chosen+x.bytes());
            if(((peak+alignment-1)/alignment)*alignment>budget)return null;
            slots[id]=new Slot(x,chosen);
        }
        return new Layout(List.of(slots),((peak+alignment-1)/alignment)*alignment,alignment);
    }
    static void compare(List<Lifetime> v,int budget,int[] counts){
        Layout expected=oracle(v,budget),actual=null;
        try{actual=plan(v,budget);}catch(IllegalArgumentException ex){check(ex.getMessage().contains("budget"),"wrong diagnostic");}
        check(java.util.Objects.equals(expected,actual),"first-fit mismatch "+v+" "+budget);
        counts[0]++;if(actual==null){counts[2]++;return;}counts[1]++;
        for(int i=0;i<v.size();i++){
            Slot a=actual.slots().get(i);check(a.offset()%a.lifetime().alignment()==0,"alignment");
            check(a.offset()+a.lifetime().bytes()<=actual.bytes(),"extent");
            for(int j=0;j<i;j++){Slot b=actual.slots().get(j);if(live(a.lifetime(),b.lifetime()))check(!overlap(a.offset(),a.lifetime().bytes(),b.offset(),b.lifetime().bytes()),"alias");}
        }
    }
    static void deny(Runnable fn){try{fn.run();throw new AssertionError("accepted malformed");}catch(IllegalArgumentException expected){}}
    public static void main(String[] args){
        var choices=new ArrayList<Lifetime>();
        for(int begin=0;begin<3;begin++)for(int end=begin+1;end<=3;end++)
            for(int bytes:new int[]{1,3,8})for(int alignment:new int[]{1,2,4})choices.add(new Lifetime(begin,end,bytes,alignment));
        int[] counts=new int[3];
        for(var a:choices)for(var b:choices)for(var c:choices)for(int budget:new int[]{0,8,16,32})compare(List.of(a,b,c),budget,counts);
        check(plan(List.of(new Lifetime(0,1,65536,64)),65536).bytes()==65536,"exact ceiling");
        check(plan(List.of(new Lifetime(0,1,32,16),new Lifetime(1,2,32,16)),32).bytes()==32,"reuse boundary");
        deny(()->plan(List.of(new Lifetime(0,2,32,16),new Lifetime(1,2,32,16)),32));
        deny(()->plan(List.of(new Lifetime(0,0,1,1)),64));
        deny(()->plan(List.of(new Lifetime(-1,1,1,1)),64));
        deny(()->plan(List.of(new Lifetime(0,1,0,1)),64));
        deny(()->plan(List.of(new Lifetime(0,1,1,3)),64));
        deny(()->plan(List.of(new Lifetime(0,1,Integer.MAX_VALUE,1)),65536));
        deny(()->plan(List.of(new Lifetime(0,1,1,64)),63));
        deny(()->plan(List.of(),65537));
        System.out.printf("AGGREGATE_STACK_LAYOUT_PASS cases=%d accepted=%d rejected=%d negatives=8%n",counts[0],counts[1],counts[2]);
    }
}
