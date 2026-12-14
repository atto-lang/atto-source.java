package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import java.util.List;

/** Restricted checked plan adapter. Not yet general expression AST or guest lowering. */
final class SqlPipeTemplatePlanV1 {
    record Plan(SqlQueryCheckerV1.CheckedQuery query, List<PipeTemplateText.Hole> holes, int next) {
        Plan { holes = List.copyOf(holes); }
    }
    private SqlPipeTemplatePlanV1() { }
    static Plan check(String source, int start, SqlQueryCheckerV1 checker) {
        if (source == null || source.length() > 65536)
            throw new IllegalArgumentException("E_SQL_TEMPLATE_PROFILE: source budget");
        SourceAdmissionV1.validate(source);
        var parts = PipeTemplateText.scanParts(source, start);
        return new Plan(checker.checkPipeParts(parts.text()), parts.holes(), parts.end());
    }
}
