package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import com.fasterxml.jackson.core.JsonFactory;
import java.io.StringWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Compiler-native pilot emitter: only closed, single-module scalar functions
 * with straight-line bindings/returns and unambiguous direct calls. No source
 * text scanning, guest execution, or claims of complete language coverage.
 * Unsupported checked AST constructs fail before any JSON is published.
 */
public final class AttoIndexFactsV0 {
    private AttoIndexFactsV0() {}
    private record Node(String id,String kind,String name,String evidence) {}
    private record Edge(String source,String target,String kind,String certainty,String evidence) {}
    private record Callable(Ast.FunctionDecl fn,String id) {}
    private static final int MAX_FACTS=30000;
    private static IllegalArgumentException unsupported(String why) {
        return new IllegalArgumentException("ATTO_INDEX_V0_UNSUPPORTED: "+why);
    }
    private static boolean scalar(Ast.TypeRef t) {
        return t!=null && !t.inferArguments() && t.arguments().isEmpty()
            && Set.of("int","bool").contains(t.name());
    }
    private static String hex(String text) {
        return HexFormat.of().formatHex(text.getBytes(StandardCharsets.UTF_8));
    }
    private static String hash(String text) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    /** Caller owns workspace identity and config fingerprint; output is one
     * protocol unit, not a complete delta or source freshness attestation. */
    public static String emit(String source,String unitKey) throws IOException {
        return emitInternal(source,unitKey,false);
    }
    /** Canonical JSONL declaration/call projection; unknown locations are zero,
     * not fabricated source positions. Every function is explicitly partial. */
    public static String emitV1(String source,String unitKey) throws IOException {
        return emitInternal(source,unitKey,true);
    }
    private static String emitInternal(String source,String unitKey,boolean v1) throws IOException {
        if(unitKey.isBlank() || unitKey.length()>512 || unitKey.indexOf(0)>=0)
            throw unsupported("invalid unit key");
        Ast.Program p=OresCompiler.parseAndTypeCheckStrictAtto(source);
        if(!p.imports().isEmpty() || p.namespace()!=null || p.modules().size()!=1)
            throw unsupported("closed root module required");
        Ast.ModuleDecl module=p.modules().getFirst();
        if(!module.name().equals("__root__") || !module.annotations().isEmpty() || !module.contracts().isEmpty())
            throw unsupported("root module required");
        String unit="unit:"+hex(unitKey);
        var calls=new TreeMap<String,Callable>();
        var nodes=new ArrayList<Node>();var edges=new ArrayList<Edge>();
        for(Ast.Decl d:module.declarations()) {
            if(!(d instanceof Ast.FunctionDecl f) || f.kind()!=Ast.CallableKind.FNC ||
                f.actorKind()!=Ast.ActorKind.NONE || f.async() || f.suspends() || f.generator() ||
                f.trapped() || f.nonLexical() || f.structural() || !f.annotations().isEmpty() ||
                !f.genericParameters().isEmpty() || !f.effects().isEmpty() || !scalar(f.returnType()))
                throw unsupported("non-scalar or effectful declaration");
            if(f.parameters().stream().anyMatch(a->!scalar(a.type()) || a.mutable() || a.structural() || a.consuming()))
                throw unsupported("parameter profile");
            String id=unit+"/fn/"+hex(f.name());
            if(calls.putIfAbsent(f.name(),new Callable(f,id))!=null)throw unsupported("overload family");
            nodes.add(new Node(id,"function",f.name(),id+"/checked-declaration"));
            nodes.add(new Node(id+"/return","return",f.name(),id+"/checked-return"));
            budget(nodes,edges);
        }
        if(calls.isEmpty())throw unsupported("no functions");
        for(Callable c:calls.values()) {
            var env=new HashMap<String,String>();
            var f=c.fn();String root=c.id();
            for(int i=0;i<f.parameters().size();i++){
                Ast.Param a=f.parameters().get(i);String id=root+"/param/"+i;
                if(env.putIfAbsent(a.name(),id)!=null)throw unsupported("duplicate parameter");
                nodes.add(new Node(id,"parameter",a.name(),id));
                budget(nodes,edges);
            }
            boolean returned=false;
            for(int i=0;i<f.body().size();i++){
                if(returned)throw unsupported("statement after return");
                String site=root+"/stmt/"+i;Ast.Stmt stmt=f.body().get(i);
                if(stmt instanceof Ast.BindingStmt b){
                    if(b.kind()==Ast.BindingKind.VAL || b.mutableReferent() || b.initializer()==null ||
                        (b.declaredType()!=null && !scalar(b.declaredType())))throw unsupported("binding profile");
                    String value=expression(b.initializer(),site+"/init",root,env,calls,nodes,edges,0);
                    nodes.add(new Node(site,"binding",b.name(),site));
                    edges.add(new Edge(site,value,"DERIVED_FROM","EXACT",site));
                    env.put(b.name(),site);
                } else if(stmt instanceof Ast.ReturnStmt ret && ret.value()!=null){
                    String value=expression(ret.value(),site+"/value",root,env,calls,nodes,edges,0);
                    edges.add(new Edge(root+"/return",value,"DERIVED_FROM","EXACT",site));
                    returned=true;
                } else throw unsupported("statement "+stmt.getClass().getSimpleName());
                budget(nodes,edges);
            }
            if(!returned)throw unsupported("missing return");
        }
        if(v1) return canonicalProjection(source,unitKey,calls,edges);
        StringWriter out=new StringWriter();
        try(var g=new JsonFactory().createGenerator(out)){
            g.writeStartObject();g.writeStringField("id",unit);
            g.writeStringField("fingerprint",hash("java-checked-scalar-v0\0"+source));
            g.writeArrayFieldStart("dependencies");g.writeEndArray();
            g.writeArrayFieldStart("nodes");
            for(Node n:nodes){g.writeStartObject();g.writeStringField("id",n.id());g.writeStringField("kind",n.kind());g.writeStringField("name",n.name());g.writeStringField("evidence",n.evidence());g.writeEndObject();}
            g.writeEndArray();g.writeArrayFieldStart("edges");
            for(Edge e:edges){g.writeStartObject();g.writeStringField("source",e.source());g.writeStringField("target",e.target());g.writeStringField("kind",e.kind());g.writeStringField("certainty",e.certainty());g.writeStringField("evidence",e.evidence());g.writeEndObject();}
            g.writeEndArray();g.writeEndObject();
        }
        return out.toString();
    }
    private static String canonicalProjection(String source,String unitKey,Map<String,Callable> calls,List<Edge> edges) throws IOException {
        if(unitKey.contains("::") || unitKey.chars().anyMatch(Character::isISOControl))
            throw unsupported("invalid canonical unit key");
        var out=new StringWriter();
        var keys=new HashMap<String,String>();
        for(var c:calls.values())keys.put(c.id(),c.fn().name()+"/"+c.fn().parameters().size());
        try(var g=new JsonFactory().createGenerator(out)){
            g.setRootValueSeparator(new com.fasterxml.jackson.core.io.SerializedString("\n"));
            g.writeStartObject();
            g.writeStringField("kind","unit");g.writeStringField("schema","atto-index-facts-v1");g.writeStringField("unit",unitKey);
            g.writeStringField("source_sha256",hash(source));g.writeStringField("compiler","atto-source.java");
            g.writeStringField("compiler_version","java-checked-scalar-projection-v1");
            g.writeStringField("outcome","accepted");g.writeStringField("precision","unknown");g.writeNumberField("lines",source.lines().count());
            g.writeNullField("compiler_git_sha");g.writeNullField("diagnostic");g.writeEndObject();
            for(var c:calls.values()){
                var f=c.fn();var id=keys.get(c.id());
                g.writeStartObject();g.writeStringField("kind","function");g.writeStringField("id",id);
                g.writeStringField("qname",f.name());g.writeNumberField("arity",f.parameters().size());
                g.writeStringField("owner","top");g.writeStringField("ret",f.returnType().name());g.writeBooleanField("suspends",false);
                unknownPosition(g);g.writeNumberField("end_line",0);g.writeStringField("coverage","partial");
                g.writeArrayFieldStart("gaps");g.writeString("source positions, full body facts, SSA and argument lineage not exported by this projection");g.writeEndArray();
                g.writeNullField("rejected");g.writeEndObject();
                for(int n=0;n<f.parameters().size();n++){
                    var p=f.parameters().get(n);
                    g.writeStartObject();g.writeStringField("kind","binding");g.writeStringField("id",id+"#"+p.name()+"@0");
                    g.writeStringField("fn",id);g.writeStringField("name",p.name());g.writeStringField("type",p.type().name());
                    g.writeBooleanField("mutable",false);g.writeStringField("role","param");g.writeNumberField("param_index",n);
                    unknownPosition(g);g.writeEndObject();
                }
                for(var e:edges){
                    if(!e.kind().equals("CALLS")||!e.source().equals(c.id()))continue;
                    g.writeStartObject();g.writeStringField("kind","call");g.writeStringField("fn",id);
                    g.writeStringField("callee",keys.get(e.target()));g.writeStringField("call_kind","call");g.writeStringField("certainty","MAY");
                    unknownPosition(g);g.writeNullField("guard");g.writeArrayFieldStart("args");g.writeEndArray();g.writeEndObject();
                }
            }
        }
        return out.toString()+"\n";
    }
    private static void unknownPosition(com.fasterxml.jackson.core.JsonGenerator g)throws IOException{
        g.writeNumberField("line",0);g.writeNumberField("col",0);
    }
    private static void budget(List<Node> nodes,List<Edge> edges){
        if(nodes.size()+edges.size()>MAX_FACTS)throw unsupported("fact budget");
    }
    private static String expression(Ast.Expr expr,String site,String root,Map<String,String> env,
        Map<String,Callable> calls,List<Node> nodes,List<Edge> edges,int depth){
        if(depth>64)throw unsupported("expression depth");
        budget(nodes,edges);
        if(expr instanceof Ast.NameExpr n){
            String binding=env.get(n.name());if(binding==null)throw unsupported("nonlocal name");
            nodes.add(new Node(site,"read",n.name(),site));
            edges.add(new Edge(site,binding,"READS","EXACT",site));
            edges.add(new Edge(site,binding,"DERIVED_FROM","EXACT",site));
        } else if(expr instanceof Ast.LiteralExpr l){
            if(!(l.value() instanceof Number || l.value() instanceof Boolean))throw unsupported("literal");
            nodes.add(new Node(site,"literal","literal",site));
        } else if(expr instanceof Ast.BinaryExpr b){
            nodes.add(new Node(site,"expression",b.operator(),site));
            String left=expression(b.left(),site+"/left",root,env,calls,nodes,edges,depth+1);
            String right=expression(b.right(),site+"/right",root,env,calls,nodes,edges,depth+1);
            // Syntactic data dependencies are conservative, including short circuit.
            edges.add(new Edge(site,left,"DERIVED_FROM","MAY",site));
            edges.add(new Edge(site,right,"DERIVED_FROM","MAY",site));
        } else if(expr instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr name &&
            call.origin()==Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent() && call.typeArguments().isEmpty()){
            Callable target=calls.get(name.name());
            if(env.containsKey(name.name()) || target==null || target.fn().parameters().size()!=call.arguments().size())
                throw unsupported("unresolved direct call");
            nodes.add(new Node(site,"call",name.name(),site));
            edges.add(new Edge(root,target.id(),"CALLS","MAY",site));
            edges.add(new Edge(site,target.id()+"/return","DERIVED_FROM","MAY",site));
            for(int i=0;i<call.arguments().size();i++){
                String arg=expression(call.arguments().get(i),site+"/arg/"+i,root,env,calls,nodes,edges,depth+1);
                edges.add(new Edge(site,arg,"DERIVED_FROM","MAY",site));
                edges.add(new Edge(target.id()+"/param/"+i,arg,"PASSED_AS","MAY",site));
            }
        } else throw unsupported("expression "+expr.getClass().getSimpleName());
        budget(nodes,edges);return site;
    }
}
