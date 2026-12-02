# Embedded SQL / query DSL v1

Status: **draft, first executable slice** (Java compiler-side checker).
Feature 7 of the 15 proposals.

## Goal

Statically checked queries **without inventing a separate query language**.
Developers write SQL they already know, and the compiler checks it against the
declared schema at build time.

```atto
define table users as
  pub val int id;
  pub val String name;
  pub val String? email;
  pub val int age;
  pub val bool active = true;
end

val rows = db.query(sql"select id, name, email from users where age > :min limit :n", min: 21, n: 50);
// rows : List<{ id: int, name: String, email: String? }>
```

## Shipped: `dev.oreslang.compiler.sql.SqlQueryCheckerV1`

`check(sql)` returns a `CheckedQuery`:
* normalized SQL with positional `?` placeholders;
* typed parameters in bind order (`:min` is INT, `:n` is INT);
* typed, nullability-aware result columns, which become the row record type;
* a `mutates` flag, so the effect system and capability policy can tell reads
  from writes.

### Safety rules (all compile-time, fail closed)

| Rule | Code |
| --- | --- |
| Unknown table, alias or column | `E_SQL_UNKNOWN_TABLE` / `E_SQL_UNKNOWN_COLUMN` |
| Unqualified column present in both join sides | `E_SQL_AMBIGUOUS_COLUMN` |
| Type mismatch (literal, param, join key, LIKE on non-text, ordering on BOOL, NULL into NOT NULL) | `E_SQL_TYPE` |
| The same `:param` used at two types | `E_SQL_PARAM_CONFLICT` |
| `= NULL` (never true) | `E_SQL_NULL_COMPARE` |
| INSERT omits a NOT NULL column with no default | `E_SQL_MISSING_COLUMN` |
| UPDATE/DELETE without WHERE | `E_SQL_UNBOUNDED_WRITE` |
| `;`, comments, functions, GROUP BY or anything outside the subset | `E_SQL_SYNTAX` |

**Binding contract:** the checker emits typed placeholders without an interpolation path.
Multiple statements, comments, and dialect-dependent string escapes are rejected.
The actual database adapter, binding and supported SQL dialect remain unqualified.
Duplicate result labels (including ambiguous joined wildcard projections) are rejected;
repeated named parameters retain the strongest nullability constraint in all positions.
Predicate nesting is bounded; duplicate schema columns and duplicate assignments reject.

Subset: SELECT (columns, `*`, `AS`, one INNER JOIN … ON, WHERE with
AND/OR/NOT/parens, comparisons, IS [NOT] NULL, LIKE, IN, ORDER BY, LIMIT),
INSERT … VALUES, UPDATE … SET … WHERE, and DELETE … WHERE.

## Tests: `SqlQueryCheckerV1Test` (6 cases)
Inferred params and result types, join alias resolution and ambiguity,
injection attempts, the type-error matrix, unknown names and unsupported
syntax, and write checks including unbounded writes.

## Next slices
1. Parse `sql"..."` literals and `define table` in `Parser.java`, and generate
   a typed row record plus a bind call on the actor DB stdlib (`db_pool.atto`).
2. Schema from migrations (atto-db / declarative-migrations) so the checked
   schema matches the deployed one; drift becomes a build error.
3. Aggregates (`count`, `sum`) with typed results, GROUP BY, outer joins
   (nullable promotion), and dialect emitters (Postgres/SQLite).
