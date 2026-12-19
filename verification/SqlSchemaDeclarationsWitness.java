import dev.oreslang.parser.SqlSchemaDeclarationsV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import java.util.List;

public final class SqlSchemaDeclarationsWitness {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    static String schema(String n,String columns){return "define schema "+n+" as define table a as "+columns+" end end";}
    public static void main(String[] args){
        int count=0;
        for(String kind:List.of("int","String","bool","float"))for(boolean nullable:List.of(false,true))for(String gap:List.of(" ","\t","\r\n")){
            String source=schema("alpha","pub val "+kind+(nullable?"?":"")+" id;").replace(" ",gap)+gap+"sql<schema=alpha>\"select id from a\";";
            var result=SqlSchemaDeclarationsV1.parse(source);
            var column=result.schemas().get("alpha").getFirst().columns().getFirst();
            require(column.type()==switch(kind){case "int"->SqlType.INT;case "String"->SqlType.TEXT;case "bool"->SqlType.BOOL;default->SqlType.FLOAT;});
            require(column.nullable()==nullable && !column.hasDefault() && source.substring(result.next()).startsWith("sql<"));count++;
        }
        String good=schema("alpha","pub val int id;");
        for(String bad:List.of("", "define schema alpha as end",schema("alpha",""),schema("alpha","pub val int id; pub val int id;"),schema("alpha","pub val bytes id;"),schema("alpha","pub val int id"),good+" "+good,"define schema alpha as define table a as pub val int id; end define table a as pub val int id; end end",schema("ALPHA","pub val int id;"),schema("alpha","pub val int select;"),"defineschema alpha as end",good.substring(0,good.length()-3))){
            try{SqlSchemaDeclarationsV1.parse(bad);throw new AssertionError(bad);}catch(IllegalArgumentException expected){}
        }
        require(SqlSchemaDeclarationsV1.parse(good+" "+schema("beta","pub val String? id;")).schemas().size()==2);
        System.out.println(count+" schema profiles, 12 negative declarations, two-schema control");
    }
}
