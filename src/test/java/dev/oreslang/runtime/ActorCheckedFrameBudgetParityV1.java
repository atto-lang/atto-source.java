package dev.oreslang.runtime;
public final class ActorCheckedFrameBudgetParityV1 {
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int cases=0, admitted=0, denied=0;
        for(int cap=1;cap<=16;cap++) for(int depth=1;depth<=3;depth++)
        for(int a=1;a<=cap;a++) for(int b=1;b<=17;b++) {
            var budget=new ActorCheckedFrameBudget(cap,depth);
            var first=budget.enter_frame(a);
            require(budget.used_bytes()==a && budget.active_frames()==1);
            boolean expected=depth>=2 && b<=cap-a, accepted=false;
            try {
                var second=budget.enter_frame(b);
                accepted=true;
                require(expected && budget.used_bytes()==a+b && budget.active_frames()==2);
                budget.leave_frame(second);
            } catch(ActorCheckedFrameBudget.Overflow e) {
                require(!expected && budget.terminal_overflow().isPresent());
                require(e.limit()==(depth<2?ActorCheckedFrameBudget.Limit.FRAME_COUNT:ActorCheckedFrameBudget.Limit.BYTE_CAPACITY));
            }
            require(expected==accepted && budget.used_bytes()==a && budget.active_frames()==1);
            budget.leave_frame(first);
            require(budget.used_bytes()==0 && budget.active_frames()==0);
            require(budget.terminal_overflow().isPresent()==!expected);
            cases++; if(accepted) admitted++; else denied++;
        }
        require(cases==6936 && admitted==1360 && denied==5576);
        System.out.printf("CHECKED_FRAME_PARITY_PASS cases=%d admitted=%d denied=%d%n",cases,admitted,denied);
    }
}
