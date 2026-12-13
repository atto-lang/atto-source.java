package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Restricted schema declaration prefix; not a general language parser. */
public final class SqlSchemaDeclarationsV1 {
    public record Prefix(Map<String,List<Table>> schemas,int next) { }
    private final String text;
    private int at;
    private SqlSchemaDeclarationsV1(String text){this.text=text;}
    public static Prefix parse(String text){
        if(text==null || text.length()>65536)throw new IllegalArgumentException("source budget");
        return new SqlSchemaDeclarationsV1(text).parse();
    }
    private Prefix parse(){
        var schemas=new LinkedHashMap<String,List<Table>>();
        while(take("define")){
            expect("schema");String name=identifier();expect("as");
            var tables=new ArrayList<Table>();
            while(take("define")){
                expect("table");String table=identifier();expect("as");
                var columns=new ArrayList<Column>();
                while(!take("end")){
                    expect("pub");expect("val");
                    SqlType kind=switch(word()){
                        case "int"->SqlType.INT;case "String"->SqlType.TEXT;
                        case "bool"->SqlType.BOOL;case "float"->SqlType.FLOAT;
                        default->throw error("column type");
                    };
                    boolean nullable=punct('?');String column=identifier();
                    if(!punct(';'))throw error("semicolon");
                    if(columns.size()>=256)throw error("column budget");
                    columns.add(new Column(column,kind,nullable,false));
                }
                if(columns.isEmpty() || tables.size()>=128)throw error("table budget");
                tables.add(new Table(table,columns));
            }
            expect("end");
            if(tables.isEmpty() || schemas.size()>=128 || schemas.putIfAbsent(name,List.copyOf(tables))!=null)throw error("schema budget or duplicate");
            new SqlQueryCheckerV1(tables); // validate duplicate table names, even if unused
        }
        if(schemas.isEmpty())throw error("expected schema declaration");
        return new Prefix(Map.copyOf(schemas),at);
    }
    private void space(){while(at<text.length() && " \t\r\n".indexOf(text.charAt(at))>=0)at++;}
    private static boolean letter(char c){return c>='a'&&c<='z'||c>='A'&&c<='Z'||c=='_';}
    private static boolean part(char c){return letter(c)||c>='0'&&c<='9';}
    private String word(){space();int begin=at;if(at==text.length()||!letter(text.charAt(at)))throw error("word");while(at<text.length()&&part(text.charAt(at)))at++;return text.substring(begin,at);}
    private boolean take(String value){space();int end=at+value.length();if(!text.startsWith(value,at)||(end<text.length()&&part(text.charAt(end))))return false;at=end;return true;}
    private void expect(String value){if(!take(value))throw error("expected "+value);}
    private String identifier(){String value=word();if(!value.matches("[a-z_][a-z0-9_]{0,127}")||List.of("define","schema","as","table","pub","val","end").contains(value))throw error("identifier");return value;}
    private boolean punct(char c){space();if(at==text.length()||text.charAt(at)!=c)return false;at++;return true;}
    private IllegalArgumentException error(String message){return new IllegalArgumentException("schema prefix at "+at+": "+message);}
}
