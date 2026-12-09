package dev.oreslang.runtime;
import java.util.concurrent.*;
class Check {
  static long checks;
  static void check(boolean b) { checks++; if (!b) throw new AssertionError(); }
  static void enumerate(int[] order, int i) throws Exception {
    if (i==order.length) { for(int mask=0;mask<32;mask++) run(order,mask); return; }
    for(int j=i;j<order.length;j++){int v=order[i];order[i]=order[j];order[j]=v;enumerate(order,i+1);v=order[i];order[i]=order[j];order[j]=v;}
  }
  static void run(int[] order,int mask) throws Exception {
    var n=new ActorSubtreeRetirement[5]; for(int i=0;i<5;i++)n[i]=new ActorSubtreeRetirement();
    n[1].attachTo(n[0]);n[2].attachTo(n[0]);n[3].attachTo(n[1]);n[4].attachTo(n[1]);
    int[] descendants={31,26,4,8,16}; int done=0;
    for(int x:order){n[x].completeLocal((mask&(1<<x))==0);done|=1<<x;
      for(int j=0;j<5;j++)check(n[j].qualified()==((done&descendants[j])==descendants[j]&&(mask&descendants[j])==0));}
    for(int j=0;j<5;j++){check(n[j].awaitQualified(0,TimeUnit.NANOSECONDS)==((mask&descendants[j])==0));try{n[j].completeLocal(true);throw new AssertionError();}catch(IllegalStateException expected){checks++;}}
  }
  public static void main(String[] a) throws Exception {
    enumerate(new int[]{0,1,2,3,4},0);
    try(var pool=Executors.newFixedThreadPool(4)){for(int i=0;i<1000;i++){
      var p=new ActorSubtreeRetirement();var c=new ActorSubtreeRetirement();var d=new ActorSubtreeRetirement();c.attachTo(p);d.attachTo(p);boolean pass=i%2==0;
      var f=pool.submit(()->p.completeLocal(true));var g=pool.submit(()->c.completeLocal(pass));var h=pool.submit(()->d.completeLocal(true));f.get();g.get();h.get();check(p.qualified()==pass);
    }}
    var root=new ActorSubtreeRetirement();var tail=root;for(int i=0;i<20000;i++){var child=new ActorSubtreeRetirement();child.attachTo(tail);tail.completeLocal(true);tail=child;}tail.completeLocal(true);check(root.qualified());
    System.out.println("SUBTREE_RETIREMENT_CHECKS="+checks);
  }
}
