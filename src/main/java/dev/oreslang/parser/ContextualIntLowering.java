package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.Token.Type.*;

/** Closed integer contextual source lowering. Existing parser/type checker and
 * guest compiler own executable semantics; no resource capture or reflection. */
final class ContextualIntLowering {
    private static final String PREFIX = "atto_context_v1_";
    private static final int MAX_CONTEXT = 8, MAX_VARIANTS = 16, MAX_SLOTS = 64, MAX_EXPRESSION = 32768;
    private static final Set<Token.Type> ADMITTED = Set.of(DEFINE,CLASS,AS,PUB,STATIC,FNC,END,
        CONST,LET,RETURN,IDENT,INT,LPAREN,RPAREN,LBRACE,RBRACE,COMMA,DOT,SEMICOLON,
        DOUBLE_COLON,COLON,ARROW,EQUAL,LT,PLUS,MINUS,STAR,SLASH,EOF);
    private static final Set<String> RESERVED = Set.of("main","int","bool","void","new","make",
        "self","super","constructor","mtd","with","set","copy","move","take","borrow","share","rt",
        "stdio","process","Pointer","Result","Option","Integer","Symbol");
    static List<Token> lower(List<Token> tokens) {
        boolean present=false;
        for(int i=0;i+3<tokens.size();i++)
            if(tokens.get(i).type()==FNC && tokens.get(i+1).type()==IDENT &&
                tokens.get(i+2).type()==DOUBLE_COLON && tokens.get(i+3).type()==LPAREN) {present=true;break;}
        if(!present)return tokens;
        return new Reader(tokens).lower();
    }
    private static final class Reader {
        final List<Token> input;
        final StringBuilder out=new StringBuilder();
        final Map<String,List<String>> aliases=new LinkedHashMap<>();
        final Map<String,String> locals=new LinkedHashMap<>();
        int at,slots,depth;
        String owner,member;
        int contextCount,ordinaryCount;
        List<String> schema,ordinarySchema;
        String memberBody;
        int mainHeaderAt;
        final Map<List<Integer>,String> variants=new LinkedHashMap<>();
        final StringBuilder variantSource=new StringBuilder();
        Reader(List<Token> input) {
            this.input=input;
            if(input.size()>8192)throw deny("token budget");
            for(Token t:input) {
                if(!ADMITTED.contains(t.type())||t.lexeme().startsWith(PREFIX))
                    throw deny("unsupported or reserved contextual token");
            }
        }
        Token token(){return input.get(Math.min(at,input.size()-1));}
        IllegalArgumentException deny(String msg){return new IllegalArgumentException("E_CONTEXT_PROFILE: "+msg+" at "+token().line()+":"+token().column());}
        boolean eat(Token.Type t){if(token().type()!=t)return false;if(t!=EOF)at++;return true;}
        void need(Token.Type t){if(!eat(t))throw deny("expected "+t);}
        void word(String s){if(token().type()!=IDENT||!token().lexeme().equals(s))throw deny("expected "+s);at++;}
        String name(){
            String s=token().lexeme();
            if(token().type()!=IDENT||!s.matches("[A-Za-z_][A-Za-z_0-9]{0,127}")||RESERVED.contains(s))
                throw deny("invalid contextual name");
            at++;return s;
        }
        List<String> params(){
            need(LPAREN);List<String> result=new ArrayList<>();
            if(!eat(RPAREN)){
                do{word("int");result.add(name());if(result.size()>MAX_CONTEXT)throw deny("parameter limit");}while(eat(COMMA));
                need(RPAREN);
            }
            return result;
        }
        String plain(boolean calls) {
            if(++depth>64)throw deny("expression depth");
            try{
                StringBuilder expr=new StringBuilder(term(calls));
                while(token().type()==PLUS||token().type()==MINUS){
                    String op=token().lexeme();at++;expr.append(" ").append(op).append(" ").append(term(calls));
                    if(expr.length()>MAX_EXPRESSION)throw deny("expression budget");
                }
                if(expr.length()>MAX_EXPRESSION)throw deny("expression budget");
                return expr.toString();
            }finally{depth--;}
        }
        String term(boolean calls){
            StringBuilder s=new StringBuilder(atom(calls));
            while(token().type()==STAR||token().type()==SLASH){
                String op=token().lexeme();at++;s.append(" ").append(op).append(" ").append(atom(calls));
                if(s.length()>MAX_EXPRESSION)throw deny("expression budget");
            }
            return s.toString();
        }
        String atom(boolean calls){
            if(++depth>64)throw deny("expression depth");
            try{
                if(eat(MINUS))return "- "+atom(calls);
                if(eat(LPAREN)){String s=plain(calls);need(RPAREN);return "( "+s+" )";}
                if(token().type()==INT){String s=token().lexeme();if(!s.matches("[0-9]{1,64}"))throw deny("integer literal");at++;return s;}
                if(token().type()!=IDENT)throw deny("integer operand required");
                String n=token().lexeme();at++;
                if(calls&&(n.equals(owner)||aliases.containsKey(n))){
                    List<String> args=new ArrayList<>();
                    String target=PREFIX+"member";
                    if(n.equals(owner)){
                        need(DOUBLE_COLON);
                        boolean named=at+2<input.size()&&token().type()==LPAREN&&
                            input.get(at+1).type()==IDENT&&input.get(at+2).type()==EQUAL;
                        if(named){
                            need(LPAREN);List<Integer> order=new ArrayList<>();
                            for(int k=0;k<contextCount;k++){
                                if(k>0)need(COMMA);
                                String key=name();need(EQUAL);int j=schema.indexOf(key);
                                if(j<0||order.contains(j))throw deny("unknown or duplicate named context");
                                order.add(j);args.add(plain(false));
                            }
                            need(RPAREN);target=variant(order);
                        }else args.addAll(args(contextCount));
                    }else args.addAll(aliases.get(n));
                    need(DOT);if(!name().equals(member))throw deny("unknown contextual member");
                    args.addAll(args(ordinaryCount));
                    return target+"("+String.join(", ",args)+")";
                }
                if(!locals.containsKey(n))throw deny("unresolved scalar operand");
                return locals.get(n);
            }finally{depth--;}
        }
        List<String> args(int count){
            need(LPAREN);List<String> result=new ArrayList<>();
            if(!eat(RPAREN)){
                do{result.add(plain(false));if(result.size()>count)throw deny("argument arity");}while(eat(COMMA));
                need(RPAREN);
            }
            if(result.size()!=count)throw deny("argument arity");
            return result;
        }
        String variant(List<Integer> order){
            var key=List.copyOf(order);String old=variants.get(key);
            if(old!=null)return old;
            if(variants.size()>=MAX_VARIANTS)throw deny("named invocation specialization budget");
            String target=PREFIX+"order_"+variants.size();
            var parameters=new ArrayList<String>();
            for(int j:order)parameters.add("int "+schema.get(j));
            for(String ordinary:ordinarySchema)parameters.add("int "+ordinary);
            variantSource.append("fnc ").append(target).append("(").append(String.join(", ",parameters))
                .append("):int { return ").append(memberBody).append("; }\n");
            if(variantSource.length()>65536)throw deny("named specialization budget");
            variants.put(key,target);return target;
        }
        String nextSlot(){
            if(slots>=MAX_SLOTS)throw deny("immutable scalar slot budget");
            return PREFIX+"slot_"+slots++;
        }
        List<String> captureSlots(){
                if(contextCount>MAX_SLOTS-slots)throw deny("immutable scalar slot budget");
                word(owner);need(DOUBLE_COLON);need(LPAREN);
                boolean named=token().type()==IDENT&&at+1<input.size()&&input.get(at+1).type()==EQUAL;
                List<String> captured=new ArrayList<>(Collections.nCopies(contextCount,null));
                for(int k=0;k<contextCount;k++){
                    if(k>0)need(COMMA);
                    int index=k;
                    if(named){
                        String key=name();need(EQUAL);index=schema.indexOf(key);
                        if(index<0||captured.get(index)!=null)throw deny("unknown or duplicate named context");
                    }
                    String v=plain(false);
                    String slot=nextSlot();
                    out.append("val int ").append(slot).append(" = ").append(v).append(";\n");
                    captured.set(index,slot);
                }
                need(RPAREN);
                return captured;
        }
        List<Token> lower(){
            need(DEFINE);need(CLASS);owner=name();need(AS);need(PUB);need(STATIC);need(FNC);
            member=name();need(DOUBLE_COLON);
            List<String> captures=params(),ordinary=params();
            schema=List.copyOf(captures);ordinarySchema=List.copyOf(ordinary);contextCount=captures.size();ordinaryCount=ordinary.size();
            List<String> all=new ArrayList<>(captures);all.addAll(ordinary);
            if(member.equals(owner)||contextCount<1||contextCount>MAX_CONTEXT||all.size()>16||new HashSet<>(all).size()!=all.size()||all.contains(owner))
                throw deny("invalid context schema");
            for(String parameter:all)locals.put(parameter,parameter);
            if(!eat(ARROW))need(COLON);word("int");need(LBRACE);need(RETURN);
            String body=plain(false);memberBody=body;need(SEMICOLON);need(RBRACE);need(END);
            out.append("fnc ").append(PREFIX).append("member(");
            for(int i=0;i<all.size();i++){if(i>0)out.append(", ");out.append("int ").append(all.get(i));}
            out.append("):int { return ").append(body).append("; }\n");
            locals.clear();
            need(FNC);word("main");need(LPAREN);need(RPAREN);need(ARROW);word("int");need(LBRACE);
            mainHeaderAt=out.length();out.append("pub fnc main():int {\n");
            while(token().type()==CONST||token().type()==LET||
                  (token().type()==IDENT&&token().lexeme().equals("set"))){
                if(token().type()!=CONST){
                    boolean declaration=eat(LET);
                    if(!declaration)word("set");
                    String n=name();
                    if(n.equals(owner)||aliases.containsKey(n)||(!declaration&&!locals.containsKey(n)))
                        throw deny("set requires existing scalar let; contextual aliases immutable");
                    if(declaration||!eat(LT))need(EQUAL);
                    else if(token().type()!=MINUS||token().column()!=input.get(at-1).column()+1
                            ||token().line()!=input.get(at-1).line())throw deny("expected <-");
                    else at++;
                    String value=plain(false);need(SEMICOLON);
                    String slot=nextSlot();
                    out.append("val int ").append(slot).append(" = ").append(value).append(";\n");
                    locals.put(n,slot);
                    if(out.length()>65536)throw deny("lowering budget");
                    continue;
                }
                need(CONST);
                String n=name();
                if(n.equals(owner)||aliases.containsKey(n)||locals.containsKey(n)||aliases.size()>=64)throw deny("duplicate or excessive alias");
                need(EQUAL);
                if(token().type()==IDENT&&aliases.containsKey(token().lexeme())){
                    aliases.put(n,aliases.get(token().lexeme()));at++;need(SEMICOLON);continue;
                }
                List<String> captured=captureSlots();need(SEMICOLON);
                aliases.put(n,List.copyOf(captured));
                if(out.length()>65536)throw deny("lowering budget");
            }
            need(RETURN);
            out.append("return ").append(plain(true)).append("; }");
            need(SEMICOLON);need(RBRACE);need(EOF);
            if(at!=input.size()-1||out.length()>65536)throw deny("trailing input or output budget");
            if(out.length()+variantSource.length()>65536)throw deny("lowering budget");
            out.insert(mainHeaderAt,variantSource);
            return new Lexer(out.toString()).scan();
        }
    }
}
