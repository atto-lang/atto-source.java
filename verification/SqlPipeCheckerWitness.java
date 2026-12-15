package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import java.util.List;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;

/** Real checker and source spans. Runtime expression evaluation is not implemented. */
public final class SqlPipeCheckerWitness {
    private static final SqlQueryCheckerV1 CHECKER = new SqlQueryCheckerV1(List.of(
        new Table("a", List.of(new Column("id", INT, false, false), new Column("name", TEXT, true, false)))));
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int checked = 0;
        for (String expression : List.of("x", "f(42)", "f(\"' ; DELETE FROM a --\")", "f(@@X|} X|)")) {
            String source = "@@SQL|select id from a where id = ${" + expression + "} and name = ${name}SQL|;tail";
            var plan = SqlPipeTemplatePlanV1.check(source, 0, CHECKER);
            require(plan.query().params().size() == 2 && plan.query().params().get(0).type() == INT
                && plan.query().params().get(1).type() == TEXT);
            require(plan.query().params().get(0).name().equals("atto_pipe_hole_0")
                && plan.query().params().get(1).name().equals("atto_pipe_hole_1"));
            require(plan.query().sql().contains("?") && !plan.query().sql().contains(expression + "}"));
            require(source.substring(plan.holes().get(0).begin(), plan.holes().get(0).end()).equals(expression));
            require(source.substring(plan.next()).equals(";tail"));
            checked++;
        }
        var repeated = SqlPipeTemplatePlanV1.check("@@Q|select id from a where id=${x} or id=${x}Q|",0,CHECKER);
        require(repeated.query().params().size()==2 && !repeated.query().params().get(0).name().equals(repeated.query().params().get(1).name()));
        checked++;
        for(String bad:List.of(
            "@@Q|select id from ${table}Q|",
            "@@Q|select ${column} from aQ|",
            "@@Q|select id from a where name='${x}'Q|",
            "@@Q|select id from a where id=${x} and id=:manualQ|",
            "@@Q|select id from a where name='${x}' and id=:atto_pipe_hole_0Q|",
            "@@Q|select id from a where id=${x}suffixQ|",
            "@@Q|select id from a -- ${x}Q|",
            "@@Q|select id from a; delete from a where id=${x}Q|",
            "@@Q|select id from aQ|"
        )) {
            try { SqlPipeTemplatePlanV1.check(bad,0,CHECKER); }
            catch(IllegalArgumentException | SqlCheckException expected) {checked++;continue;}
            throw new AssertionError("unexpected acceptance");
        }
        require(checked==14);
        System.out.println("PASS "+checked+" real SQL checker source-span cases");
    }
}
