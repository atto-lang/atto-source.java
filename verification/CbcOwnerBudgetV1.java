// Bounded synchronized host reference; not production actor runtime.
public final class CbcOwnerBudgetV1 {
    private record State(long version,long a,long b) {
        long stamp(int o){return o==0?a:b;}
        int active(){return (a>0?1:0)+(b>0?1:0);}
    }
    private record Receipt(Object realm,int owner,long stamp) {}
    private static final class Ledger {
        private final Object realm=new Object();
        private final long limit;
        private State s;
        Ledger(long l,State initial){limit=l;s=initial;require(l>0&&s.version>=0&&s.version<=l&&s.a>=0&&s.b>=0&&s.a<=s.version&&s.b<=s.version&&(s.a==0||s.b==0||s.a!=s.b)&&s.active()<=l-s.version);}
        synchronized State read(){return s;}
        synchronized Receipt receipt(int o,long stamp){return new Receipt(realm,o,stamp);}
        synchronized boolean valid(int o,Receipt h){return h!=null&&h.realm==realm&&h.owner==o&&h.stamp>0&&h.stamp==s.stamp(o);}
        synchronized Receipt apply(int op,int o,Receipt h,boolean fits){
            if(o<0||o>1)return null;
            long slack=limit-s.version-s.active();
            if(!(op==0?s.stamp(o)==0&&fits&&slack>=2:op==1?valid(o,h)&&fits&&slack>=1:op==2&&valid(o,h)))return null;
            long v=Math.incrementExact(s.version),next=op==2?0:v;
            s=o==0?new State(v,next,s.b):new State(v,s.a,next);
            return new Receipt(realm,o,v);
        }
    }
    private static void require(boolean b){if(!b)throw new AssertionError("owner budget invariant");}
    public static void main(String[] args) throws InterruptedException {
        long cases=0,accepted=0,denied=0;
        for(long l=1;l<=16;l++)for(long v=0;v<=l;v++)for(long a=0;a<=v;a++)for(long b=0;b<=v;b++){
            State initial=new State(v,a,b);int n=initial.active();if((a>0&&a==b)||n>l-v)continue;
            for(int op=0;op<3;op++)for(int o=0;o<2;o++)for(int owner=0;owner<2;owner++)for(long h=0;h<=v+1;h++)for(int realm=0;realm<2;realm++)for(int f=0;f<2;f++){
                Ledger x=new Ledger(l,initial);Receipt receipt=realm==1?x.receipt(owner,h):new Receipt(new Object(),owner,h);
                boolean auth=realm==1&&owner==o&&h>0&&h==initial.stamp(o);
                boolean expected=op==0?initial.stamp(o)==0&&f==1&&v+n+2<=l:op==1?auth&&f==1&&v+n+1<=l:auth;
                Receipt r=x.apply(op,o,receipt,f==1);require((r!=null)==expected);State after=x.read();cases++;
                if(expected){accepted++;long next=op==2?0:v+1;require(after.equals(o==0?new State(v+1,next,b):new State(v+1,a,next)));if(op!=0)require(!x.valid(o,receipt));}
                else{denied++;require(after.equals(initial));}
                require(after.active()<=l-after.version);
            }
        }
        long m=Long.MAX_VALUE;Ledger boundary=new Ledger(m,new State(m-2,m-3,m-2));Receipt a=boundary.receipt(0,m-3),b=boundary.receipt(1,m-2);
        require(boundary.apply(1,0,a,true)==null);require(boundary.apply(2,0,a,false)!=null);require(boundary.apply(2,0,a,false)==null);require(boundary.valid(1,b));require(boundary.apply(2,1,b,false)!=null);require(boundary.read().equals(new State(m,0,0)));
        for(int i=0;i<128;i++){
            Ledger x=new Ledger(4,new State(0,0,0));Receipt h=x.apply(0,0,null,true);require(h!=null);Receipt[] out=new Receipt[2];
            Thread t=new Thread(()->out[0]=x.apply(2,0,h,false));Thread u=new Thread(()->out[1]=x.apply(2,0,h,false));t.start();u.start();t.join();u.join();
            require((out[0]!=null)!=(out[1]!=null));require(x.read().equals(new State(2,0,0)));require(!x.valid(0,h));
        }
        System.out.printf("CBC_OWNER_BUDGET_PASS cases=%d accepted=%d denied=%d races=128%n",cases,accepted,denied);
    }
}
