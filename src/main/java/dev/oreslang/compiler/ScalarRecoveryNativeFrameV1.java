package dev.oreslang.compiler;

/**
 * C11 lowering of the restricted, source-checked scalar recovery profile.
 * This is not the general exception engine. Only admitted normal returns and
 * locally resolved explicit raises are lowered; no observable ErrorView,
 * foreign callback, allocation, host unwinding or suspension is introduced.
 */
public final class ScalarRecoveryNativeFrameV1 {
    private ScalarRecoveryNativeFrameV1() {}

    public static String emit(String source,int stackBudget) {
        return emitChecked(ScalarRecoveryFrameAdmissionV1.lower(source,stackBudget));
    }
    private static String literal(long v) {
        return v==Long.MIN_VALUE?"INT64_MIN":v<0?"(-INT64_C("+(-v)+"))":"INT64_C("+v+")";
    }
    private static IllegalArgumentException deny() {
        return new IllegalArgumentException("E_SCALAR_RECOVERY_NATIVE_FRAME_V1: invalid checked plan");
    }
    private static String emitChecked(ScalarRecoveryFrameAdmissionV1.Plan plan) {
        int n=plan.captures().size();
        if(n<1||n>AggregateCfgLifetimeAdmission.MAX_OWNERS||plan.stackBytes()!=n*8)
            throw deny();
        for(int i=0;i<n;i++) {
            var c=plan.captures().get(i);
            if(c.owner()!=i||c.offset()!=8*i) throw deny();
        }
        int resolved=-1;
        if(!plan.visited().isEmpty()) {
            if(plan.visited().size()>n)throw deny();
            for(int i=0;i<plan.visited().size();i++) {
                int owner=n-1-i;
                boolean last=i==plan.visited().size()-1;
                if(plan.visited().get(i)!=owner||plan.captures().get(owner).delegates()==last)
                    throw deny();
                if(last)resolved=owner;
            }
            if(plan.captures().get(resolved).value()!=plan.result()) throw deny();
        }
        var c=new StringBuilder("""
                #include <stdint.h>
                #include <stddef.h>
                _Static_assert(sizeof(int64_t)==8,"requires 8-byte cells");
                int atto_recover_guest(int64_t *out) {
                  if(out==NULL) return -1;
                """);
        c.append("  _Alignas(8) volatile int64_t captures[").append(n).append("];\n");
        for(var slot:plan.captures())
            c.append("  captures[").append(slot.owner()).append("] = ").append(literal(slot.value())).append(";\n");
        // In this closed profile every handler's decision is statically known;
        // the visited order was verified before emission. Unvisited captures
        // are retired too. Do not replace the selected capture read with an
        // unrelated literal: the emitted program must consume its frame slot.
        if(resolved<0)c.append("  (void)captures;\n  const int64_t result = ").append(literal(plan.result())).append(";\n");
        else c.append("  const int64_t result = captures[").append(resolved).append("];\n");
        for(int i=n-1;i>=0;i--)
            c.append("  captures[").append(i).append("] = INT64_C(0);\n");
        return c.append("  *out = result;\n  return 0;\n}\n").toString();
    }
}
