import java.util.ArrayList;
public final class BoundedArrayTest {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
        long attempts=0,denials=0,checks=0;
        for(int budget=-1;budget<=249;budget++)for(int history=0;history<32;history++){
            BoundedArrayV1 a=new BoundedArrayV1(budget);
            ArrayList<Long> oracle=new ArrayList<>();
            boolean valid=budget>=8&&budget<=248;
            int cap=valid?1:0,used=cap;
            for(int i=0;i<20;i++){
                long value=i%3==0?Long.MIN_VALUE:history*100L+i;
                boolean ok=valid;
                if(ok&&oracle.size()==cap){
                    if(cap==16||(used+2*cap)*8>budget)ok=false;
                    else{used+=2*cap;cap*=2;}
                }
                require(a.add(value)==(ok?0:12));attempts++;
                if(ok)oracle.add(value);else denials++;
                require(a.size()==oracle.size()&&a.capacity()==cap&&a.chargedBytes()==used*8);
                if(!oracle.isEmpty()){
                    int slot=(history+i)%oracle.size();
                    require(a.set(slot,-42)==0);oracle.set(slot,-42L);
                }
                for(int k=0;k<oracle.size();k++){require(a.get(k)==oracle.get(k));checks++;}
                for(long k:new long[]{-1,4294967296L,Long.MIN_VALUE,Long.MAX_VALUE,oracle.size()}){
                    require(!a.containsIndex(k));
                    require(a.set(k,99)==10);checks+=2;
                }
                for(int k=0;k<oracle.size();k++){require(a.get(k)==oracle.get(k));checks++;}
            }
            a.reset();require(a.size()==0&&a.capacity()==(valid?1:0)&&a.chargedBytes()==(valid?8:0));
            require(a.add(42)==(valid?0:12));if(valid)require(a.get(0)==42);
            try {a.get(-1);throw new AssertionError("invalid get accepted");}
            catch(IndexOutOfBoundsException expected){}
        }
        require(attempts==160640&&denials==116608&&checks==3104000);
        System.out.println("NATIVE_BOUNDED_ARRAY_PASS attempts="+attempts+" denials="+denials+" checks="+checks);
    }
}
