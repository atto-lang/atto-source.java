import java.util.*;

// Standalone typed-IR prototype. Only trusted compiler analysis may supply facts.
public final class Assurance {
    enum Profile { STANDARD, STRICT, VERIFIED, CRITICAL }
    enum Effect { INFERENCE, NETWORK, BLOCKING, UNSAFE, NONDETERMINISTIC, SUSPENDS }
    enum Proof { CHECKED, UNKNOWN, REFUTED }
    enum Decision { STATIC, GUARD, REJECT }
    record Function(Set<Effect> local, Set<Effect> declared, List<String> calls) {}
    static boolean check(Map<String,Function> module){
        Map<String,Set<Effect>> closure=new HashMap<>();
        module.forEach((k,f)->closure.put(k,new HashSet<>(f.local())));
        boolean changed;
        do {
            changed=false;
            for(var entry:module.entrySet()) for(String callee:entry.getValue().calls()){
                if(!closure.containsKey(callee)) return false;
                changed|=closure.get(entry.getKey()).addAll(closure.get(callee));
            }
        } while(changed);
        return module.entrySet().stream().allMatch(e->e.getValue().declared().containsAll(closure.get(e.getKey())));
    }
    static Decision lower(Profile p, Proof proof, boolean provenance, boolean unsafe,
                          boolean bounded, boolean guardable){
        if(proof==Proof.REFUTED || (p!=Profile.STANDARD && (!provenance || unsafe))
           || (p==Profile.CRITICAL && !bounded)) return Decision.REJECT;
        if(proof==Proof.CHECKED) return Decision.STATIC;
        return guardable && (p==Profile.STANDARD || p==Profile.STRICT)?Decision.GUARD:Decision.REJECT;
    }
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
        for(Effect effect:Effect.values()){
            var e=Set.of(effect);
            var leaf=new Function(e,e,List.of());
            var mid=new Function(Set.of(),e,List.of("root","leaf"));
            for(boolean declared:new boolean[]{true,false}){
                var root=new Function(Set.of(),declared?e:Set.of(),List.of("mid"));
                require(check(Map.of("root",root,"mid",mid,"leaf",leaf))==declared);
            }
            require(!check(Map.of("mid",mid)));
        }
        for(Profile p:Profile.values()){
            require(lower(p,Proof.REFUTED,true,false,true,true)==Decision.REJECT);
            require(lower(p,Proof.CHECKED,true,false,true,true)==Decision.STATIC);
            require(lower(p,Proof.UNKNOWN,true,false,true,true)==(p.ordinal()<2?Decision.GUARD:Decision.REJECT));
            require(lower(p,Proof.UNKNOWN,true,false,true,false)==Decision.REJECT);
            require((lower(p,Proof.CHECKED,false,false,true,true)==Decision.STATIC)==(p==Profile.STANDARD));
            require((lower(p,Proof.CHECKED,true,true,true,true)==Decision.STATIC)==(p==Profile.STANDARD));
            require((lower(p,Proof.CHECKED,true,false,false,true)==Decision.REJECT)==(p==Profile.CRITICAL));
        }
        System.out.println("18 effect graph checks and 28 profile checks passed");
    }
}
