package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

// Narrow checked-AST projection into the existing canonical CFG protocol.
// No guest codegen, execution, or source-to-native equivalence claim.
public final class AttoIndexCfgV1 {
    private AttoIndexCfgV1() {}
    private static IllegalArgumentException bad(String s) {
        return new IllegalArgumentException("E_INDEX_CFG: " + s);
    }
    private static boolean name(String s) {
        return s != null && s.length() <= 128 && s.matches("[A-Za-z_][A-Za-z0-9_]*");
    }
    private static String type(Ast.TypeRef t) {
        if (t == null || !t.arguments().isEmpty() || t.inferArguments() ||
            !(t.name().equals("int") || t.name().equals("bool"))) throw bad("unsupported type");
        return t.name();
    }
    private static String q(String s) { return "\"" + s.replace("\\","\\\\").replace("\"","\\\"") + "\""; }
    private static String arr(Collection<String> xs) { return "[" + String.join(",",xs) + "]"; }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private record Value(int id,String type) {}
    private static final class Budget {
        int defs, uses, blocks;
        void add(int d,int u,int b) {
            if (d>4096-defs || u>16384-uses || b>128-blocks) throw bad("document budget");
            defs+=d; uses+=u; blocks+=b;
        }
    }
    private static final class Block {
        final String id;
        final List<String> params=new ArrayList<>(),ops=new ArrayList<>();
        String term;
        Block(String id) { this.id=id; }
        String json() {
            if(term==null) throw bad("unterminated block");
            return "{\"id\":"+q(id)+",\"params\":"+arr(params)+",\"ops\":"+arr(ops)+",\"term\":"+term+"}";
        }
    }
    private static final class Builder {
        final Map<String,Ast.FunctionDecl> signatures;
        final Map<String,Value> scope=new HashMap<>();
        final List<Block> blocks=new ArrayList<>();
        final Budget budget;
        Block current;
        int next;
        Builder(Map<String,Ast.FunctionDecl> signatures,Budget budget) {
            this.signatures=signatures; this.budget=budget; current=block();
        }
        Block block() {
            budget.add(0,0,1);
            Block b=new Block(blocks.isEmpty()?"entry":"b"+blocks.size());
            blocks.add(b); return b;
        }
        Value fresh(String t,int uses) { budget.add(1,uses,0); return new Value(next++,t); }
        Value op(String t,String opcode,String extra,int uses) {
            Value v=fresh(t,uses);
            current.ops.add("{\"id\":"+v.id()+",\"type\":"+q(t)+",\"op\":"+q(opcode)+extra+"}");
            return v;
        }
        void terminate(Block b,String term) {
            if(b.term!=null) throw bad("duplicate terminator");
            b.term=term;
        }
        static String edge(Block b,List<Value> args) {
            return "{\"target\":"+q(b.id)+",\"args\":"+arr(args.stream().map(v->Integer.toString(v.id())).toList())+"}";
        }
        // Admit only the closed, flat scalar loop lane. Calls, effects,
        // captures, early exits and nested control flow remain unsupported.
        void loopExpression(Ast.Expr e,int depth) {
            if(depth>128) throw bad("loop expression depth");
            e=Ast.arrowSource(e);
            if(e instanceof Ast.LiteralExpr || e instanceof Ast.NameExpr) return;
            if(e instanceof Ast.BinaryExpr x) {
                if(!Set.of("+","-","*","eq","neq","<","<=",">",">=").contains(x.valueOperator()))
                    throw bad("loop binary operator");
                loopExpression(x.left(),depth+1);loopExpression(x.right(),depth+1);return;
            }
            if(e instanceof Ast.UnaryExpr x && x.operator().equals("-")) {
                loopExpression(x.operand(),depth+1);return;
            }
            if(e instanceof Ast.CallExpr x && divTrunc(x)) {
                for(Ast.Expr argument:x.arguments()) loopExpression(argument,depth+1);
                return;
            }
            throw bad("unsupported loop expression");
        }
        Value loopValue(Ast.Expr e) {
            loopExpression(e,0);return lower(e,0);
        }
        Value loopInt(Ast.Expr e) {
            Value v=loopValue(e);
            if(!v.type().equals("int")) throw bad("loop integer value");
            return v;
        }
        Value flatLoop(Ast.FunctionDecl f) {
            List<Ast.Stmt> body=f.body();
            if(body.size()<3 || body.size()>18 || !f.parameters().isEmpty() ||
                !f.name().equals("main") || !type(f.returnType()).equals("int"))
                throw bad("loop callable profile");
            List<String> carried=new ArrayList<>();
            for(int i=0;i<body.size()-2;i++) {
                if(!(body.get(i) instanceof Ast.BindingStmt d) || d.kind()!=Ast.BindingKind.LET ||
                    !name(d.name()) || scope.containsKey(d.name()) || !type(d.declaredType()).equals("int"))
                    throw bad("loop state declaration");
                Value init=loopInt(d.initializer());
                carried.add(d.name());scope.put(d.name(),init);
            }
            if(!(body.get(body.size()-2) instanceof Ast.ForStmt loop) || loop.initializer()!=null ||
                loop.update()!=null || loop.condition()==null || loop.body().isEmpty() ||
                loop.body().size()>128 || !(body.getLast() instanceof Ast.ReturnStmt ret))
                throw bad("flat while profile");
            List<Value> initial=carried.stream().map(scope::get).toList();
            Block entry=current,header=block(),turn=block(),exit=block();
            budget.add(0,initial.size(),0);
            terminate(entry,"{\"op\":\"jump\",\"edge\":"+edge(header,initial)+"}");
            Map<String,Value> headerScope=new LinkedHashMap<>();
            for(String key:carried) {
                Value v=fresh("int",0);
                header.params.add("{\"id\":"+v.id()+",\"type\":\"int\"}");
                headerScope.put(key,v);
            }
            scope.clear();scope.putAll(headerScope);current=header;
            Value condition=loopValue(loop.condition());
            if(!condition.type().equals("bool")) throw bad("loop condition type");
            budget.add(0,1,0);
            terminate(header,"{\"op\":\"branch\",\"condition\":"+condition.id()+",\"yes\":"+edge(turn,List.of())+",\"no\":"+edge(exit,List.of())+"}");
            current=turn;
            for(Ast.Stmt st:loop.body()) {
                if(st instanceof Ast.BindingStmt d) {
                    if((d.kind()!=Ast.BindingKind.CONST && d.kind()!=Ast.BindingKind.VAL) ||
                        !name(d.name()) || scope.containsKey(d.name()) || !type(d.declaredType()).equals("int"))
                        throw bad("loop temporary binding");
                    Value init=loopInt(d.initializer());
                    scope.put(d.name(),init);
                } else if(st instanceof Ast.ExprStmt s && s.expression() instanceof Ast.AssignExpr a &&
                    a.target() instanceof Ast.NameExpr n && headerScope.containsKey(n.name())) {
                    Value value=loopInt(a.value());scope.put(n.name(),value);
                } else throw bad("unsupported loop statement");
            }
            List<Value> outgoing=carried.stream().map(scope::get).toList();
            budget.add(0,outgoing.size(),0);
            terminate(turn,"{\"op\":\"jump\",\"edge\":"+edge(header,outgoing)+"}");
            // The false edge uses header values, never body-local definitions.
            current=exit;scope.clear();scope.putAll(headerScope);
            return loopInt(ret.value());
        }
        /** The one library call with its own opcode. int / int is a double, which this lane has not. */
        boolean divTrunc(Ast.CallExpr c) {
            return c.origin()==Ast.CallOrigin.DIRECT && !c.typeArgumentsPresent() && c.arguments().size()==2
                && c.arguments().stream().noneMatch(a->a instanceof Ast.SpreadExpr || a instanceof Ast.NamedArgExpr)
                && c.callee() instanceof Ast.MemberExpr m && m.member().equals("div_trunc")
                && m.receiver() instanceof Ast.NameExpr n && n.name().equals("Integer") && !scope.containsKey("Integer");
        }
        Value intOp(String result,String opcode,Ast.Expr l,Ast.Expr r,int depth) {
            Value left=lower(l,depth+1);
            Value right=lower(r,depth+1);
            if(!left.type().equals("int") || !right.type().equals("int"))
                throw bad("unsupported arithmetic type");
            return op(result,opcode,",\"left\":"+left.id()+",\"right\":"+right.id(),2);
        }
        Value lower(Ast.Expr e,int depth) {
            if(depth>128) throw bad("expression depth");
            e=Ast.arrowSource(e);
            if(e instanceof Ast.LiteralExpr l) {
                if(l.value() instanceof Long n) return op("int","ConstantI64",",\"integer\":"+q(n.toString()),0);
                if(l.value() instanceof Boolean b) return op("bool","ConstantBool",",\"boolean\":"+b,0);
                throw bad("unsupported literal");
            }
            if(e instanceof Ast.NameExpr n) {
                Value v=scope.get(n.name());
                if(v==null) throw bad("nonlocal read");
                return v;
            }
            if(e instanceof Ast.CallExpr c && divTrunc(c))
                return intOp("int","CheckedDivide",c.arguments().get(0),c.arguments().get(1),depth);
            if(e instanceof Ast.CallExpr c) {
                if(c.origin()!=Ast.CallOrigin.DIRECT || c.typeArgumentsPresent() ||
                    !(c.callee() instanceof Ast.NameExpr n) || scope.containsKey(n.name()))
                    throw bad("unsupported call");
                Ast.FunctionDecl f=signatures.get(n.name());
                if(f==null || f.parameters().size()!=c.arguments().size()) throw bad("unresolved call");
                List<String> args=new ArrayList<>();
                for(int i=0;i<c.arguments().size();i++) {
                    Value v=lower(c.arguments().get(i),depth+1);
                    if(!v.type().equals(type(f.parameters().get(i).type()))) throw bad("argument type");
                    args.add(Integer.toString(v.id()));
                }
                return op(type(f.returnType()),"Call",",\"target\":"+q(n.name())+",\"args\":"+arr(args),args.size());
            }
            if(e instanceof Ast.ConditionalExpr c) {
                Value cond=lower(c.condition(),depth+1);
                if(!cond.type().equals("bool")) throw bad("condition type");
                Block from=current, yes=block(), no=block();
                budget.add(0,1,0);
                terminate(from,"{\"op\":\"branch\",\"condition\":"+cond.id()+",\"yes\":"+edge(yes,List.of())+",\"no\":"+edge(no,List.of())+"}");
                current=yes; Value a=lower(c.whenTrue(),depth+1); Block y=current;
                current=no; Value b=lower(c.whenFalse(),depth+1); Block n=current;
                if(!a.type().equals(b.type())) throw bad("join type");
                Block join=block();
                budget.add(0,2,0);
                terminate(y,"{\"op\":\"jump\",\"edge\":"+edge(join,List.of(a))+"}");
                terminate(n,"{\"op\":\"jump\",\"edge\":"+edge(join,List.of(b))+"}");
                Value v=fresh(a.type(),0);
                join.params.add("{\"id\":"+v.id()+",\"type\":"+q(v.type())+"}");
                current=join; return v;
            }
            if(e instanceof Ast.BinaryExpr b) {
                String opcode=switch(b.valueOperator()) {
                    case "+" -> "CheckedAdd";
                    case "-" -> "CheckedSubtract";
                    case "*" -> "CheckedMultiply";
                    case "eq" -> "EqualI64";
                    case "neq" -> "NotEqualI64";
                    case "<" -> "LessThanI64";
                    case "<=" -> "LessThanOrEqualI64";
                    case ">" -> "GreaterThanI64";
                    case ">=" -> "GreaterThanOrEqualI64";
                    default -> throw bad("unsupported binary operator");
                };
                return intOp(opcode.startsWith("Checked")?"int":"bool",opcode,b.left(),b.right(),depth);
            }
            if(e instanceof Ast.UnaryExpr u && u.operator().equals("-")) {
                Value zero=op("int","ConstantI64",",\"integer\":\"0\"",0);
                Value operand=lower(u.operand(),depth+1);
                if(!operand.type().equals("int")) throw bad("unsupported negation type");
                return op("int","CheckedSubtract",",\"left\":"+zero.id()+",\"right\":"+operand.id(),2);
            }
            throw bad("unsupported expression");
        }
    }
    public static String emit(String source,String unit) {
        if (!AttoIndexCfgReceiptBudget.fits(unit)) throw bad("output budget");
        if(!AttoIndexFactsV1.exactUtf8Text(source) || source.length()>1048576 ||
            source.startsWith("\uFEFF") || source.indexOf('\0')>=0 ||
            !AttoIndexFactsV1.validUnitPath(unit))
            throw bad("source or unit identity");
        byte[] bytes=source.getBytes(StandardCharsets.UTF_8);
        if(bytes.length>1048576) throw bad("source byte budget");
        if(!dev.oreslang.runtime.AttoCheckedI64Profile.select(source,"index-input.atto"))
            throw bad("checked integer profile required");
        Ast.Program p=OresCompiler.parseAndTypeCheckStrictAtto(source);
        if((p.namespace()!=null && !p.namespace().isEmpty()) || !p.imports().isEmpty() ||
            !p.exports().isEmpty() || p.modules().size()!=1) throw bad("root profile");
        Ast.ModuleDecl m=p.modules().getFirst();
        if(!m.name().equals(Parser.ROOT_MODULE) || !m.annotations().isEmpty() || !m.contracts().isEmpty() ||
            m.declarations().isEmpty() || m.declarations().size()>65) throw bad("module profile");
        Map<String,Ast.FunctionDecl> sig=new LinkedHashMap<>();
        for(Ast.Decl d:m.declarations()) {
            if(!(d instanceof Ast.FunctionDecl f) || f.kind()!=Ast.CallableKind.FNC ||
                f.actorKind()!=Ast.ActorKind.NONE || f.async() || f.suspends() || f.generator() ||
                f.structural() || f.nonLexical() || f.trapped() || !f.genericParameters().isEmpty() ||
                !f.genericSpecs().isEmpty() || !f.effects().isEmpty() || !f.annotations().isEmpty() ||
                !name(f.name()) || f.parameters().size()>16 || sig.putIfAbsent(f.name(),f)!=null ||
                f.body().isEmpty() || (!(f.body().size()==1 && f.body().getFirst() instanceof Ast.ReturnStmt) &&
                    !(m.declarations().size()==1 && f.name().equals("main") && f.body().size()>=3 &&
                      f.body().get(f.body().size()-2) instanceof Ast.ForStmt)))
                throw bad("callable profile");
            type(f.returnType());
            Set<String> names=new HashSet<>();
            for(Ast.Param a:f.parameters()) {
                if(!name(a.name()) || !names.add(a.name()) || a.mutable() || a.consuming() || a.structural())
                    throw bad("parameter profile");
                type(a.type());
            }
        }
        Ast.FunctionDecl main=sig.get("main");
        if(main==null || !main.parameters().isEmpty() || !type(main.returnType()).equals("int"))
            throw bad("main signature");
        Budget budget=new Budget();
        List<String> functions=new ArrayList<>();
        for(Ast.FunctionDecl f:sig.values()) {
            Builder b=new Builder(sig,budget);
            List<String> params=new ArrayList<>();
            for(int i=0;i<f.parameters().size();i++) {
                Ast.Param a=f.parameters().get(i);
                String t=type(a.type()); params.add(q(t));
                b.scope.put(a.name(),b.op(t,"Argument",",\"integer\":"+q(Integer.toString(i)),0));
            }
            Value v=f.body().size()==1 ? b.lower(((Ast.ReturnStmt)f.body().getFirst()).value(),0) : b.flatLoop(f);
            if(!v.type().equals(type(f.returnType()))) throw bad("return type");
            budget.add(0,1,0);
            b.terminate(b.current,"{\"op\":\"return\",\"value\":"+v.id()+"}");
            functions.add("{\"name\":"+q(f.name())+",\"ret\":"+q(v.type())+
                ",\"entry\":\"entry\",\"params\":"+arr(params)+",\"blocks\":"+arr(b.blocks.stream().map(Block::json).toList())+"}");
        }
        String out="{\"schema\":\"atto-index-scalar-cfg-v1\",\"producer\":\"atto-source.java\",\"unit\":"+q(unit)+
            ",\"source_sha256\":"+q(digest(bytes))+",\"scope\":\"normal-flow-scalar-ssa\",\"functions\":"+arr(functions)+"}";
        if(out.getBytes(StandardCharsets.UTF_8).length>AttoIndexCfgReceiptBudget.LIMIT) throw bad("output budget");
        return out;
    }
}
