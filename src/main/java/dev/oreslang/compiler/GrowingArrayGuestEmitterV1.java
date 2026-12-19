package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Explicit closed source-to-Java emitter; not the ordinary Truffle frontend.
 * Each admitted source operation becomes executable straight-line guest code.
 * No source text, evaluator, or operation table survives into the artifact.
 */
public final class GrowingArrayGuestEmitterV1 {
    private static final Pattern TOK=Pattern.compile("[A-Za-z][A-Za-z_0-9]*|[0-9]+|[-{}():;,.=<>]");
    private static final Set<String> NAMES=Set.of("selector","index","slots","pair","v","chosen");
    private static IllegalArgumentException deny(){return new IllegalArgumentException("E_GROWING_ARRAY_PROFILE");}
    private final List<String> tokens=new ArrayList<>();
    private int at;
    private GrowingArrayGuestEmitterV1(String source){
        if(source==null||source.length()>65536)throw deny();
        for(int i=0;i<source.length();){
            char c=source.charAt(i);
            if(c==' '||c=='\t'||c=='\n'||c=='\r'){i++;continue;}
            var m=TOK.matcher(source).region(i,source.length());
            if(!m.lookingAt()||tokens.size()>=1024)throw deny();
            tokens.add(m.group());i=m.end();
        }
    }
    private boolean eat(String s){if(at>=tokens.size()||!tokens.get(at).equals(s))return false;at++;return true;}
    private void need(String s){if(!eat(s))throw deny();}
    private String pop(){if(at>=tokens.size())throw deny();return tokens.get(at++);}
    private String name(){String n=pop();if(!NAMES.contains(n))throw deny();return n;}
    private long number(){boolean neg=eat("-");String s=pop();if(s.length()>19||!s.matches("[0-9]+"))throw deny();try{return Long.parseLong((neg?"-":"")+s);}catch(NumberFormatException e){throw deny();}}
    private static String literal(long n){return n==Long.MIN_VALUE?"Long.MIN_VALUE":n+"L";}
    private String lower(String cls){
        need("fnc");String selector=name();need("(");need(")");need(":");need("int");need("{");need("return");long selected=number();need(";");need("}");
        need("pub");need("fnc");need("main");need("(");need(")");need(":");need("void");need("{");
        need("let");need("mut");need("Array");need("<");need("int");need(">");String root=name();if(root.equals(selector))throw deny();
        need("=");need("new");need("Array");need("<");need("int");need(">");need("(");need(")");need(";");
        need("val");need("int");String binding=name();if(binding.equals(root)||binding.equals(selector))throw deny();
        need("=");need(selector);need("(");need(")");need(";");
        var out=new StringBuilder("import dev.atto.runtime.memory.*;\npublic final class "+cls+" {\n public record Result(int status,int count) {}\n public static Result run(MultiPoolReservationLedgerV1 ledger,long index,int budget,long[] output) {\n if(output==null||output.length<32) throw new IllegalArgumentException(\"output capacity\");\n int n=0;\n try(var a=GrowingArrayBackingV1.try_open(ledger,budget)){\n if(a==null)return new Result(12,n);\n");
        int ops=0;
        while(!eat("return")){
            if(++ops>32)throw deny();
            boolean print=eat("stdio");if(print){need(".");need("println");need("(");}
            need(root);need(".");
            if(print&&eat("size"))out.append(" output[n++]=a.size();\n");
            else if(!print&&eat("add")){
                need("(");long v=number();need(")");
                out.append(" if(!a.add("+literal(v)+"))return new Result(12,n);\n");
            }else{
                need(print?"get":"set");need("(");String idx=eat(binding)?"index":literal(number());
                out.append(" if(!a.valid_index("+idx+"))return new Result(10,n);\n");
                if(print)out.append(" output[n++]=a.get("+idx+");\n");
                else{need(",");out.append(" a.set("+idx+","+literal(number())+");\n");}
                need(")");
            }
            if(print)need(")");need(";");
        }
        need(";");need("}");if(ops==0||at!=tokens.size())throw deny();
        return out.append(" return new Result(0,n);\n }\n }\n public static Result run_closed(MultiPoolReservationLedgerV1 ledger,long[] output){return run(ledger,"+literal(selected)+",248,output);}\n}\n").toString();
    }
    public static String emit(String source,String className){
        if(className==null||!className.matches("Guest[0-9]{1,3}"))throw deny();
        return new GrowingArrayGuestEmitterV1(source).lower(className);
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2||!args[0].endsWith(".atto"))throw deny();
        var in=Path.of(args[0]);var out=Path.of(args[1]);String file=out.getFileName().toString();
        if(!file.endsWith(".java")||!Files.isRegularFile(in,java.nio.file.LinkOption.NOFOLLOW_LINKS))throw deny();
        byte[] bytes;try(var stream=Files.newInputStream(in)){bytes=stream.readNBytes(65537);}
        if(bytes.length>65536)throw deny();
        String source=new String(bytes,java.nio.charset.StandardCharsets.US_ASCII);
        String code=emit(source,file.substring(0,file.length()-5));
        Files.writeString(out,code,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
    }
}
