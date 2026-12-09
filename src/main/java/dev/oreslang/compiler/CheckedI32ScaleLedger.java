package dev.oreslang.compiler;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/** Context-conservative identity ledger; zero/unknown/conflicting shifts veto. */
final class CheckedI32ScaleLedger<K> {
    private final IdentityHashMap<K,Integer> decisions=new IdentityHashMap<>();

    void observe(K key,int shift) {
        if (key==null) throw new IllegalArgumentException("missing expression identity");
        int decision=shift>=1 && shift<=30?shift:-1;
        decisions.merge(key,decision,(oldValue,newValue)->oldValue.equals(newValue)?oldValue:-1);
    }

    Map<K,Integer> snapshot() {
        IdentityHashMap<K,Integer> result=new IdentityHashMap<>();
        decisions.forEach((key,shift)->{if(shift>0)result.put(key,shift);});
        return Collections.unmodifiableMap(result);
    }
}
