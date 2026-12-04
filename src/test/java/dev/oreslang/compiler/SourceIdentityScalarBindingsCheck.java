package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.SourceIdentityMacroValues.Binding;
import static dev.oreslang.compiler.SourceIdentityMacroValues.Binding.*;

/** Independent host enrollment check; the loader must authenticate declarations. */
public final class SourceIdentityScalarBindingsCheck {
    private record Decl(String name) {}
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid enrollment admitted");
    }
    public static void main(String[] args) {
        Binding[] kinds = {FILE_NAME, FILE_PATH, LINE, COLUMN};
        var tables = new ArrayList<SourceIdentityScalarBindings<Decl>>();
        var originals = new ArrayList<List<Decl>>();
        var adapter = new SourceIdentityMacroValues(new SourceIdentityRegistry(1,1));
        var ctx = SourceIdentityContext.direct("pkg","src/main.atto",null,42,16);
        var expected = List.of(new SourceIdentityMacroValues.TextValue("main.atto"),
                new SourceIdentityMacroValues.TextValue("src/main.atto"),
                new SourceIdentityMacroValues.CoordinateValue(42),
                new SourceIdentityMacroValues.CoordinateValue(16));
        for(int i=0;i<64;i++) {
            var entries = new ArrayList<SourceIdentityScalarBindings.Entry<Decl>>();
            var sites = new ArrayList<Decl>();
            for (Binding kind:kinds) {
                var d=new Decl("same-name");
                sites.add(d); entries.add(new SourceIdentityScalarBindings.Entry<>(d,kind));
            }
            tables.add(new SourceIdentityScalarBindings<>(entries));
            originals.add(List.copyOf(sites)); entries.clear();
        }
        int admitted=0, foreign=0, equal=0;
        for(int i=0;i<64;i++) for(int j=0;j<4;j++) {
            var table=tables.get(i);
            var binding=table.lookup(originals.get(i).get(j));
            check(binding==kinds[j]);
            check(adapter.evaluate(binding,ctx,null,List.of()).equals(expected.get(j))); admitted++;
            check(table.lookup(new Decl("same-name"))==null); equal++;
            for(int k=0;k<64;k++) if(k!=i) {
                check(table.lookup(originals.get(k).get(j))==null); foreign++;
            }
        }
        var d=new Decl("gen_file_name");
        reject(()->new SourceIdentityScalarBindings<>(List.of(new SourceIdentityScalarBindings.Entry<>(d,FILE_NAME),new SourceIdentityScalarBindings.Entry<>(d,LINE))));
        reject(()->new SourceIdentityScalarBindings<>(List.of(new SourceIdentityScalarBindings.Entry<>(d,TRACE))));
        reject(()->new SourceIdentityScalarBindings<>(List.of(new SourceIdentityScalarBindings.Entry<>(d,null))));
        reject(()->new SourceIdentityScalarBindings<>(List.of(new SourceIdentityScalarBindings.Entry<Decl>(null,LINE))));
        reject(()->new SourceIdentityScalarBindings<Decl>(null));
        var tooMany=new ArrayList<SourceIdentityScalarBindings.Entry<Decl>>();
        for(int i=0;i<65;i++) tooMany.add(new SourceIdentityScalarBindings.Entry<>(new Decl("d"),LINE));
        reject(()->new SourceIdentityScalarBindings<>(tooMany));
        System.out.printf("%d scalar values, %d foreign and %d equal-valued declarations rejected, 6 invalid enrollment controls passed%n",admitted,foreign,equal);
    }
}
