package dev.oreslang.compiler;

import dev.oreslang.binding.MetadataPlanV1;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import dev.oreslang.runtime.AttoCheckedI64Profile;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;
import static dev.oreslang.parser.Token.Type.*;

/**
 * Explicit experimental closed integer binding profile. Parse the full token
 * stream, resolve all names to bounded slots, and render only compiler-owned
 * identifiers, numeric literals and admitted arithmetic/call nodes. The result
 * must reenter the normal checked Atto parser/type/ownership pipeline.
 * No runtime captures, methods, variadics, actor/effect or default CLI changes.
 */
public final class ClosedMetadataScalarV1 {
    private static final int CAP=MetadataPlanV1.CAP;
    private static final String PREFIX="__atto_metadata_wrapper_v1_";
    private static final Set<String> RESERVED=Set.of("bind","main","int","bool","string","this","self",
            "task","pure","copy","take","borrow","share","ref","deref","unref","drop","move","pin","freeze",
            "weak","sync","susp","Some","None","Ok","Err");
    private static IllegalArgumentException deny(){return new IllegalArgumentException("E_METADATA_CLOSED");}
    private enum Mode {BODY,ENTRY,ARGUMENT}
    private enum Kind {INT,PARAM,META,NEG,ADD,SUB,MUL,CALL}
    private record Node(Kind kind,long value,List<Node> children,int depth) {}
    private record Field(String name,Long defaultValue) {}
    private record Item(String name,long value) {}
    private record Site(long[] context) {}
    private final List<Token> tokens;
    private final List<Field> fields=new ArrayList<>();
    private final List<String> params=new ArrayList<>();
    private final List<Site> sites=new ArrayList<>();
    private final Map<String,Integer> aliases=new HashMap<>();
    private final BitSet used=new BitSet();
    private String target;
    private int pos,nodes,calls;
    private ClosedMetadataScalarV1(String source){
        if(source==null||source.length()>4096||source.getBytes(StandardCharsets.UTF_8).length>4096)throw deny();
        AttoCheckedI64Profile.select(source);
        // Any source the lexer refuses is outside this closed profile too.
        List<Token> scanned;
        try{scanned=new Lexer(source).scan();}catch(IllegalArgumentException malformed){throw deny();}
        tokens=scanned;
        if(tokens.size()>4096)throw deny();
    }
    private Token token(){return tokens.get(Math.min(pos,tokens.size()-1));}
    private boolean at(Token.Type type,String spelling){return token().type()==type&&token().lexeme().equals(spelling);}
    private boolean take(Token.Type type,String spelling){if(!at(type,spelling))return false;pos++;return true;}
    private void need(Token.Type type,String spelling){if(!take(type,spelling))throw deny();}
    private String name(){
        String n=token().lexeme();
        if(token().type()!=IDENT||!n.matches("[A-Za-z_][A-Za-z_0-9]{0,127}")||RESERVED.contains(n)||n.startsWith(PREFIX))throw deny();
        pos++;return n;
    }
    private long number(boolean negative){
        if(token().type()!=INT)throw deny();
        String text=token().lexeme();pos++;
        if(!text.matches("[0-9]+(?:_[0-9]+)*"))throw deny();
        try{return Long.parseLong((negative?"-":"")+text.replace("_",""));}
        catch(NumberFormatException ex){throw deny();}
    }
    private long literal(){return number(take(MINUS,"-"));}
    private <T> List<T> list(Supplier<T> next){
        List<T> out=new ArrayList<>();
        if(take(RPAREN,")"))return out;
        do{if(out.size()==CAP)throw deny();out.add(next.get());}while(take(COMMA,","));
        need(RPAREN,")");return out;
    }
    private Node node(Kind k,long v,List<Node> children){
        if(++nodes>2048)throw deny();
        int depth=1;
        for(Node n:children)depth=Math.max(depth,n.depth()+1);
        if(depth>32)throw deny();
        return new Node(k,v,List.copyOf(children),depth);
    }
    private Node leaf(Kind k,long v){return node(k,v,List.of());}
    private List<Item> binding(){
        need(DOUBLE_COLON,"::");take(IDENT,"bind");need(LPAREN,"(");
        return list(()->{String n=name();need(EQUAL,"=");return new Item(n,literal());});
    }
    private int site(List<Item> items){
        if(sites.size()==8)throw deny();
        var schema=fields.stream().map(f->new MetadataPlanV1.Slot(f.name(),MetadataPlanV1.Type.I64,f.defaultValue()!=null)).toArray(MetadataPlanV1.Slot[]::new);
        var supplied=items.stream().map(i->new MetadataPlanV1.Item(i.name(),MetadataPlanV1.Type.I64)).toArray(MetadataPlanV1.Item[]::new);
        var plan=MetadataPlanV1.build(schema,supplied,params.toArray(String[]::new));
        if(plan.status!=MetadataPlanV1.Status.OK)throw deny();
        long[] context=new long[fields.size()];
        for(int j=0;j<items.size();j++)context[plan.slotAt(j)]=items.get(j).value();
        for(int j=0;j<fields.size();j++)if((plan.defaults&(1<<j))!=0)context[j]=fields.get(j).defaultValue();
        sites.add(new Site(context));return sites.size()-1;
    }
    private Node expr(Mode mode,int depth,int minPrec){
        if(depth>=32)throw deny();
        Node left;
        if(take(MINUS,"-")){
            left=token().type()==INT?leaf(Kind.INT,number(true)):node(Kind.NEG,0,List.of(expr(mode,depth+1,3)));
        }else if(token().type()==INT)left=leaf(Kind.INT,number(false));
        else if(take(LPAREN,"(")){left=expr(mode,depth+1,0);need(RPAREN,")");}
        else if(mode==Mode.BODY){
            String n=name();int p=params.indexOf(n),m=-1;
            for(int j=0;j<fields.size();j++)if(fields.get(j).name().equals(n))m=j;
            if(p>=0)left=leaf(Kind.PARAM,p);else if(m>=0)left=leaf(Kind.META,m);else throw deny();
        }else if(mode==Mode.ENTRY){
            String n=name();Integer j=n.equals(target)?Integer.valueOf(site(at(DOUBLE_COLON,"::")?binding():List.of())):aliases.get(n);
            if(j==null||++calls>32)throw deny();
            need(LPAREN,"(");List<Node> args=list(()->expr(Mode.ARGUMENT,depth+1,0));
            if(args.size()!=params.size())throw deny();
            used.set(j);left=node(Kind.CALL,j,args);
        }else throw deny();
        while(true){
            Kind op;int p;
            if(at(STAR,"*")){op=Kind.MUL;p=2;}
            else if(at(PLUS,"+")){op=Kind.ADD;p=1;}
            else if(at(MINUS,"-")){op=Kind.SUB;p=1;}
            else break;
            if(p<minPrec)break;
            pos++;left=node(op,0,List.of(left,expr(mode,depth+1,p+1)));
        }
        return left;
    }
    private static String numeric(long n){return n==Long.MIN_VALUE?"(-9223372036854775807 - 1)":Long.toString(n);}
    private String emit(Node n,long[] context){
        int i=(int)n.value();
        return switch(n.kind()){
            case INT -> numeric(n.value());
            case PARAM -> "p"+i;
            case META -> numeric(context[i]);
            case NEG -> "(-("+emit(n.children().get(0),context)+"))";
            case ADD,SUB,MUL -> "("+emit(n.children().get(0),context)
                    +switch(n.kind()){case ADD->" + ";case SUB->" - ";default->" * ";}
                    +emit(n.children().get(1),context)+")";
            case CALL -> PREFIX+i+"("+String.join(",",n.children().stream().map(a->emit(a,context)).toList())+")";
        };
    }
    private String lower(){
        need(AT,"@");need(IDENT,"bind");need(LPAREN,"(");
        fields.addAll(list(()->{need(IDENT,"int");String n=name();Long d=null;
            if(take(FALLIBLE_BIND,"?="))d=literal();else if(take(QUESTION,"?")){need(EQUAL,"=");d=literal();}
            return new Field(n,d);}));
        if(fields.isEmpty()||fields.stream().map(Field::name).distinct().count()!=fields.size())throw deny();
        need(FNC,"fnc");target=name();need(LPAREN,"(");
        params.addAll(list(()->{need(IDENT,"int");return name();}));
        if(new HashSet<>(params).size()!=params.size()||fields.stream().anyMatch(f->params.contains(f.name())))throw deny();
        need(ARROW,"->");need(IDENT,"int");need(LBRACE,"{");need(RETURN,"return");
        Node body=expr(Mode.BODY,0,0);need(SEMICOLON,";");need(RBRACE,"}");
        need(FNC,"fnc");need(IDENT,"main");need(LPAREN,"(");need(RPAREN,")");need(ARROW,"->");need(IDENT,"int");need(LBRACE,"{");
        while(take(CONST,"const")){
            String n=name();if(n.equals(target)||aliases.containsKey(n)||params.contains(n)||fields.stream().anyMatch(f->f.name().equals(n)))throw deny();
            need(EQUAL,"=");need(IDENT,target);int j=site(binding());need(SEMICOLON,";");aliases.put(n,j);
        }
        need(RETURN,"return");Node entry=expr(Mode.ENTRY,0,0);need(SEMICOLON,";");need(RBRACE,"}");
        if(token().type()!=EOF||sites.isEmpty()||used.cardinality()!=sites.size())throw deny();
        StringBuilder out=new StringBuilder("// oreslang:checked-i64-v1\n");
        List<String> signature=new ArrayList<>();
        for(int i=0;i<params.size();i++)signature.add("int p"+i);
        for(int j=0;j<sites.size();j++)out.append("fnc ").append(PREFIX).append(j).append("(")
                .append(String.join(",",signature)).append("): int { return ").append(emit(body,sites.get(j).context())).append("; }\n");
        out.append("pub fnc main(): int { return ").append(emit(entry,new long[0])).append("; }\n");
        if(out.length()>65536)throw deny();
        return out.toString();
    }
    /** Internal lowered ordinary Atto source, not a new general parser entry. */
    public static String lowerToCheckedSource(String source){return new ClosedMetadataScalarV1(source).lower();}
    /** Explicit entry through existing production type and ownership checking. */
    public static dev.oreslang.ast.Ast.Program check(String source){
        return OresCompiler.parseAndTypeCheckNumericProfile(lowerToCheckedSource(source),true);
    }
}
