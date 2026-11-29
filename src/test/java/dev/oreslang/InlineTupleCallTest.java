package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class InlineTupleCallTest {
    private static final String PREFIX =
        "pub fnc foo(int v, Tuple[int,int,int] g): int { return v*1000+g[0]*100+g[1]*10+g[2]; } ";
    private static String program(String args) {
        return PREFIX + "pub fnc main(): int { return foo(" + args + "); }";
    }
    private static Ast.FunctionDecl main(String src) {
        return Parser.parseStrictAtto(src).modules().stream().flatMap(m -> m.declarations().stream())
            .filter(d -> d instanceof Ast.FunctionDecl fn && fn.name().equals("main"))
            .map(d -> (Ast.FunctionDecl)d).findFirst().orElseThrow();
    }
    private static Ast.CallExpr call(String args) {
        return assertInstanceOf(Ast.CallExpr.class,
            ((Ast.ReturnStmt)main(program(args)).body().getFirst()).value());
    }
    @Test void parserKeepsTupleInOneArgumentSlot() {
        var positional=call("5, .(1,2,3)");
        assertEquals(2,positional.arguments().size());
        var tuple=assertInstanceOf(Ast.TupleExpr.class,positional.arguments().get(1));
        assertEquals(3,tuple.elements().size());
        for(String args : new String[]{"v=5,g=.(1,2,3)","g=.(1,2,3),v=5","v:5,g:.(1,2,3)"}) {
            var named=call(args);
            assertEquals(2,named.arguments().size());
            var field=named.arguments().stream().map(a -> assertInstanceOf(Ast.NamedArgExpr.class,a))
                .filter(a -> a.name().equals("g")).findFirst().orElseThrow();
            assertEquals(tuple,field.value());
        }
        var mixed=call("5,g=.(1,2,3)");
        assertEquals(2,mixed.arguments().size());
        assertEquals(tuple,assertInstanceOf(Ast.NamedArgExpr.class,mixed.arguments().get(1)).value());
        assertEquals(positional,call("5,(1,2,3)"));
    }
    @Test void tupleTypeAndEmptyKindsStayDistinct() {
        var p=Parser.parseStrictAtto(program("5,.(1,2,3)"));
        var fn=p.modules().stream().flatMap(m -> m.declarations().stream())
            .filter(d -> d instanceof Ast.FunctionDecl f && f.name().equals("foo"))
            .map(d -> (Ast.FunctionDecl)d).findFirst().orElseThrow();
        assertEquals(Ast.TypeRef.tupleType(java.util.List.of(Ast.TypeRef.simple("int"),Ast.TypeRef.simple("int"),Ast.TypeRef.simple("int"))),fn.parameters().get(1).type());
        var body=main("pub fnc main(): void { const Tuple t=.(); const Tuple u=(||); const Record r=(:); const Record s={||}; return; }").body();
        assertEquals(((Ast.BindingStmt)body.get(0)).initializer(),((Ast.BindingStmt)body.get(1)).initializer());
        assertEquals(((Ast.BindingStmt)body.get(2)).initializer(),((Ast.BindingStmt)body.get(3)).initializer());
        assertInstanceOf(Ast.TupleExpr.class,((Ast.BindingStmt)body.get(0)).initializer());
        assertInstanceOf(Ast.ObjectExpr.class,((Ast.BindingStmt)body.get(2)).initializer());
    }
    @Test void malformedArgumentsRejectInParser() {
        for(String args : new String[]{"v=5,.(1,2,3)","g=.(1,2,3),g=.(4,5,6)","5,.(1,,3)","5,.(x=1,2,3)","5,. (1,2,3)"})
            assertThrows(IllegalArgumentException.class,()->call(args),args);
    }
    @Test void executeTypedTupleCalls() {
        for(String args : new String[]{"5,.(1,2,3)","v=5,g=.(1,2,3)","g=.(1,2,3),v=5","5,g=.(1,2,3)","v:5,g:.(1,2,3)","5,(1,2,3)"}) {
            String src=program(args);
            Ast.Program checked=OresCompiler.parseAndTypeCheckStrictAtto(src);
            try(OresLanguage.PrecheckedProgramScope lease=OresLanguage.openPrecheckedProgram("inline-tuple-call.atto",src,checked);
                Context context=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(5123L,context.eval(Source.newBuilder(OresLanguage.ID,src,"inline-tuple-call.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(),args);
            }
        }
    }
    @Test void finiteTupleProjectionRetainsExactSourceWidth() {
        for (String source : new String[]{
                "pub fnc foo(Tuple[int,Tuple[int,int]] g): int { return g[0]+g[1][0]+g[1][1]; }",
                "pub fnc foo(Tuple[i32] g): i32 { return g[0]; }",
                "pub fnc foo(Tuple[i64] g): i64 { return g[0]; }"}) {
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source),source);
        }
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheckStrictAtto(
                "pub fnc foo(Tuple[i32] g): i64 { return g[0]; }"));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheckStrictAtto(
                "pub fnc foo(Tuple[int] g): int { return g[1]; }"));
    }
    @Test void typeAndSlotMismatchesRejectBeforeGuest() {
        for(String args : new String[]{"5,.(1,2)","5,.(1,2,true)","5,.(1,2,3,4)","5,.()","5,(:)","5,{x:1,y:2,z:3}","5,v=6,g=.(1,2,3)","v=5,h=.(1,2,3)","g=.(1,2,3)"})
            assertThrows(IllegalArgumentException.class,()->OresCompiler.parseAndTypeCheckStrictAtto(program(args)),args);
    }
}
