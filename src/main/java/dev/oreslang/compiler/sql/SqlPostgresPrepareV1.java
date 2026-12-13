package dev.oreslang.compiler.sql;

import java.util.List;
import java.util.stream.Collectors;

/** Inert preparation script for an isolated, disposable PostgreSQL database.
 * Does not connect, execute, or certify PostgreSQL dialect compatibility.
 */
public final class SqlPostgresPrepareV1 {
    private SqlPostgresPrepareV1() { }
    public record Prepared(String prepareSql,String deallocateSql,SqlQueryCheckerV1.CheckedQuery query) { }
    public static Prepared render(List<SqlQueryCheckerV1.Table> schema,String source) {
        var tables=List.copyOf(schema);
        SqlSyntheticDdlV1.render(tables,SqlSyntheticDdlV1.Dialect.POSTGRES);
        var query=new SqlQueryCheckerV1(tables).check(source);
        var normalized=query.sql();var sql=new StringBuilder();
        int slots=0;boolean quoted=false;
        for(int i=0;i<normalized.length();i++) {
            char c=normalized.charAt(i);
            if(c=='\'') {quoted=!quoted;sql.append(c);continue;}
            if(quoted) {sql.append(c);continue;}
            if(c=='?') {sql.append('$').append(++slots);continue;}
            if(letter(c)) {
                int start=i;
                while(i+1<normalized.length() && part(normalized.charAt(i+1)))i++;
                if(i-start+1>63)throw new IllegalArgumentException("PostgreSQL identifier budget");
                sql.append(normalized,start,i+1);continue;
            }
            if("0123456789 .(),*=<>".indexOf(c)<0)throw new IllegalArgumentException("unsupported normalized token");
            sql.append(c);
        }
        if(quoted || slots!=query.params().size() || slots>65535)throw new IllegalArgumentException("placeholder or quote mismatch");
        String types=query.params().stream().map(p->switch(p.type()) {
            case INT->"BIGINT";case TEXT->"TEXT";case BOOL->"BOOLEAN";case FLOAT->"DOUBLE PRECISION";
        }).collect(Collectors.joining(", "));
        return new Prepared("PREPARE atto_verify"+(types.isEmpty()?"":" ("+types+")")+" AS "+sql+";\n",
                "DEALLOCATE atto_verify;\n",query);
    }
    private static boolean letter(char c){return c>='a'&&c<='z'||c>='A'&&c<='Z'||c=='_';}
    private static boolean part(char c){return letter(c)||c>='0'&&c<='9';}
}
