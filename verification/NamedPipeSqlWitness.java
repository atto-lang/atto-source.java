package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlCheckException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;

/** Actual restricted source-unit checker, not general expression/guest execution. */
public final class NamedPipeSqlWitness {
    private static final String PREFIX = "define schema alpha as define table a as pub val int id; end end\n"
        + "define schema beta as define table a as pub val String? id; end end\n";
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static void require(boolean condition) { if (!condition) throw new AssertionError(); }
    public static void main(String[] args) {
        int cases=0;
        for(String gap:List.of("", " ", "\t", "\r\n")) for(boolean trim:List.of(false,true))
            for(String tag:List.of("", "333", "<<EOF", "SQL")) {
                String open=tag.isEmpty()?"@|":"@@"+tag+"|";
                String a="sql<schema=alpha,trim="+trim+">"+open+" \tselect id from a where id = :id\r\n"+tag+"|";
                String b="sql<schema=beta>@@EOF|select id from a where id='é😀'EOF|";
                String unit=PREFIX+gap+a+";"+gap+b+";";
                byte[] source=bytes(unit);
                var ids=new SqlSourceCensusV1.Source("demo","unit.atto",source);
                var checked=SqlNamedSchemaUnitV1.checkDeclared("demo","unit.atto",source).checked();
                int start=bytes(PREFIX+gap).length,end=start+bytes(a).length,next=end+1+bytes(gap).length;
                require(checked.size()==2 && checked.get(0).id().equals(ids.identity(start,end))
                    && checked.get(1).id().equals(ids.identity(next,next+bytes(b).length)));
                require(checked.get(0).query().columns().getFirst().type()==INT
                    && checked.get(1).query().columns().getFirst().type()==TEXT);
                require(checked.get(0).query().params().size()==1
                    && checked.get(0).query().params().getFirst().type()==INT
                    && checked.get(0).query().sql().contains("?"));
                cases++;
            }
        for(String bad:List.of(
            "sql<schema=missing>@@SQL|select id from aSQL|;",
            "sql<schema=alpha>@@SQL|select missing from aSQL|;",
            "sql<schema=alpha>@@SQL|select id from a where id=${id}SQL|;",
            "sql<schema=alpha>@@SQL|select id from a; delete from aSQL|;",
            "sql<schema=alpha>@@SQL|select id from a",
            "sql<schema=alpha> @@SQL|select id from aSQL|;",
            "sql<schema=alpha>@@SQL|select id from a where id='x"+(char)0x202e+"'SQL|;",
            "sql<schema=beta>@@SQL|select id from a where id='x"+(char)0+"'SQL|;",
            "sql<schema=beta>@@SQL|select id from a where id='x"+(char)0x2028+"'SQL|;"
        )) {
            try {SqlNamedSchemaUnitV1.checkDeclared("demo","unit.atto",bytes(PREFIX+bad));}
            catch(IllegalArgumentException | SqlCheckException expected) {cases++;continue;}
            throw new AssertionError("unexpectedly admitted source");
        }
        require(cases==41);
        System.out.println("PASS "+cases+" named schema source units (32 positive, 9 negative)");
    }
}
