package dev.oreslang.types;

import java.util.*;
import static dev.oreslang.types.ActorSealedFieldObligation.*;

public final class ActorSealedFieldBatchMain {
    private static final Identity OWNER = new Identity("pkg", "billing", "Worker");
    private static long cases, accepted;
    private static Requirement req(String name, Scalar type, Binding binding) {
        return new Requirement(name, type, binding, false, false, false);
    }
    private static Optional<List<String>> oracle(Identity owner, boolean actor, boolean sealed,
            List<Requirement> rs, List<Field> ss, List<String> ms) {
        if (!OWNER.equals(owner) || !actor || !sealed || rs.isEmpty()) return Optional.empty();
        for (Field s : ss) if (ss.stream().filter(t -> t.name().equals(s.name())).count() != 1) return Optional.empty();
        for (Requirement r : rs) {
            if (r.borrowed() || r.generic() || (r.binding() == Binding.LET && r.mutableReferent())
                    || rs.stream().filter(t -> t.name().equals(r.name())).count() != 1 || ms.contains(r.name())
                    || ss.stream().filter(s -> s.equals(new Field(r.name(),r.type(),r.binding(),true))).count() != 1)
                return Optional.empty();
        }
        return Optional.of(rs.stream().map(Requirement::name).toList());
    }
    private static <T> List<List<T>> sequences(List<T> alphabet, int depth) {
        List<List<T>> all = new ArrayList<>();
        all.add(List.of());
        if (depth > 0) for (T x : alphabet) for (List<T> tail : sequences(alphabet, depth-1)) {
            var row = new ArrayList<T>(); row.add(x); row.addAll(tail); all.add(List.copyOf(row));
        }
        return all;
    }
    private static void check(Identity owner, boolean actor, boolean sealed, List<Requirement> rs, List<Field> ss, List<String> ms) {
        var actual = ActorSealedFieldBatch.verify(OWNER,owner,actor,sealed,rs,ss,ms);
        if (!actual.equals(oracle(owner,actor,sealed,rs,ss,ms))) throw new AssertionError(rs + " / " + ss);
        cases++; if (actual.isPresent()) accepted++;
    }
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        var alphabet = new ArrayList<Requirement>(); var fields = new ArrayList<Field>();
        for (String name : List.of("x","y")) for (Scalar type : Scalar.values()) for (Binding binding : Binding.values()) {
            alphabet.add(req(name,type,binding));
            for (boolean init : List.of(false,true)) fields.add(new Field(name,type,binding,init));
        }
        var schemas = sequences(fields,2);
        for (var rs : sequences(alphabet,3)) for (var ss : schemas) check(OWNER,true,true,rs,ss,List.of());
        var x=req("x",Scalar.INT,Binding.LET); var y=req("y",Scalar.BOOL,Binding.VAL);
        var good=List.of(new Field("x",Scalar.INT,Binding.LET,true),new Field("y",Scalar.BOOL,Binding.VAL,true));
        for (var rs : List.of(List.of(x,y),List.of(y,x),List.of(x,x),
                List.of(x,new Requirement("y",Scalar.BOOL,Binding.VAL,true,false,false)),
                List.of(x,new Requirement("y",Scalar.BOOL,Binding.VAL,false,true,false)),
                List.of(new Requirement("x",Scalar.INT,Binding.LET,false,false,true),y)))
            for (List<String> ms : List.of(List.<String>of(),List.of("x"),List.of("y")))
                for (boolean actor : List.of(true,false)) for (boolean sealed : List.of(true,false))
                    for (var owner : List.of(OWNER,new Identity("foreign","billing","Worker"),
                            new Identity("pkg","foreign","Worker"),new Identity("pkg","billing","Other")))
                        check(owner,actor,sealed,rs,good,ms);
        require(cases==159993 && accepted==202);
        var proof=ActorSealedFieldBatch.verify(OWNER,OWNER,true,true,List.of(x,y),good,List.of()).orElseThrow();
        require(proof.equals(List.of("x","y")));
        try { proof.add("forged"); throw new AssertionError("mutable proof"); } catch (UnsupportedOperationException expected) { }
        require(ActorSealedFieldBatch.verify(OWNER,OWNER,true,true,List.of(x,y),List.of(good.getFirst()),List.of()).isEmpty());
        require(ActorSealedFieldBatch.verify(OWNER,OWNER,true,true,List.of(x),good,List.of(" ")).isEmpty());
        require(ActorSealedFieldBatch.verify(OWNER,OWNER,true,true,Arrays.asList(x,null),good,List.of()).isEmpty());
        require(ActorSealedFieldBatch.verify(OWNER,OWNER,true,true,List.of(x),Arrays.asList(good.getFirst(),null),List.of()).isEmpty());
        System.out.println("SEALED_FIELD_JAVA_BATCH cases="+cases+" accepted="+accepted+" rejected="+(cases-accepted));
    }
}
