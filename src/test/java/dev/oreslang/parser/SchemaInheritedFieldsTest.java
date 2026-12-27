package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.SchemaHeaderResolver.*;
import static dev.oreslang.parser.SchemaFieldContracts.*;
import static dev.oreslang.parser.SchemaInheritedFields.*;

public final class SchemaInheritedFieldsTest {
    private static int checks;
    private static void check(boolean value) { if (!value) throw new AssertionError("check " + checks); checks++; }
    private static void reject(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException expected) { check(true); return; }
        throw new AssertionError("accepted invalid override");
    }
    private static Identified field(boolean required, boolean nullable, int min, int max) {
        return new Identified("age_id", new Field("age", Scalar.I64, required, nullable, new Interval(min,max)));
    }
    private static Body body(String name, String base, List<Identified> fields, List<String> contracts, List<String> interfaces, boolean sealed) {
        return new Body(new Declaration(new SchemaHeader(name, false, base, interfaces, contracts), sealed), fields);
    }
    private static Body body(String name, String base, List<Identified> fields) { return body(name,base,fields,List.of(),List.of(),false); }
    private static Map<String, Effective> run(Identified base, Identified child) {
        return compose(List.of(body("root",null,List.of(base)),body("child","root",List.of(child))),List.of(),List.of());
    }
    private static boolean accepts(Identified item, int v) {
        Field f=item.field();
        return v==0 ? !f.required() : v==1 ? f.nullable() : v-5>=f.interval().min() && v-5<=f.interval().max();
    }
    public static void main(String[] args) {
        var root=field(true,false,-2,2); var narrow=field(true,false,0,1);
        var other=new Identified("other_id",new Field("other",Scalar.BOOL,true,false,null));
        check(compose(List.of(body("root",null,List.of(root)),body("child","root",List.of(narrow,other))),List.of(),List.of()).get("child").fields().size()==2);
        check(compose(List.of(body("root",null,List.of(root)),body("child","root",List.of())),List.of(),List.of()).get("child").fields().equals(List.of(root)));
        reject(()->run(root,new Identified("new_id",narrow.field())));
        reject(()->run(root,new Identified("age_id",new Field("renamed",Scalar.I64,true,false,new Interval(0,1)))));
        reject(()->run(root,new Identified("age_id",new Field("age",Scalar.BOOL,true,false,null))));
        reject(()->run(root,field(false,false,0,1)));
        reject(()->run(root,field(true,true,0,1)));
        reject(()->run(root,field(true,false,-3,1)));
        reject(()->compose(List.of(body("root",null,List.of(root)),body("child","root",List.of(narrow,new Identified("age_id",other.field())))),List.of(),List.of()));
        reject(()->compose(List.of(body("root",null,List.of(root),List.of(),List.of(),true),body("child","root",List.of())),List.of(),List.of()));
        var obs=List.of(new NamedObligation("c",Kind.CONTRACT));
        var ds=List.of(body("root",null,List.of(root),List.of("c"),List.of(),false),body("child","root",List.of(narrow)));
        var catalog=List.of(new Contract("c",List.of(root.field())));
        var results=compose(ds,obs,catalog);
        check(results.values().stream().allMatch(Effective::admitted));
        check(results.equals(compose(ds.reversed(),obs,catalog)));
        check(compose(ds,obs,List.of()).values().stream().allMatch(r->!r.admitted()&&r.contracts().results().getFirst().status()==Status.UNKNOWN));
        var failed=compose(ds,obs,List.of(new Contract("c",List.of(narrow.field()))));
        check(!failed.get("child").admitted()&&failed.get("child").contracts().admitted()&&!failed.get("root").admitted());
        check(!compose(List.of(body("root",null,List.of(root),List.of(),List.of("i"),false)),List.of(new NamedObligation("i",Kind.INTERFACE)),List.of()).get("root").admitted());
        var many=new ArrayList<Identified>();
        for(int i=0;i<256;i++) many.add(new Identified("f"+i,new Field("f"+i,Scalar.BOOL,true,false,null)));
        reject(()->compose(List.of(body("root",null,many),body("child","root",List.of(other))),List.of(),List.of()));
        var profiles=new ArrayList<Identified>();
        for(int a=-2;a<=2;a++) for(int b=a;b<=2;b++) for(boolean r:new boolean[]{false,true}) for(boolean n:new boolean[]{false,true}) profiles.add(field(r,n,a,b));
        int pairs=0,admit=0,deny=0;
        for(var base:profiles) for(var child:profiles) {
            boolean expected=true;
            for(int v=0;v<9;v++) if(accepts(child,v)&&!accepts(base,v)) { expected=false; break; }
            boolean actual;
            try { actual=run(base,child).values().stream().allMatch(Effective::admitted); }
            catch(IllegalArgumentException e) { actual=false; }
            check(expected==actual); pairs++; if(actual) admit++; else deny++;
        }
        check(pairs==3600&&admit==630&&deny==2970);
        System.out.println(checks+" checks; "+pairs+" pairs; "+admit+" accepted; "+deny+" rejected");
    }
}
