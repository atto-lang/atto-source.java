# Experimental Java canonical scalar CFG evidence

`--index-cfg-v1 SOURCE.atto LOGICAL_UNIT` exports a host-only projection
from `OresCompiler.parseAndTypeCheckStrictAtto`, including strict type and
ownership admission, into the existing `atto-index-scalar-cfg-v1` wire
format. No alternative SSA producer protocol or guest dependency is added.

The narrow initial profile admits one closed root module of at most 65
unique plain functions, integer and Boolean value parameters and literals,
resolved positional calls, single-return conditional expressions and a
zero-argument integer main. Each conditional emits separate branch blocks
and a join with an edge argument from each arm's actual terminal block.
Checked signed-i64 addition, subtraction, multiplication, division and unary negation are projected only under the canonical .atto checked profile. Local statements, generic/effectful constructs, unsupported expressions and ambiguous call targets reject. Actual Graal guest/receipt correlation is required; no native image claim. Source
and output are each bounded at 1 MiB, with 128 total blocks, 4096
definitions and 16384 uses. Logical units share the canonical lossless UTF-8 declaration path contract; the overall receipt budget remains enforced. The source SHA-256 is of lossless UTF-8 bytes.

Local JDK 21 component execution of the byte-exact projector
(c695a701335556fdee07b8cbc98b3f89450d3ccc) against synthetic AST interface
fixtures: 653 projected documents (including 648 two-level conditional
cases and five signed-i64 boundary cases), 16 negative fixtures. An
independent Python graph/type/dominance check and evaluator verified
7138 blocks, 8439 definitions and 8439 uses with all expected results.
This used stub AST/compiler entrypoints, NOT the actual parser or type
checker. Full JUnit and launcher integration execution remains required.
The formal/IndexCfgConditionalPhi.smt2 bounded bitvector model was executed
with libz3: UNSAT, SAT, UNSAT, SAT (two invariants, two mutation controls).
Neither the model nor the component harness proves native compilation,
source-to-artifact equivalence, actor ownership, zero GC or G8.
