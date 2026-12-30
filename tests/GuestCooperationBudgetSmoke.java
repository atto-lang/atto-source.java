import dev.oreslang.runtime.GuestCooperationBudget;
import static dev.oreslang.runtime.GuestCooperationBudget.Admission.*;
public final class GuestCooperationBudgetSmoke {
    static void require(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        GuestCooperationBudget b=new GuestCooperationBudget(10_000_000);
        int seed=0x12345678;long total=0,dispatch=0;
        boolean trace=args.length>0;
        for(int i=0;i<20000;i++){
            seed=seed*1664525+1013904223;
            long w=(seed&127)+1;
            var a=b.admitOperation(w);
            if(trace)System.out.println(a.ordinal()+","+b.remainingFuel());
            if(dispatch+w>512){
                require(a==DispatchFull&&b.remainingFuel()==10_000_000-total);
                b.beginDispatch();dispatch=0;a=b.admitOperation(w);
                if(trace)System.out.println(a.ordinal()+","+b.remainingFuel());
            }
            require(a==((total+w)/128!=total/128?Poll:Continue));
            total+=w;dispatch+=w;require(b.remainingFuel()==10_000_000-total);
        }
        var e=new GuestCooperationBudget(129);
        require(e.admitOperation(127)==Continue);
        for(long bad:new long[]{-1,0,129,Long.MAX_VALUE}){
            try{e.admitOperation(bad);throw new AssertionError();}
            catch(IllegalArgumentException expected){require(e.remainingFuel()==2);}
        }
        try{e.admitOperation(3);throw new AssertionError();}
        catch(IllegalStateException expected){require(e.remainingFuel()==2);}
        e.beginDispatch();require(e.admitOperation(2)==Poll&&e.remainingFuel()==0);
        try{e.admitOperation(1);throw new AssertionError();}
        catch(IllegalStateException expected){require(e.remainingFuel()==0);}
        if(!trace)System.out.println("JAVA_HARD_ADMISSION_PASS");
    }
}
