package dev.oreslang.compiler;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import dev.oreslang.types.UnresolvedValueDiagnostic;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/** First closed scalar portable diagnostic lane. No guest execution or artifact publication. */
public final class PortableDiagnosticCheckV1 {
    private static final int MAX_SOURCE = 1024 * 1024;
    private PortableDiagnosticCheckV1() {}
    private static boolean identifier(String s) { return s.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"); }
    private static int failure(PrintStream err, String code, String phase, String message) {
        // Fixed literals only; never render host exceptions or user-controlled text.
        err.print("{\"schemaVersion\":1,\"code\":\""+code+"\",\"severity\":\"error\",\"phase\":\""+phase
            +"\",\"message\":\""+message+"\",\"subject\":null,\"primary\":null,\"related\":[],\"fixes\":[]}\n");
        return 2;
    }
    private static int unsupported(PrintStream err) {
        return failure(err,"ATTO-E-CAPABILITY-UNSUPPORTED","capability","Portable diagnostic mapping unavailable in this closed scalar profile.");
    }
    private static int io(PrintStream err) {
        return failure(err,"ATTO-E-IO","io","Source input unavailable.");
    }
    private static boolean token(List<Token> t,int i,Token.Type kind,String spelling) {
        return t.get(i).type()==kind && (spelling==null || t.get(i).lexeme().equals(spelling));
    }
    private static boolean closedScalar(List<Token> t) {
        return t.size()==13 && token(t,0,Token.Type.PUB,"pub") && token(t,1,Token.Type.FNC,"fnc")
            && token(t,2,Token.Type.IDENT,"main") && token(t,3,Token.Type.LPAREN,null)
            && token(t,4,Token.Type.RPAREN,null) && token(t,5,Token.Type.COLON,null)
            && token(t,6,Token.Type.IDENT,"int") && token(t,7,Token.Type.LBRACE,null)
            && token(t,8,Token.Type.RETURN,"return")
            && (token(t,9,Token.Type.IDENT,null)||token(t,9,Token.Type.INT,null))
            && token(t,10,Token.Type.SEMICOLON,null) && token(t,11,Token.Type.RBRACE,null)
            && token(t,12,Token.Type.EOF,null);
    }
    // Lexer columns count UTF-16 code units; wire ranges count original UTF-8 bytes.
    private static int charOffset(String source,Token token) {
        if(token.line()<1||token.column()<1)return -1;
        int start=0;
        for(int line=1;line<token.line();line++){
            int next=source.indexOf('\n',start);
            if(next<0)return -1;
            start=next+1;
        }
        int offset=start+token.column()-1;
        int end=source.indexOf('\n',start);
        if(end<0)end=source.length();
        if(offset<start||offset>end)return -1;
        return offset;
    }
    public static int run(String[] args,PrintStream err) {
        if(args.length!=3||!args[0].equals("--diagnostic-format=jsonl")||!args[1].equals("--check"))return unsupported(err);
        final String source,file;
        try {
            Path path=Path.of(args[2]);
            if(path.getFileName()==null)return io(err);
            file=path.getFileName().toString();
            if(!file.endsWith(".atto")||!identifier(file.substring(0,file.length()-5))
                ||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return io(err);
            try(var in=Files.newInputStream(path)){
                byte[] bytes=in.readNBytes(MAX_SOURCE+1);
                if(bytes.length>MAX_SOURCE)return io(err);
                source=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                if(source.startsWith("\uFEFF")||source.indexOf('\0')>=0)return io(err);
            }
        } catch(java.io.IOException|IllegalArgumentException|SecurityException ex){return io(err);}
        final List<Token> tokens;
        try {tokens=new Lexer(source).scan();}
        catch(IllegalArgumentException ex){return unsupported(err);}
        if(!closedScalar(tokens))return unsupported(err);
        try {
            OresCompiler.parseAndTypeCheck(source);
            return 0;
        } catch(UnresolvedValueDiagnostic d) {
            Token t=tokens.get(9);
            String subject=d.subject();
            if(t.type()!=Token.Type.IDENT||!identifier(subject)||!subject.equals(t.lexeme()))return unsupported(err);
            int offset=charOffset(source,t);
            if(offset<0||!source.startsWith(subject,offset))return unsupported(err);
            int start=source.substring(0,offset).getBytes(StandardCharsets.UTF_8).length;
            int end=start+subject.length(); // ASCII-only validated above.
            err.print("{\"schemaVersion\":1,\"code\":\"ATTO-E-NAME-UNRESOLVED\",\"severity\":\"error\",\"phase\":\"resolve\","
                +"\"message\":\"Cannot resolve name '"+subject+"'.\",\"subject\":\""+subject+"\",\"primary\":{\"file\":\""+file
                +"\",\"startByte\":"+start+",\"endByte\":"+end+"},\"related\":[],\"fixes\":[]}\n");
            return 1;
        } catch(IllegalArgumentException ex){return unsupported(err);}
        catch(RuntimeException ex){return failure(err,"ATTO-E-INTERNAL","internal","Compiler check failed.");}
    }
    public static void main(String[] args){System.exit(run(args,System.err));}
}
